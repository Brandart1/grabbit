# Grabbit — project brief for Claude

Name decided: **Grabbit** (logo: a play on "rabbit"). Package id `io.github.brandart1.grabbit`. Folder /root/grabbit. Public repo: github.com/Brandart1/grabbit.
This project is separate from better-betteruntis. Don't mix their notes, memory or rules.

## Goal
An Android app that videos can be shared into from TikTok, Instagram (Reels) and YouTube (Shorts and normal videos), including videos without a download button. It's similar in purpose to web tools like ssstik.io, but runs as an app.

## Required behaviour
1. **Share target:** it appears in the Android share sheet for links (`ACTION_SEND`, `text/plain`) from the TikTok, Instagram and YouTube apps and browsers.
2. **Sharing a link:**
   - The app comes up as a small overlay or dialog-style activity, not the full app.
   - It extracts the URL from the shared text, then downloads the video in the **default format** with a progress indicator and cancel.
   - **Right after the download it opens the Android share sheet** (`ACTION_SEND` with the file via a `FileProvider` content URI and the correct MIME type) so the file can be sent on (WhatsApp, Telegram, gallery …).
   - Then it closes.
3. **Opening the app normally:**
   - Settings: default format (e.g. MP4 / WebM / MOV-compatible / audio only M4A/MP3, plus quality: best / 1080p / 720p / smallest).
   - Whether to also keep a copy in the gallery or Downloads folder.
   - Optionally a paste-a-link field and a short history of downloads.
4. **Errors** (private video, unsupported site, no network) are shown as a clear message, not a crash.
5. **Licence and privacy:** GPLv3, no ads, no analytics or trackers, no account. Downloads go directly from the device to the site. Our own Worker `grabbit-api` (Cloudflare) only resolves links (TikTok for now); it sees the shared link but never the video, keeps no logs, and the app falls back to on-device yt-dlp.

