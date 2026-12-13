// TikTok parsing for the grabbit-api Worker. Pure functions, no network access,
// so they can be unit tested with `node --test`.

export const BROWSER_UA =
  "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
export const REFERER = "https://www.tiktok.com/";

/** An error the API reports to the client as `{ error: code, message }`. */
export class ApiError extends Error {
  constructor(code, message) {
    super(message);
    this.code = code;
  }
}

/** HTTP status for each error code. */
export const STATUS = {
  bad_url: 400,
  forbidden: 403,
  not_found: 404,
  method_not_allowed: 405,
  private: 403,
  unavailable: 404,
  unsupported: 422,
  rate_limited: 429,
  upstream_blocked: 502,
};

const SHORT_HOSTS = new Set(["vm.tiktok.com", "vt.tiktok.com"]);

/** Only TikTok's own web hosts are ever fetched (no open proxy). */
export function isTikTokHost(host) {
  host = String(host || "").toLowerCase();
  return host === "tiktok.com" || host.endsWith(".tiktok.com");
}

/** Parses and checks a link from the app. Throws ApiError("bad_url"). */
export function parseInputUrl(raw) {
  let u;
  try {
    u = new URL(String(raw || "").trim());
  } catch {
    throw new ApiError("bad_url", "Not a valid URL");
  }
  if (u.protocol !== "https:" && u.protocol !== "http:") throw new ApiError("bad_url", "Only http(s) links");
  if (!isTikTokHost(u.hostname)) throw new ApiError("bad_url", "Not a TikTok link");
  if (u.port || u.username || u.password) throw new ApiError("bad_url", "Unexpected URL parts");
  u.protocol = "https:";
  u.hash = "";
  return u;
}

/** True for links that only redirect to the real post (vm./vt.tiktok.com, tiktok.com/t/…). */
export function isShortLink(u) {
  const host = u.hostname.toLowerCase();
  return SHORT_HOSTS.has(host) || /^\/t\/[\w-]+\/?$/.test(u.pathname);
}

/**
 * What a full TikTok link points at: `{ kind: "video" | "photo", id }`, or null.
 * Accepts /@user/video/<id>, /@user/photo/<id>, /v/<id>.html, /embed/v2/<id>, /video/<id>.
 */
export function postFromPath(pathname) {
  let m = pathname.match(/^\/@[^/]+\/(video|photo)\/(\d{6,25})\/?$/);
  if (m) return { kind: m[1], id: m[2] };
  m = pathname.match(/^\/(?:v|embed(?:\/v2)?|video)\/(\d{6,25})(?:\.html)?\/?$/);
  if (m) return { kind: "video", id: m[1] };
  return null;
}

/** The page the Worker fetches for a video id. */
export function videoPageUrl(id) {
  return `https://www.tiktok.com/@_/video/${id}`;
}

/** "name=value" pairs from Set-Cookie headers, merged (later wins), as a Cookie header. */
export function cookieHeader(setCookies, previous = "") {
  const jar = new Map();
  for (const part of String(previous || "").split(";")) {
    const i = part.indexOf("=");
    if (i > 0) jar.set(part.slice(0, i).trim(), part.slice(i + 1).trim());
  }
  for (const c of setCookies || []) {
    const pair = String(c).split(";")[0];
    const i = pair.indexOf("=");
    if (i > 0) jar.set(pair.slice(0, i).trim(), pair.slice(i + 1).trim());
  }
  return [...jar].map(([k, v]) => `${k}=${v}`).join("; ");
}

/** The JSON of `<script id="__UNIVERSAL_DATA_FOR_REHYDRATION__">`, or null. */
export function rehydrationData(html) {
  const m = String(html).match(
    /<script[^>]*id="__UNIVERSAL_DATA_FOR_REHYDRATION__"[^>]*>([\s\S]*?)<\/script>/,
  );
  if (!m) return null;
  try {
    return JSON.parse(m[1]);
  } catch {
    return null;
  }
}

