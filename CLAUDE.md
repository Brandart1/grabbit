# Grabbit — project brief for Claude

Android app (Flutter UI + native Kotlin) that grabs videos and pictures from TikTok, Instagram, YouTube (and other yt-dlp sites) via the share sheet or a paste field. Package `io.github.brandart1.grabbit`, folder /root/grabbit, public repo github.com/Brandart1/grabbit, GPLv3.
This project is separate from better-betteruntis. Don't mix their notes, memory or rules (better-betteruntis may be read, never modified).

## Rules (user preferences)
- Keep the user's personal data private; no ads, analytics, trackers or accounts.
- Prefer maintained packages over hand-rolled code (exceptions so far, each justified in code: `Mp3Cutter`, the TS/ADTS HLS parsers, `SectionWriter`/`Mp4Durations`).
- Commit in small steps; don't push secrets; signing keys stay outside the repo (/root/grabbit-keys/).
- The user approves every release tag explicitly. Releases go out as alphas first, the user tests on their phone, then stable.
- Don't copy Seal's name/branding/look; attribute reused GPLv3 code. yt-dlp-derived request shapes are credited in comments (Unlicense).

## Behaviour (current, v2.0.0)
- **Share target** (`ACTION_SEND text/plain`): translucent pop-up (ShareActivity, Dart `shareMain`), the download starts natively in `onCreate`, then the Android share sheet opens with the file(s). Closing the pop-up keeps downloading; the result lands in History plus a notification with Share.
- **App:** Grab page (paste field, copied-link banner, info preview, format/quality chips, Full video / Section with RangeSlider + preview frame, size hint with "Use Best", queue list), History (quality shown, e.g. "MP4 · 2160p VP9 · Max"; multi-file entries), Settings (defaults per link kind, keep-a-copy, offer copied links, yt-dlp update, app update).
- **Formats:** MP4 / WebM / MP3 / M4A × Max / Best (most compatible, H.264 first) / 1080 / 720 / Smallest; pictures JPG (original) / PNG / WebP.
- **Queue:** max 2 downloads at a time (`DownloadQueue.MAX_PARALLEL`), persisted, restored on the next app open or share.
- **Errors** are clear messages (codes in docs/channel-contract.md), never crashes.