## Technical direction (proposal, to confirm with the user)
- **Downloader:** yt-dlp (it covers TikTok, Instagram and YouTube and is maintained) via the library `youtubedl-android` (JunkFood02/yausername). It bundles Python, yt-dlp and ffmpeg for Android and can update yt-dlp at runtime. Sites change often, so **a yt-dlp self-update in the app is essential**. Format conversion or merging (e.g. YouTube's separate video and audio streams to MP4) needs its ffmpeg module.
- **UI (decided):** Flutter (Dart UI in `lib/`), with the downloader in native Kotlin behind a platform channel. The Dart/Kotlin interface is fixed in `docs/channel-contract.md`; change both sides together.
- **Prior art:** Seal (GPLv3, Kotlin, yt-dlp) is an existing app close to this. Its code can be read for how it uses youtubedl-android. Don't copy its name, branding or look, and attribute any code reused under GPLv3.
- **Constraints:** minSdk around 24. Mind APK size (Python + ffmpeg are large; consider per-ABI splits). Downloads must run in a foreground service so they survive the activity being backgrounded.
- **Instagram and TikTok** sometimes need cookies or a login for some posts. Start without them and note it as a later option.

## Environment (this machine)
- Debian 13 LXC: JDK 21 at /usr/bin/java, Android SDK at /opt/android-sdk (platform 36, build-tools 36.0.0), Flutter 3.47.9 at /opt/flutter (shared with better-betteruntis; use it, don't reinstall).
- In non-interactive shells, export `ANDROID_HOME=/opt/android-sdk TAR_OPTIONS=--no-same-owner` explicitly.
- No Android device or emulator is attached here. The user tests APKs on their phone, so builds must produce an installable APK.

## Workflow expectations (user preferences)
- Keep the user's personal data private.
- Prefer maintained packages over hand-rolled code.
- Remote: github.com/Brandart1/grabbit (public). Commit in small steps; don't push secrets.
- Keep signing keys outside the repo.

## Build
`export ANDROID_HOME=/opt/android-sdk TAR_OPTIONS=--no-same-owner; /opt/flutter/bin/flutter build apk --split-per-abi` (the user's phone is most likely arm64-v8a).

## Releases
Same scheme as better-betteruntis: tag `vX.Y.Z[-alpha.N|-beta]`, X.Y.Z must equal the pubspec version, notes in `.github/release-notes/<tag>.md` with `## New in this release` (keep `next.md` up to date with every pushed change). `release.yml` builds signed per-ABI APKs `grabbit-<tag>-<abi>.apk`; alphas are pre-releases. The in-app updater (ported from better-betteruntis, `lib/app_update.dart` etc.) picks the asset for the device ABI and needs GitHub's SHA-256 `digest`. Release key: /root/grabbit-keys/ (outside the repo, also in the repo's Actions secrets).

## Status
- 2026-12-11: v0.1.0-alpha.1 and alpha.2 released; the user tested alpha.2 on their phone and reported that everything works (sharing, real links, in-app update).
- 2026-12-11: v1.0.0 released as the first stable version.
- 2026-12-11: v1.0.1: native-owned history and result notifications, native share start, yt-dlp auto-update from the service, max quality, new error codes, backup disabled, CI builds APK + Kotlin tests. Riskiest untested parts (check on device if something breaks): service start in ShareActivity.onCreate, Share action in the finished notification, second share while one runs (`shareChanged`), max quality muxing to MP4, history import from 1.0.0.
- 2026-12-13: v2.0.0-alpha.1: Grab page "Full video / Section": `getInfo` (yt-dlp -J) behind Dart `VideoInfoSource`, RangeSlider with a video_player preview frame, exact cut after the download with media3 Transformer (H.264/AAC MP4; WebM sections become MP4; M4A stays M4A) or `Mp3Cutter` for MP3, state `clipping`, error `clip_failed`, range in history and file names. media3 version must match video_player_android's ExoPlayer (now 1.9.2). Untested on a device: preview streams (YouTube URLs may refuse ExoPlayer), Transformer speed/encoder limits on long or 4K sections, MP3 cuts in players.
- 2026-12-13: Custom download service (replace yt-dlp) explored. Private probe Worker `grabbit-probe` (brandart1.workers.dev, key in /root/grabbit-keys/probe-key): TikTok works from Cloudflare (page JSON `__UNIVERSAL_DATA_FOR_REHYDRATION__`, fast); YouTube InnerTube (ANDROID_VR/IOS clients) returns direct URLs from the homelab only with a visitorData from the watch page, untested from Cloudflare with visitorData; Instagram graphql refused/rate-limited without login from both.
- 2026-12-13: TikTok via own Worker `grabbit-api` (https://grabbit-api.brandart1.workers.dev, `server/`, `GET /v1/resolve`, ~0.5–0.8 s): the app downloads MP4/M4A directly from TikTok's CDN with the Worker's headers (verified: play URLs resolved on Cloudflare download fine from the homelab IP with UA+Referer+Cookie, 403 without the cookie, so they are not IP-bound and no proxy endpoint exists); any failure falls back to yt-dlp; MP3/WebM, YouTube, Instagram stay on yt-dlp. Untested on a device: the whole TikTok path, short links (no live one found to test), M4A extraction.
- 2026-12-13: Faster sections: yt-dlp `--download-sections` fetches only the section ±3 s (MP4 edit list makes the start exact, verified on the homelab with ffmpeg 7.1 = the bundled version; HLS video preferred because YouTube throttles ffmpeg's DASH requests to ~1.8× playback), full download as fallback; H.264 preferred up to 1080p; Transformer trim optimization for SDR H.264/H.265 MP4 (full H.264 re-encode otherwise). Untested on a device: the section download through youtubedl-android's ffmpeg, trim optimization on real encoders, HEVC sections.
- 2026-12-13: TikTok long videos: their H.265 DASH gears (1080p etc.) are video-only fragmented MP4 with the sound in `bitrateAudioInfo`. Worker now returns `formats` (with sound only; alpha.2-compatible), `videoOnly` (+`audioId`) and `audio`; the app picks across both (best = H.264 with sound, max = highest resolution), downloads gear + sound in parallel and muxes with MediaExtractor/MediaMuxer (no re-encode); M4A remuxed from the sound file. Verified on the homelab: live Worker URLs download, ffmpeg -c copy of the same inputs gives HEVC+AAC. Untested on a device: MediaMuxer with fragmented HEVC input, parallel progress.
- 2026-12-13: Info cache + own HLS sections (after alpha.3 feedback: info fetched twice, 4 min of a 1 h video took minutes on the phone, ETA jumping 1 min ↔ 1 h): `getInfo` keeps yt-dlp's JSON 30 min, the Grab reuses it (`--load-info-json`, retried without it on failure); sections: yt-dlp only picks formats from it, Kotlin downloads the window's HLS segments 6 at a time and muxes TS/H.264 + packed ADTS with media3 Mp4Muxer, then the usual exact cut; fallbacks yt-dlp sections → full download. Homelab (test video, 1800–2040 s, 1080p, 94 segments, 64.8 MB): 1 connection 26–28 s, 6 connections 6.5–7.5 s incl. playlists and mux; result frame-exact (MD5) and sample-exact vs DASH, media3 Mp4Extractor reads the same times. Smoothed ETA (EMA speed / yt-dlp ETA median+EMA), `GrabbitTiming` logcat lines. Untested on a device: the whole HLS path (speed over mobile networks, Mp4Muxer output into Transformer trim optimization), waiting for a running getInfo, `--load-info-json` through youtubedl-android.
- 2026-12-13: Copy cuts + 4K sections (after alpha.4 feedback: "Cutting…" very slow, Max ~15 min): sections are cut without re-encoding (`CopyCutter`/`SectionWriter`: keyframe before the start to the end, negative times → media3 Mp4Muxer's MP4 edit list, `Mp4Durations` trims edit/track/movie durations and adds an edit where the muxer wrote none); own HLS sections are cut while assembling (no intermediate file) and also take fMP4 variants (YouTube VP9 HLS up to 2160p60, `EXT-X-MAP`); WebM/MKV fallbacks copy VP9/Opus into MP4; Transformer only as fallback. Homelab: 5-min 1080p H.264 section 6.4 s (download 4.5 s, cut 1.2 s), 5-min 2160p60 VP9 49.7 s (925 MB, cut 1.9 s); frame-exact by MD5 (H.264 B-frames, 4K VP9, WebM), media3 Mp4Extractor sees the start at 0. The 1 h test video has nothing above 1080p (Max = Best = 270+234 there). Untested on a device: copy-cut speed on phone storage, 4K VP9 playback, players that ignore edit lists (start up to a GOP early).
- 2026-12-13: After alpha.5 feedback (full 4K ETA jumps, wants a size warning, Best section at 0:00 slower than Max): full yt-dlp downloads report raw bytes (`--progress-template`) and all requested formats' sizes (`--print-to-file before_dl`), progress/ETA over video+audio together (`YtdlpProgress`, ETA = EMA with time constant ≈ time so far; tests replay homelab recordings: yt-dlp's own ETA jumped 37 s → 248 s at every 10 MB chunk). `getInfo` returns `sizes` per quality (`SizeEstimates`, within 1 % of yt-dlp's pick); Grab page hint > 1.5 GB when Best ≤ half, "Use Best". Best-vs-Max at 0:00 not reproducible on the homelab (own HLS path works at start 0 for Best and Max on 10 videos: 0–300 s 4K video Best 10.3 s/170 MB, Max 36.8 s/920 MB); the only quality-dependent code is TS (Best) vs fMP4 (Max) assembly, and the TS demuxer allocated 12× its input (64 KB per frame, large objects on ART) → now one reused buffer (4.5×), output packet-identical; `ytdlp-init`/`ytdlp-update-wait` timing lines added to catch waits. Also fixed: Smallest MP4 used an invalid yt-dlp filter `[height]`. Untested on a device: the new ETA on a phone, the hint, whether Best at 0:00 is now as fast as expected (ask for `adb logcat -s GrabbitTiming` if not).
- 2026-12-13: v2.0.0-alpha.6 phone-tested by the user: size hint + "Use Best", sections from 0:00 at Best and Max, Smallest and 720p full downloads (1 h video: seconds / ~1 min), ETA good enough (small jumps left, not worth more work). WhatsApp: a full 1 h 4K video sends (WhatsApp compresses it to ~180 MB, ~15 min upload); an earlier section share (alpha.5) failed near the end and fell back to SD, cause still open (suspects: MP4 edit list, VP9).
R8/minify is off (youtubedl-android ships no keep rules). Possible next steps: cookies/login for Instagram and TikTok, translations.