// statusCode values of "webapp.video-detail" (the same yt-dlp's TikTok extractor checks).
const PRIVATE_CODES = new Set([10216, 10222]);

/** Finds the post in the page. Throws ApiError for missing, private and blocked posts. */
export function itemFromPage(html) {
  const data = rehydrationData(html);
  if (!data) throw new ApiError("upstream_blocked", "TikTok did not return the video page data");
  const detail = data.__DEFAULT_SCOPE__?.["webapp.video-detail"];
  if (!detail) throw new ApiError("upstream_blocked", "No video details in TikTok's page");
  const status = Number(detail.statusCode || 0);
  if (PRIVATE_CODES.has(status)) throw new ApiError("private", "This video is private");
  const item = detail.itemInfo?.itemStruct;
  if (status !== 0 || !item || !item.id) {
    throw new ApiError("unavailable", `Video not available (${status}${detail.statusMsg ? " " + detail.statusMsg : ""})`);
  }
  return item;
}

export function normalizeCodec(raw) {
  const c = String(raw || "").toLowerCase();
  if (c.includes("265") || c.includes("hevc") || c.includes("bytevc1") || c.includes("hvc")) return "h265";
  if (c.includes("264") || c.includes("avc")) return "h264";
  if (c.includes("av1") || c.includes("av01")) return "av1";
  return c || "unknown";
}

function toInt(v) {
  const n = Number(v);
  return Number.isFinite(n) && n > 0 ? Math.round(n) : null;
}

function httpsUrls(list) {
  return (Array.isArray(list) ? list : [list])
    .filter((u) => typeof u === "string" && u.startsWith("https://"));
}

/**
 * The API response for a TikTok post. [headers] are the request headers the
 * client must send to download each format (User-Agent, Referer, Cookie).
 * Throws ApiError("unsupported") for photo posts and posts without a video.
 */
export function resultFromItem(item, headers) {
  if (item.imagePost) throw new ApiError("unsupported", "Photo posts are not supported");
  const v = item.video || {};
  const formats = [];
  const seen = new Set();
  for (const b of Array.isArray(v.bitrateInfo) ? v.bitrateInfo : []) {
    const p = b.PlayAddr || {};
    const urls = httpsUrls(p.UrlList);
    if (!urls.length || seen.has(urls[0])) continue;
    seen.add(urls[0]);
    formats.push({
      url: urls[0],
      fallbackUrls: urls.slice(1),
      headers,
      width: toInt(p.Width),
      height: toInt(p.Height),
      codec: normalizeCodec(b.CodecType),
      bitrate: toInt(b.Bitrate),
      size: toInt(p.DataSize),
      ext: "mp4",
    });
  }
  const play = httpsUrls(v.playAddr)[0];
  if (!formats.length && play) {
    formats.push({
      url: play, fallbackUrls: [], headers, width: toInt(v.width), height: toInt(v.height),
      codec: normalizeCodec(v.codecType), bitrate: toInt(v.bitrate), size: null, ext: "mp4",
    });
  }
  if (!formats.length) throw new ApiError("unsupported", "This post has no video");
  // Highest resolution first, then highest bitrate.
  formats.sort((a, b) => (b.height || 0) - (a.height || 0) || (b.bitrate || 0) - (a.bitrate || 0));
  const author = item.author || {};
  return {
    platform: "tiktok",
    id: String(item.id),
    title: String(item.desc || "").trim() || null,
    duration: toInt(v.duration),
    thumbnail: httpsUrls(v.cover)[0] || httpsUrls(v.originCover)[0] || null,
    uploader: author.uniqueId || author.nickname || null,
    formats,
  };
}

/** Headers a client needs to download TikTok's play URLs. */
export function downloadHeaders(cookie) {
  const h = { "User-Agent": BROWSER_UA, Referer: REFERER };
  if (cookie) h.Cookie = cookie;
  return h;
}
