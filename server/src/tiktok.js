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
  // Short links of photo posts can lead to /@/photo/<id> (no user name).
  let m = pathname.match(/^\/@[^/]*\/(video|photo)\/(\d{6,25})\/?$/);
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

/** `VideoExtra` of a bitrateInfo entry: a JSON string, or already an object. */
function videoExtra(b) {
  const x = b.VideoExtra;
  if (x && typeof x === "object") return x;
  try {
    const o = JSON.parse(String(x || ""));
    return o && typeof o === "object" ? o : {};
  } catch {
    return {};
  }
}

/** DASH gears are fragmented MP4 files with video only; their sound is in bitrateAudioInfo. */
function isDash(b, extra) {
  return String(b.Format || extra.format || "").toLowerCase() === "dash";
}

/** The URLs of a bitrateAudioInfo entry: MainUrl, BackupUrl, FallbackUrl (or a plain list). */
function audioUrls(list) {
  if (Array.isArray(list)) return httpsUrls(list);
  const o = list || {};
  return httpsUrls([o.MainUrl, o.BackupUrl, o.FallbackUrl]);
}

// Highest resolution first, then highest bitrate.
const bigFirst = (a, b) => (b.height || 0) - (a.height || 0) || (b.bitrate || 0) - (a.bitrate || 0);

/**
 * The API response for a TikTok post. [headers] are the request headers the
 * client must send to download each file (User-Agent, Referer, Cookie).
 * - `formats`: MP4s with video and sound (what app 2.0.0-alpha.2 reads; keep it that way).
 * - `videoOnly`: DASH gears (fragmented MP4, video only), same fields plus `audioId`.
 * - `audio`: the sound for them (fragmented MP4 with AAC), `id` matches `audioId`.
 * Each list is best first. Throws ApiError("unsupported") for photo posts and posts without a video.
 */
export function resultFromItem(item, headers, { images = false } = {}) {
  if (item.imagePost) {
    if (!images) throw new ApiError("unsupported", "Photo posts are not supported");
    return imagesFromItem(item, headers);
  }
  const v = item.video || {};
  const formats = [];
  const videoOnly = [];
  const seen = new Set();
  for (const b of Array.isArray(v.bitrateInfo) ? v.bitrateInfo : []) {
    const p = b.PlayAddr || {};
    const urls = httpsUrls(p.UrlList);
    if (!urls.length || seen.has(urls[0])) continue;
    seen.add(urls[0]);
    const extra = videoExtra(b);
    const f = {
      url: urls[0],
      fallbackUrls: urls.slice(1),
      headers,
      width: toInt(p.Width),
      height: toInt(p.Height),
      codec: normalizeCodec(b.CodecType),
      bitrate: toInt(b.Bitrate),
      size: toInt(p.DataSize),
      ext: "mp4",
    };
    if (isDash(b, extra)) {
      f.audioId = extra.audio_file_id ? String(extra.audio_file_id) : null;
      videoOnly.push(f);
    } else {
      formats.push(f);
    }
  }
  const play = httpsUrls(v.playAddr)[0];
  if (!formats.length && play && !seen.has(play)) {
    formats.push({
      url: play, fallbackUrls: [], headers, width: toInt(v.width), height: toInt(v.height),
      codec: normalizeCodec(v.codecType), bitrate: toInt(v.bitrate), size: null, ext: "mp4",
    });
  }
  const audio = [];
  const seenAudio = new Set();
  for (const a of Array.isArray(v.bitrateAudioInfo) ? v.bitrateAudioInfo : []) {
    if (a.MediaType && String(a.MediaType).toLowerCase() !== "audio") continue;
    const urls = audioUrls(a.UrlList);
    if (!urls.length || seenAudio.has(urls[0])) continue;
    seenAudio.add(urls[0]);
    audio.push({
      id: a.FileId ? String(a.FileId) : a.FileHash ? String(a.FileHash) : null,
      url: urls[0],
      fallbackUrls: urls.slice(1),
      headers,
      bitrate: toInt(a.Bitrate),
      size: toInt(a.AudioDataSize),
      ext: "m4a",
    });
  }
  // Video-only gears are useless without sound.
  if (!audio.length) videoOnly.length = 0;
  if (!formats.length && !videoOnly.length) throw new ApiError("unsupported", "This post has no video");
  formats.sort(bigFirst);
  videoOnly.sort(bigFirst);
  audio.sort((a, b) => (b.bitrate || 0) - (a.bitrate || 0));
  const author = item.author || {};
  return {
    platform: "tiktok",
    kind: "video",
    id: String(item.id),
    title: String(item.desc || "").trim() || null,
    duration: toInt(v.duration),
    thumbnail: httpsUrls(v.cover)[0] || httpsUrls(v.originCover)[0] || null,
    uploader: author.uniqueId || author.nickname || null,
    formats,
    videoOnly,
    audio,
  };
}

