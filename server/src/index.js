// grabbit-api: resolves TikTok links for the Grabbit app.
// GET /v1/resolve?url=<TikTok link>  (header X-Grabbit-Client: <app version>)
// See README.md and docs/channel-contract.md.
import {
  ApiError, BROWSER_UA, STATUS, cookieHeader, downloadHeaders, isShortLink, isTikTokHost,
  itemFromPage, parseInputUrl, postFromPath, resultFromItem, videoPageUrl,
} from "./tiktok.js";

const MAX_REDIRECTS = 5;
const TIMEOUT_MS = 10000;
const CLIENT_RE = /^[\w.+-]{1,40}$/;

function json(body, status = 200, extra = {}) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json; charset=utf-8", "Cache-Control": "no-store", ...extra },
  });
}

function fail(code, message, extra) {
  return json({ error: code, message }, STATUS[code] || 500, extra);
}

function setCookies(resp) {
  return resp.headers.getSetCookie ? resp.headers.getSetCookie() : [];
}

async function upstream(url, cookie, redirect) {
  try {
    return await fetch(url, {
      redirect,
      headers: {
        "User-Agent": BROWSER_UA,
        "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language": "en-US,en;q=0.9",
        ...(cookie ? { Cookie: cookie } : {}),
      },
      signal: AbortSignal.timeout(TIMEOUT_MS),
    });
  } catch (e) {
    throw new ApiError("upstream_blocked", "TikTok could not be reached");
  }
}

/** Follows a short link hop by hop; every hop must stay on a TikTok host. */
async function expandShortLink(u) {
  let cookie = "";
  for (let i = 0; i < MAX_REDIRECTS; i++) {
    const r = await upstream(u.href, cookie, "manual");
    cookie = cookieHeader(setCookies(r), cookie);
    const location = r.headers.get("Location");
    if (r.status < 300 || r.status >= 400 || !location) {
      if (r.status === 404) throw new ApiError("unavailable", "This short link does not exist");
      if (postFromPath(u.pathname)) return { url: u, cookie };
      throw new ApiError("unsupported", "The short link did not lead to a video");
    }
    let next;
    try {
      next = new URL(location, u);
    } catch {
      throw new ApiError("unsupported", "The short link did not lead to a video");
    }
    if (!isTikTokHost(next.hostname) || next.protocol !== "https:") {
      throw new ApiError("unsupported", "The short link leads outside TikTok");
    }
    u = next;
    if (postFromPath(u.pathname)) return { url: u, cookie };
    // Expired or unknown short links redirect to the home page.
    if (u.pathname === "/" || u.pathname === "") {
      throw new ApiError("unavailable", "This short link is expired or invalid");
    }
  }
  throw new ApiError("unsupported", "Too many redirects");
}

/**
 * [images]: the client can save photo posts (app 2.0.0-alpha.7+ sends `images=1`). Without it a
 * photo post stays `unsupported`, as older apps expect.
 */
export async function resolve(raw, { images = false } = {}) {
  let u = parseInputUrl(raw);
  let cookie = "";
  if (isShortLink(u)) ({ url: u, cookie } = await expandShortLink(u));
  const post = postFromPath(u.pathname);
  if (!post) throw new ApiError("unsupported", "Not a link to a TikTok video");
  if (post.kind === "photo" && !images) throw new ApiError("unsupported", "Photo posts are not supported");

  const page = await upstream(videoPageUrl(post.id), cookie, "follow");
  cookie = cookieHeader(setCookies(page), cookie);
  if (page.status === 404) throw new ApiError("unavailable", "Video not found");
  if (page.status !== 200) throw new ApiError("upstream_blocked", `TikTok answered HTTP ${page.status}`);
  const item = itemFromPage(await page.text());
  return resultFromItem(item, downloadHeaders(cookie), { images });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname !== "/v1/resolve") return fail("not_found", "Not found");
    // Not a secret (the APK is public); it only keeps random scanners out.
    if (!CLIENT_RE.test(request.headers.get("X-Grabbit-Client") || "")) return fail("not_found", "Not found");
    if (request.method !== "GET") return fail("method_not_allowed", "Use GET", { Allow: "GET" });

    if (env.RATE_LIMITER) {
      const ip = request.headers.get("CF-Connecting-IP") || "unknown";
      const { success } = await env.RATE_LIMITER.limit({ key: ip });
      if (!success) return fail("rate_limited", "Too many requests, try again in a minute", { "Retry-After": "60" });
    }

    try {
      return json(await resolve(url.searchParams.get("url"), { images: url.searchParams.get("images") === "1" }));
    } catch (e) {
      if (e instanceof ApiError) return fail(e.code, e.message);
      return fail("upstream_blocked", "Unexpected answer from TikTok");
    }
  },
};
