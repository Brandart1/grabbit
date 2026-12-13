# grabbit-api (Cloudflare Worker)

Resolves TikTok links for the Grabbit app, so TikTok grabs don't have to start
yt-dlp (Python) on the phone. The Worker only looks up the video; **the phone
downloads the file directly from TikTok's CDN** with the headers the Worker
returns (the play URLs are not bound to the Worker's IP, verified 2026-12-13).
No video bytes pass through the Worker.

Live: `https://grabbit-api.brandart1.workers.dev`

## API
`GET /v1/resolve?url=<TikTok link>` with header `X-Grabbit-Client: <app version>`
(not a secret, the APK is public; requests without it get a bare 404).

Accepted links: `www.tiktok.com/@user/video/<id>`, `m.tiktok.com/v/<id>.html`,
`/embed/v2/<id>`, and short links `vm.tiktok.com/…`, `vt.tiktok.com/…`,
`www.tiktok.com/t/…` (followed hop by hop; every hop must stay on `*.tiktok.com`).

200:
```json
{
  "platform": "tiktok", "id": "7…", "title": "…", "duration": 10,
  "thumbnail": "https://…", "uploader": "user",
  "formats": [
    { "url": "https://v16-webapp-prime.tiktok.com/…", "fallbackUrls": ["…"],
      "headers": { "User-Agent": "…", "Referer": "https://www.tiktok.com/", "Cookie": "tt_chain_token=…" },
      "width": 720, "height": 1280, "codec": "h264" | "h265" | …, "bitrate": 1175403,
      "size": 1542130, "ext": "mp4" }
  ]
}
```
Formats are sorted by height, then bitrate (highest first). Each MP4 has video and AAC audio.
The play URLs expire after some hours and need the returned headers (Cookie included), else TikTok answers 403.

Errors: `{ "error": code, "message": "…" }`

| code | HTTP | meaning |
|---|---|---|
| `bad_url` | 400 | not a valid TikTok link |
| `private` | 403 | private video |
| `unavailable` | 404 | deleted, unknown id, expired short link |
| `unsupported` | 422 | photo/slideshow post, profile link, no video |
| `rate_limited` | 429 | more than 30 requests/minute from one IP (`Retry-After: 60`) |
| `upstream_blocked` | 502 | TikTok unreachable, captcha, or a page without the data |

The app treats every error as "use yt-dlp for this grab".

## Abuse protection
- Rate limit per `CF-Connecting-IP` (Workers rate-limiting binding `RATE_LIMITER`, 30/60 s, per Cloudflare location).
- Only `*.tiktok.com` is fetched, over HTTPS, at fixed paths; no open proxy.
- `X-Grabbit-Client` header filter against random scanners.
- No logging of URLs or IPs (observability off; no `console.log`).

## Develop
- Tests (parsing + handler with a mocked `fetch`, fixture with made-up data): `node --test` (Node 20+).
- `src/tiktok.js` = pure parsing, `src/index.js` = request handling.
- Deploy: `npx wrangler deploy` with `wrangler.jsonc`, or upload `src/*.js` as modules via the
  Cloudflare API (`PUT /accounts/{id}/workers/scripts/grabbit-api`, main module `index.js`) with the same
  rate-limit binding, then enable the workers.dev subdomain.