/** The sound's file type from its URL's `mime_type` (MP3 mostly, sometimes an M4A served as video_mp4). */
export function musicExt(url) {
  let mime = "";
  try {
    mime = new URL(url).searchParams.get("mime_type") || "";
  } catch {}
  return /mp4|m4a|aac/i.test(mime) ? "m4a" : "mp3";
}

/** Pixels of an image entry (0 when unknown). */
const pixelsOf = (i) => (toInt(i.imageWidth) || 0) * (toInt(i.imageHeight) || 0);

/**
 * One picture of a photo post: the largest of its URL sets (TikTok sends one, `imageURL`;
 * `urlList` holds mirrors of the same file), as `{ url, fallbackUrls, headers, width, height }`.
 */
function imageEntry(img, headers) {
  const candidates = [img, ...(Array.isArray(img.alternatives) ? img.alternatives : [])];
  let best = null;
  for (const c of candidates) {
    const urls = httpsUrls(c.imageURL?.urlList ?? c.urlList);
    if (!urls.length) continue;
    if (!best || pixelsOf(c) > pixelsOf(best.src)) best = { src: c, urls };
  }
  if (!best) return null;
  return {
    url: best.urls[0],
    fallbackUrls: best.urls.slice(1),
    headers,
    width: toInt(best.src.imageWidth),
    height: toInt(best.src.imageHeight),
  };
}

/**
 * A photo post (slideshow): `kind: "images"`, the pictures in order and the background
 * sound (`music`, usually MP3) if there is one. `formats`/`videoOnly`/`audio` stay empty
 * arrays, so an app that only knows videos finds nothing to download and falls back.
 */
export function imagesFromItem(item, headers) {
  const list = Array.isArray(item.imagePost?.images) ? item.imagePost.images : [];
  const seen = new Set();
  const pictures = [];
  for (const img of list) {
    const e = img && imageEntry(img, headers);
    if (!e || seen.has(e.url)) continue;
    seen.add(e.url);
    pictures.push(e);
  }
  if (!pictures.length) throw new ApiError("unsupported", "This photo post has no pictures");
  const m = item.music || {};
  const playUrl = httpsUrls(m.playUrl)[0];
  const author = item.author || {};
  const cover = item.imagePost?.cover?.imageURL?.urlList;
  return {
    platform: "tiktok",
    kind: "images",
    id: String(item.id),
    title: String(item.desc || item.imagePost?.title || "").trim() || null,
    duration: toInt(m.duration),
    thumbnail: httpsUrls(cover)[0] || httpsUrls(item.video?.cover)[0] || pictures[0].url,
    uploader: author.uniqueId || author.nickname || null,
    formats: [],
    videoOnly: [],
    audio: [],
    images: pictures,
    music: playUrl
      ? { url: playUrl, headers, duration: toInt(m.duration), title: String(m.title || "").trim() || null, ext: musicExt(playUrl) }
      : null,
  };
}

/** Headers a client needs to download TikTok's play URLs. */
export function downloadHeaders(cookie) {
  const h = { "User-Agent": BROWSER_UA, Referer: REFERER };
  if (cookie) h.Cookie = cookie;
  return h;
}
