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

Optional query parameter `images=1`: the app can save photo posts (app 2.0.0-alpha.7 and later
send it). Without it photo posts stay `unsupported` (422), which is what older apps expect.

Accepted links: `www.tiktok.com/@user/video/<id>`, `/@user/photo/<id>` (also `/@/photo/<id>`), `m.tiktok.com/v/<id>.html`,
`/embed/v2/<id>`, and short links `vm.tiktok.com/…`, `vt.tiktok.com/…`,
`www.tiktok.com/t/…` (followed hop by hop; every hop must stay on `*.tiktok.com`).

200:
```json
{
  "platform": "tiktok", "kind": "video", "id": "7…", "title": "…", "duration": 10,
  "thumbnail": "https://…", "uploader": "user",
  "formats": [
    { "url": "https://v16-webapp-prime.tiktok.com/…", "fallbackUrls": ["…"],
      "headers": { "User-Agent": "…", "Referer": "https://www.tiktok.com/", "Cookie": "tt_chain_token=…" },
      "width": 720, "height": 1280, "codec": "h264" | "h265" | …, "bitrate": 1175403,
      "size": 1542130, "ext": "mp4" }
  ],
  "videoOnly": [
    { …same fields as formats…, "audioId": "fa28…" }
  ],
  "audio": [
    { "id": "fa28…", "url": "https://…", "fallbackUrls": ["…"], "headers": { … },
      "bitrate": 64869, "size": 1326677, "ext": "m4a" }
  ]
}
```
- `formats`: MP4s with video **and** AAC audio (TikTok's `"Format": "mp4"` gears, or `playAddr` when there are
  none). App 2.0.0-alpha.2 reads only this list, so it never contains a file without sound.
- `videoOnly`: TikTok's `"Format": "dash"` gears (longer videos often have their H.265 1080p/720p/540p only like
  this): fragmented MP4, **video only**. `audioId` (from the gear's `VideoExtra.audio_file_id`) names the matching
  entry in `audio`, or is null. Empty when there is no `audio`.
- `audio`: `video.bitrateAudioInfo` (fragmented MP4 with AAC, `id` = its `FileId`). A player/app muxes a
  `videoOnly` gear with its audio (no re-encode).
- Each list is sorted best first: formats and videoOnly by height, then bitrate; audio by bitrate. The same
  headers work for every URL.
Photo posts (slideshows), only with `images=1`:
```json
{
  "platform": "tiktok", "kind": "images", "id": "7…", "title": "…", "duration": 16,
  "thumbnail": "https://…", "uploader": "user",
  "formats": [], "videoOnly": [], "audio": [],
  "images": [
    { "url": "https://p16-common-sign.tiktokcdn-eu.com/…~tplv-photomode-image.jpeg?…", "fallbackUrls": ["…"],
      "headers": { … }, "width": 1440, "height": 2470 }
  ],
  "music": { "url": "https://v45.tiktokcdn-eu.com/…", "headers": { … }, "duration": 16, "title": "original sound - …", "ext": "mp3" | "m4a" }
}
```
- `images`: `itemStruct.imagePost.images` in order (duplicates and non-https URLs dropped); per picture the
  largest URL set (TikTok currently sends one per picture, `imageURL.urlList` = mirrors of the same JPEG).
- `music`: the background sound (`itemStruct.music.playUrl`), or null; `duration` is the sound's length; `ext`
  from the URL's `mime_type` (`audio_mpeg` → mp3; `video_mp4` → m4a, seen live: an AAC M4A).
- `formats`/`videoOnly`/`audio` are empty arrays, so a client that only reads videos finds nothing and falls back.
- Checked live 2026-12-13: pictures and sound download with and without the headers.

The play URLs expire after some hours and need the returned headers (Cookie included), else TikTok answers 403.

Errors: `{ "error": code, "message": "…" }`

| code | HTTP | meaning |
|---|---|---|
| `bad_url` | 400 | not a valid TikTok link |
| `private` | 403 | private video |
| `unavailable` | 404 | deleted, unknown id, expired short link |
| `unsupported` | 422 | photo/slideshow post (without `images=1`), profile link, no video |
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