## Architecture
- Dart ⇄ Kotlin contract: `docs/channel-contract.md` (MethodChannel `io.github.brandart1.grabbit/downloader`, EventChannel `.../progress`). Change both sides together. Dart is the only writer of settings (FlutterSharedPreferences `flutter.*`, per kind `flutter.format.<kind>` etc.); native owns History (`HistoryStore`).
- **Link kinds** (`LinkKind`, same rules in Dart): youtube, tiktok, instagram_reel, instagram_post, other.
- **yt-dlp on the device:** youtubedl-android 0.18.1 (Python + yt-dlp + ffmpeg 7.1), persistent `--cache-dir`, self-updates from the service (daily), RW lock against downloads. `getInfo` (yt-dlp -J) result cached 30 min (`InfoCache`) and reused by the grab via `--load-info-json`.
- **TikTok:** own Cloudflare Worker `grabbit-api` (https://grabbit-api.brandart1.workers.dev, source `server/`, `GET /v1/resolve?url=…` + header `X-Grabbit-Client`, rate-limited 30/min/IP, TikTok hosts only, no logs). Returns `formats` (with sound), `videoOnly` (DASH H.265 gears, sound separate) + `audio`, and with `images=1` photo slideshows (`kind: "images"`). The phone downloads straight from TikTok's CDN with the returned UA/Referer/Cookie (not IP-bound) and muxes gear + sound with MediaMuxer. Any failure → yt-dlp. Deploy via the Cloudflare MCP (`PUT /accounts/{id}/workers/scripts/grabbit-api`, read and keep the bindings); account subdomain `brandart1`; the other Workers on the account belong to other projects — don't touch them.
- **Instagram:** reels/videos via yt-dlp. Picture posts (`/p/`) via a hidden WebView (`InstagramWebView.kt`, Chrome UA without the WebView markers, captures page JSON/XHR, DOM fallback, cookies/storage cleared afterwards), native logged-out requests (`InstagramClient.kt`) as fallback. Works on the phone (since alpha.8). From the homelab and Cloudflare Instagram only serves its login page, so nothing Instagram can be verified here.
- **YouTube sections:** yt-dlp only selects formats (from the cached info); Kotlin downloads the window's HLS segments 6 at a time (TS/H.264 + ADTS, or fMP4 VP9 up to 2160p60), assembles and cuts without re-encoding (`HlsAssembler`, `SectionWriter`: from the keyframe before the start, MP4 edit list via media3 Mp4Muxer negative timestamps, `Mp4Durations` fixes durations). Fallbacks: yt-dlp `--download-sections` (HLS preferred) → full download + `CopyCutter` → Transformer re-encode. MP3 sections: `Mp3Cutter`.
- **Progress:** byte-based over all files, EMA-smoothed ETA (`Progress.kt`, `YtdlpProgress`). Diagnostics: `adb logcat -s GrabbitTiming GrabbitInstagram GrabbitDownload` (durations/counts only, no URLs).
- media3 version must match video_player_android's ExoPlayer (1.9.2). R8/minify off (youtubedl-android ships no keep rules).

## Hard-won facts (don't re-learn)
- YouTube throttles a single open-ended DASH request (ffmpeg's) to about playback speed; HLS segments and bounded ranges are fast. Parallel segment fetching is what makes sections fast on phones (latency per request).
- YouTube from Cloudflare/homelab without a visitorData token: "Sign in to confirm you're not a bot". With visitorData from the watch page, ANDROID_VR/IOS InnerTube clients return direct URLs (homelab only tested). Not pursued: YouTube stays on yt-dlp.
- TikTok long videos: H.265 gears are video-only DASH; only `Format: "mp4"` entries have sound.
- yt-dlp format filter `[height]` is invalid in current yt-dlp; use `[height>0]`. "Smallest" with `+res` sorting would otherwise pick YouTube's audio-only IAMF format 773.
- WhatsApp re-compresses every video (≈720p; a 1 h 4K video → ~180 MB). A "share a smaller copy" feature was built in alpha.7/8 and removed for that reason.
- Transformer trim optimization never applied on the user's phone; copy cuts replaced it.

## Environment (this machine)
- Debian 13 LXC: JDK 21, Android SDK /opt/android-sdk (platform 36, build-tools 36.0.0), Flutter 3.47.9 at /opt/flutter (shared with better-betteruntis; don't reinstall). Debian's `ffmpeg` was apt-installed for homelab experiments.
- Non-interactive shells: `export ANDROID_HOME=/opt/android-sdk TAR_OPTIONS=--no-same-owner`.
- No Android device here; the user tests on their phone (arm64-v8a). A yt-dlp venv for experiments lived in the session scratchpad; recreate if gone (`python3 -m venv <dir> && <dir>/bin/pip install yt-dlp`).
- Checks before any release: `flutter analyze`, `flutter test`, `cd android && ./gradlew :app:testDebugUnitTest`, `cd server && node --test`, `flutter build apk --debug --target-platform android-arm64`. Signed release builds only happen in GitHub Actions.

## Releases
Tag `vX.Y.Z[-alpha.N|-beta]`, X.Y.Z must equal the pubspec version; notes in `.github/release-notes/<tag>.md` with `## New in this release` (collect changes in `next.md`, rename it at release, start a fresh `next.md`). `release.yml` builds signed per-ABI APKs `grabbit-<tag>-<abi>.apk`; alphas are pre-releases, stable/beta are "latest". The in-app updater picks the device-ABI asset by GitHub's SHA-256 `digest`; alpha builds also get newer alphas, stable builds only stable. Release key in /root/grabbit-keys/ and the repo's Actions secrets.

## Status / handoff
- Released: 0.1.0-alpha.1/2, 1.0.0, 1.0.1, 2.0.0-alpha.1–8, 2.0.0 (2026-12-13, stable), **2.0.1-beta (2026-12-14, latest)**. pubspec `2.0.1+5`. A stable 2.0.1 can reuse it; anything after must bump the version.
- Phone-tested by the user on alpha.6–alpha.8: sections (fast, exact, Best/Max, from 0:00), TikTok videos/long/short links/slideshows, M4A/MP3, Instagram reels and picture posts, share pop-up, queue incl. restore after a kill, per-kind defaults, copied-link banner, size hint, Smallest/720p full downloads.
- Not phone-tested in 2.0.0: History quality labels (alpha.8), the cleanup of leftover `_small.mp4` files.
- In 2.0.1-beta: deleting from History — swiping an entry deletes its file(s) after a confirm, History shows the storage in use, "Delete all" (`removeHistory`/`clearHistory`/`getStorageBytes`). Not phone-tested.
- Known minor: the full-download ETA still jumps a little (user: not worth more work).
- The test Worker `grabbit-probe` was deleted on 2026-12-13; its key file was removed.
- Feature ideas offered but not chosen yet: GIF/animated WebP from a section, subtitles (SRT), save thumbnail/cover, German translation, Quick Settings tile/widget, YouTube playlists, optional Instagram/TikTok login (cookies), saving a TikTok slideshow's sound.
- Step-by-step history of the 2.0.0 work: git log and `.github/release-notes/`.
