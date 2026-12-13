# Dart ⇄ Kotlin channel contract

Both sides must match this file. Change it together with the code.

## Entry points
- `MainActivity` (launcher) runs Dart `main()` — the full app: settings, paste-a-link, history.
- `ShareActivity` (share target for `ACTION_SEND` `text/plain`) is a `FlutterActivity` with a translucent theme
  (`BackgroundMode.transparent`) that runs Dart entrypoint **`shareMain`** (`@pragma('vm:entry-point') void shareMain()` in `lib/main.dart`).
  Dart draws a small centered dialog card over a dimmed background.
  The **native side starts the download** in `onCreate` / `onNewIntent`, before the Flutter engine is up
  (see "Share flow" below); Dart attaches to it with `getShareTask`.

## MethodChannel `io.github.brandart1.grabbit/downloader`
| method | args | returns |
|---|---|---|
| `getShareTask` | – | `null` when not a share launch, else `{url: String?, taskId: String?, event: Map?}`: `url` = the link found in the shared text (null → Dart shows "couldn't find a link"); `taskId` = the download the native side already started for it (null → Dart starts one with `startDownload`); `event` = that task's newest progress event (same map as on the EventChannel; it may already be `done`/`error`). Dart must listen to the EventChannel **before** calling this, so nothing is missed in between. |
| `startDownload` | `{url: String, format: "mp4"\|"webm"\|"m4a"\|"mp3", quality: "max"\|"best"\|"1080"\|"720"\|"smallest", keepCopy: bool, clipStartMs: int?, clipEndMs: int?}` | `String` taskId. Download runs in a foreground service. The calling activity becomes the task's owner (see "Who presents the result"). `clipStartMs`/`clipEndMs` (both or neither; start ≥ 0, end − start ≥ 1000) = keep only that section, see "Sections"; else `PlatformException(code: "bad_args")`. The share pop-up never sends them. |
| `getInfo` | `{url: String}` | `{title: String?, durationMs: int?, thumbnailUrl: String?, previewUrl: String?, previewHeaders: Map<String,String>?, previewIsHls: bool, isLive: bool, sizes: Map<String,int>}` for the Grab page, from `yt-dlp -J --no-playlist` with the same `--cache-dir` as downloads (waits while yt-dlp updates). `durationMs` is null for live/upcoming videos, unknown lengths and posts with several videos. `previewUrl` = a low-resolution (ideally 240–480p H.264, progressive before HLS) stream for the preview player, opened with `previewHeaders`; null if there is none (e.g. audio only). `sizes` = rough bytes of the **whole** video as MP4 (picture + sound) per video quality (`max`, `best`, `1080`, `720`, `smallest`; a quality without an estimate is missing, empty for live videos and when nothing is known; `SizeEstimates` in `Clips.kt`): yt-dlp's filesize / filesize_approx, else bitrate × duration; HLS variants only when nothing else has a size (their bitrate is a peak, ~3× YouTube's real size); the format picked loosely like `Formats.args` (Max: highest resolution, then fps, H.264 before VP9 before the rest, SDR; the others: H.264 first up to their height; checked against yt-dlp's own choice on the two test videos, within 1 %). Dart scales it by a section's share of the length. `getWorkerInfo` sends no `sizes`. A newer `getInfo` call stops the running one, which then fails with code `cancelled`. The full `-J` JSON is kept for the download that follows (see "Info cache"). Errors: `PlatformException` whose code is an error code (see "Error codes") and whose message is yt-dlp's error line(s). |
| `getWorkerInfo` | `{url: String}` | Same map as `getInfo`, for TikTok links only, from the `grabbit-api` Worker (see "TikTok via the Worker"); no yt-dlp. `previewUrl` = the smallest H.264 video (from `formats` or `videoOnly`; the preview needs no sound), `previewHeaders` = the Worker's download headers (User-Agent, Referer, Cookie). Errors: `unsupported` (not a TikTok link, or the Worker is turned off in this build), `worker_failed` (anything else). Dart (`PreferWorkerInfoSource`) then calls `getInfo`. |
| `cancelDownload` | `{taskId: String}` | `null` |
| `shareFile` | `{path: String, mimeType: String}` | `null`; opens the system share sheet (FileProvider URI) |
| `openFile` | `{path: String, mimeType: String}` | `null`; `ACTION_VIEW` (used from history) |
| `fileExists` | `{path: String}` | `bool` |
| `getHistory` | – | `String` JSON array, newest first, of `{title, url, path, mimeType, format, date, clipStartMs?, clipEndMs?}` (`date` = local ISO-8601 without zone; `clipStartMs`/`clipEndMs` only for a section, in ms). The history is owned and written by the native side. |
| `removeHistory` | `{path: String}` | `String` the new history JSON |
| `showToast` | `{message: String}` | `null`; a system toast (stays visible over the share sheet) |
| `updateYtDlp` | – | `String` `"updated"` \| `"up_to_date"` (manual button, always checks); throws `PlatformException(code: "update_failed")`, or `code: "busy"` while a download (or another update) is running |
| `autoUpdateYtDlp` | – | `String` `"updated"` \| `"up_to_date"` \| `"skipped"` (not due, or a download is running); the once-a-day update, see "yt-dlp updates"; throws `update_failed` |
| `getYtDlpVersion` | – | `String?` |
| `requestNotificationPermission` | – | `bool` granted (Android 13+; true below) |
| `getSupportedAbis` | – | `List<String>` `Build.SUPPORTED_ABIS`, most preferred first (e.g. `["arm64-v8a", "armeabi-v7a"]`); the in-app updater picks the release APK `grabbit-<tag>-<abi>.apk` for the first one that has an asset |
| `finish` | – | `null`; closes the calling activity (used by the share dialog) |

`getSharedText` (v1.0.0) is gone; `getShareTask` replaces it.

### Native → Dart (same MethodChannel)
| method | args | meaning |
|---|---|---|
| `shareChanged` | – | Only in `ShareActivity`: a new link was shared into the pop-up that is already open. Dart calls `getShareTask` again and shows the new download. |

### Extracting the URL
First `https?://[^\s<>"]+` match (case-insensitive, `\s` = ECMAScript whitespace), trailing `.,;:!?)]}>'"…` removed,
and the result must be longer than `https://`. Implemented twice with the same rules: Dart `extractUrl`
(`lib/models.dart`, Grab page) and Kotlin `Urls.extract` (`Urls.kt`, share pop-up). Both have the same test cases
(`test/logic_test.dart`, `UrlsTest.kt`); change them together.

## EventChannel `io.github.brandart1.grabbit/progress`
Broadcast stream of maps, one per state change / progress tick:
```
{
  taskId: String,
  state: "queued" | "fetching" | "running" | "processing" | "clipping" | "done" | "error" | "cancelled",
  progress: double,        // 0..100, -1 if unknown (running and clipping)
  etaSeconds: int,         // -1 if unknown
  title: String?,          // video title once known
  filePath: String?,       // on done: absolute path in app storage (shareable via FileProvider)
  mimeType: String?,       // on done
  savedUri: String?,       // on done, if keepCopy: MediaStore uri of the gallery/Downloads copy
  copyError: "permission_denied" | "failed" | null,
                           // on done: set exactly when keepCopy was asked for and savedUri is null
  notified: bool,          // on done/error: true = the owner UI could not present the result, so a
                           // notification was posted; Dart must not open the share sheet then
  errorCode: "private" | "unavailable" | "unsupported" | "network" | "login_required" | "storage"
           | "clip_failed" | "cancelled" | "unknown" | null,
  errorMessage: String?    // raw last line(s) from yt-dlp, for a "details" expander
}
```
"fetching" = yt-dlp is starting and extracting the video info (before the first `[download]` line).
"processing" = yt-dlp finished downloading, ffmpeg merging/converting.
"clipping" = only for a section: the finished download is being cut (progress 0..100 when known), see "Sections".

### Error codes
Checked in this order (first match wins) on yt-dlp's output, in `Errors.code` (`Formats.kt`); texts in `friendlyError` (`lib/models.dart`):
1. `storage` – "No space left on device" / ENOSPC. "Your phone is out of storage space."
2. `private` – private video/account, members-only.
3. `network` – cannot connect, timeouts (also: any other error while the phone is offline).
4. `login_required` – login, cookies, age check, "content is not available … login required".
5. `unsupported` – unsupported URL, no video in the post.
6. `unavailable` – "video unavailable", "has been removed/deleted", "does not exist", "no longer available", HTTP 404/410
   (but not "requested format is not available" or a country block). "This video isn't available anymore. It may have been deleted or made private."
7. `unknown` – everything else.

Not from yt-dlp: `clip_failed` – the download worked but cutting the section failed on this phone (e.g. no decoder for the codec).
"The video was downloaded, but this phone couldn't cut the section." The full file is not kept.

## Formats
- mp4: prefer H.264/AAC in MP4 (plays everywhere, WhatsApp-friendly); merge to mp4.
- webm: best webm.
- m4a / mp3: audio only, extract audio (`-x --audio-format`).
- quality: `max` \| `best` \| `1080` \| `720` \| `smallest`.
  - `best` ("Best (most compatible)", the default) = no height cap, but for mp4 H.264 comes before resolution, so YouTube tops out at 1080p.
  - `max` ("Max (any codec)") = resolution first (`-S res,vcodec:h264,acodec:aac`), H.264/AAC only as tie-breakers; mp4 still ends up
    as MP4 (merge/remux; VP9 or AV1 video inside, which not every app plays). If ffmpeg cannot write that MP4, the download is retried once
    as mkv. For webm, `max` is the same as `best` (the best resolution webm). Audio formats ignore quality (Dart sends `best`).
  - `1080` / `720` cap the height; `smallest` = worst video that still has audio.

## TikTok via the Worker
TikTok links (`*.tiktok.com`, incl. `vm.`/`vt.` short links; Kotlin `TikTok.isTikTok`, Dart `isTikTokUrl`, same test cases)
skip yt-dlp when possible:
- Worker `grabbit-api` (source in `server/`, API in `server/README.md`): `GET <base>/v1/resolve?url=…` with header
  `X-Grabbit-Client: <versionName>`. Base URL = `BuildConfig.GRABBIT_API`, default `https://grabbit-api.brandart1.workers.dev`,
  set at build time with `--dart-define=GRABBIT_API=<url>` (empty = Worker path off).
- The Worker only resolves the link. The phone downloads the files **directly from TikTok's CDN** (OkHttp, `WorkerClient`)
  with the headers the Worker returns (User-Agent, Referer, Cookie); the play URLs are not bound to the Worker's IP.
  Cookies are only sent to TikTok media hosts (`TikTok.isMediaHost`).
- Worker response (full shape in `server/README.md`): `formats` = MP4s with video **and** AAC sound (the only list
  app 2.0.0-alpha.2 reads, so it never holds a silent file); `videoOnly` = TikTok's DASH gears (fragmented MP4, video
  only; longer videos often have their H.265 1080p/720p/540p only like this), same fields plus `audioId`; `audio` =
  their sound (fragmented MP4 with AAC: `id`, `url`, `fallbackUrls`, `headers`, `bitrate`, `size`, `ext` "m4a").
  Each list best first. `videoOnly` is empty when there is no `audio`.
- Only for format `mp4` and `m4a`; `webm` and `mp3` always use yt-dlp. Format choice (`TikTok.choose`/`TikTok.pick`)
  over `formats` + `videoOnly`, heights are the short side (portrait 720×1280 counts as 720); at equal resolution a
  file with sound beats a video-only one:
  `best` = highest-resolution H.264 (else highest overall) — compatibility first, it never trades H.264 for
  resolution (in practice the file with sound; TikTok's DASH gears are H.265); `max` = highest resolution, any codec
  (e.g. the 1080p H.265 video-only gear); `1080`/`720` = best at or below, H.264 preferred, else the smallest;
  `smallest` = lowest resolution, smallest file;
  `m4a` = the separate sound file when there is one (highest bitrate; lowest for `smallest`), remuxed to a normal M4A;
  else the smallest format with its AAC track taken out with the media3 Transformer (state `processing`).
- A video-only choice: the gear and its sound (`audioId`, else the best `audio`) are downloaded **in parallel**
  (progress and ETA over both), then muxed without re-encoding (`Muxer`: MediaExtractor reads the fragmented MP4s,
  MediaMuxer writes one MP4, samples interleaved by time, result checked for both tracks; state `processing`).
- Events: `fetching` while the Worker answers, `running` with progress/ETA during the download, then as usual
  (sections → `clipping`, gallery copy, history, notifications, share). File name like yt-dlp's: `Title_<id>.mp4`
  (ASCII, title ≤ 60 bytes, `TikTok.fileName`).
- **Any** failure on this path (Worker error or non-2xx, network, parse, unsupported post such as a photo slideshow,
  download, mux or audio extraction error) is silent: partial files are deleted, the task goes back to `fetching` and the
  normal yt-dlp download runs. Only cancel stops it. A section cut that fails is still `clip_failed`.

## Info cache
- `getInfo` writes yt-dlp's `-J` output to `cacheDir/info/<sha-256 of the link>.json` (`InfoCache`; only single videos, not
  playlists). It lives **30 min** (the JSON holds signed stream URLs) and is deleted when stale (on the next `getInfo` and with the
  old-download cleanup). No link in file names or logs.
- A download of the same link (`startDownload`, same URL string as `getInfo`) waits while that `getInfo` is still running (max
  90 s, cancel stops the wait), then uses the fresh file: the full download runs yt-dlp with `--load-info-json <file>` (yt-dlp
  selects the format and downloads from it, the link argument is ignored); sections see below. If a download with the cached
  info fails for any reason other than cancel (e.g. expired URLs, HTTP 403), the file is deleted and the normal path (yt-dlp on
  the link) runs again automatically. No cache (share pop-up, expired, TikTok via the Worker): unchanged.

## Sections (Grab page only)
- Dart: `VideoInfoSource` (`lib/video_info.dart`) is the only way the UI gets video info, so a different backend can replace
  yt-dlp's `getInfo` without UI changes. The app uses `PreferWorkerInfoSource`: `getWorkerInfo` for TikTok links, `getInfo` otherwise
  and whenever the Worker fails. The preview is a paused `video_player` (ExoPlayer) on `previewUrl`, seeked
  (debounced 150 ms) to the handle being dragged; the thumbnail shows while it loads or if it fails.
  The slider works in whole seconds (the end may be the exact duration); minimum 1 s; a video needs ≥ 2 s and a known length.
- Native download, first try: **own parallel HLS download** (`DownloadService.downloadSectionHls`, `HlsSection`, `Hls.kt`,
  `HlsAssembler`) for mp4/webm/m4a when the info (cached, else one `yt-dlp -J`) has HLS formats:
  - yt-dlp picks the formats from the cached info with the same rules as below (`--load-info-json … --simulate --print
    %(format_id)s` + `Formats.sectionSelection`, e.g. `270+234-20`, for "max" e.g. `628+234`). Accepted: one HLS video
    (H.264, H.265, VP9 or AV1; MPEG-TS or fragmented MP4) + one HLS audio (packed ADTS; m4a: one HLS audio); anything else
    (DASH, muxed TS, fMP4 audio, other codecs) → next path.
  - YouTube's HLS (checked 2026-12): VOD media playlists without keys. H.264 variants (144p–1080p): segments are
    self-contained MPEG-TS (one H.264 PES per frame, cut from the DASH file of the same quality, `slices=` byte ranges in the
    URL). VP9 variants (602–628, up to **2160p60**; HDR 636–642): fragmented MP4, an `EXT-X-MAP` init segment (`ftyp`+`moov`,
    timescale 1000, no edit list) and `moof`+`mdat` fragments whose `tfdt` is the playlist time, each starting with a
    keyframe. Nothing above 1080p is H.264; AV1 is DASH only. Audio segments are packed ADTS AAC with an ID3 PRIV
    `com.apple.streaming.transportStreamTimestamp`; 3–7 s per segment, same durations in all lists.
  - Both media playlists are fetched, the segments overlapping the window (section ± 3 s, by EXTINF times) plus the init
    segment are downloaded **6 at a time** (OkHttp, both tracks in time order, 3 attempts each, 4xx other than 408/429 is
    final, cancel aborts the calls), then the section is written straight from the segments (copy cut, see "Cut"; no
    intermediate file).
  - Time base ("video time", verified frame-exact by MD5 and sample-exact on the audio against a DASH download): TS video:
    a frame's time = TS PTS − (PTS − DTS of the first keyframe); fMP4 video: its time as media3's FragmentedMp4Extractor
    reads it (`tfdt` + composition offset; checked against the H.264 variant of the same video: same frames at the same
    times); audio = its ID3 timestamp + 1024 samples per frame. Both tracks must cover the whole section (unless the
    playlist ends first; 50 ms slack at the start), else → next path.
  - Progress: `running` with bytes over the estimated total (segment size from YouTube's `slices`, else duration × bitrate,
    corrected by the sizes of finished segments, init segments counted apart; never goes backwards), ETA from an EMA of
    the speed, none in the first 3 s; then `clipping` with 0..100 while the section is written. A 401–410 answer also
    deletes the cached info.
  - **Any** failure → files deleted, state back to `fetching`, the yt-dlp section download below.
- Native download, second try (`DownloadService.downloadSection`, `Sections.kt`, `Formats.sectionArgs`): yt-dlp downloads **only the
  section plus 3 s before and after** (start clamped to 0; an end past the video's end is harmless) with
  `--download-sections "*a-b"`. ffmpeg (7.1, bundled) fetches just those byte ranges and copies the streams; it starts at the
  keyframe before `a` and, in MP4, hides that pre-roll with an edit list, so time 0 of the file is exactly `a`
  (verified frame- and sample-exact against full downloads; media3's Mp4Extractor applies the edit list the same way).
  The cut range is therefore shifted by `a`. Format choice for video sections (mp4 and webm): H.264 first up to the quality
  (YouTube has it up to 1080p; "max" stays resolution first, i.e. YouTube's VP9 HLS up to 2160p), **HLS video preferred** (YouTube throttles ffmpeg's single
  open-ended request for a DASH file to ~1.8× playback speed; HLS is fetched per segment), AAC audio, merged to MP4.
  MP3: constant bitrate 192K, or 96K for `smallest`.
  Uses the cached info with `--load-info-json` when there is one.
  Falls back to the **full download** (as before) when the section download fails or a video section is not MP4
  (WebM/Matroska has no edit list, so its start would be early by up to a GOP). Errors the full download would hit too
  (`private`, `unavailable`, `login_required`, `network`, `storage`) and cancel are reported directly. TikTok via the
  Worker always downloads the whole file.
- Cut (`DownloadService.cutSection`, `Clipper.kt`), without yt-dlp/ffmpeg; the downloaded file is deleted and replaced by
  the section. Own HLS sections come out cut already.
  - **Copy cut first** (`CopyCutter`, `SectionWriter`, `SectionCut.kt`) for video and M4A, from MP4, fragmented MP4 or
    Matroska/WebM (read with media3's extractors): no re-encode, any codec MP4 holds (H.264, H.265, VP9, AV1, AAC, Opus).
    Video samples from the **last keyframe at or before the start** through the last sample (decode order) that shows before
    the end (a B-frame reference that shows later is kept, hidden by the edit); audio from the frame holding the start plus
    ≤ 50 ms preroll to the last frame starting before the end. Times are shifted so the start is 0; samples before it get
    negative times and media3's `Mp4Muxer` (1.9.2) writes an **MP4 edit list** for them (`elst` media_time = how far
    before the start the track begins, the same as ffmpeg's stream copy). `Mp4Durations` then sets every edit, track and
    the movie duration to the section's length (exact end) and adds a plain edit (media_time 0) to a track that has none
    (keyframe exactly at the start), growing `moov` only into the muxer's `free` box or at the end of the file, so no
    sample offset moves. VP9 from WebM without CodecPrivate gets its `vpcC` from the first keyframe header (`Vp9Config`);
    the Opus header is rewritten as a correct big-endian `dOps` (`OpusConfig`; media3's muxer copies it as is). Output
    MP4 (M4A for m4a; **WebM sections are MP4**, history `format` `mp4`).
    Verified on the homelab: ffmpeg decodes exactly the frames of an accurate re-trim of the input (MD5, 7500 frames of
    1080p H.264 with B-frames, 4K VP9, WebM VP9), AAC packets byte-identical and the decoded audio within one sample;
    ffprobe and players see the section's length; media3's Mp4Extractor reports the keyframe at −(start − keyframe) and
    the start frame/audio at 0 (audio preroll trimmed sample-exactly as gapless delay).
    Players that ignore MP4 edit lists (a few) show up to one GOP (a couple of seconds) before the start.
  - If the copy cut can't be done (other container or codec, encrypted, the file doesn't cover the section, any error):
    the old Transformer path. SDR H.264/H.265 in MP4 (`TrimPlan`) → **trim optimization**
    (`experimentalSetTrimOptimizationEnabled(true)`, same video codec, `HDR_MODE_KEEP_HDR`): only the frames from the cut to
    the next keyframe are re-encoded; if it fails, the full re-encode: video to H.264 (HDR tone-mapped to SDR), audio
    to AAC, in MP4.
  - mp3 → `Mp3Cutter` (frame copy, no re-encode; within half a frame ≈ 13 ms; Xing/Info frame dropped, ID3 tags kept).
- Progress: state `running` during the section download (UI: "Downloading section…"), then `clipping` ("Cutting…", 0..100;
  a copy cut takes about a second per few hundred MB on the homelab).
- File name: the download's name plus the range, e.g. `Title_id_0m42s-1m10s.mp4` (`Clips.fileName`).
- The history entry has `clipStartMs`/`clipEndMs`; the History page shows "Section 0:42–1:10".

## Share flow (native start)
1. `ShareActivity.onCreate` (before the Flutter engine exists) and `onNewIntent`: take `EXTRA_TEXT`, extract the URL natively,
   read the default settings and call the service. The pop-up activity is the task's owner.
2. Settings storage: Dart saves them with `shared_preferences` (`lib/store.dart`); native reads the same storage read-only
   (`FlutterPrefs` in `Prefs.kt`): file `FlutterSharedPreferences`, keys `flutter.format` (String), `flutter.quality` (String),
   `flutter.keepCopy` (Boolean). Unknown or missing values fall back to mp4 / best / false on both sides; audio formats use quality `best`.
3. Dart `shareMain` listens to the EventChannel, calls `getShareTask` and follows that task (progress, Cancel via `cancelDownload`).
   No URL → the Dart "couldn't find a link" message. Retry after an error → Dart `startDownload` (the pop-up then presents the new task).
4. A second share while the pop-up is open: native starts the new download, the pop-up presents the new task and Dart gets `shareChanged`.
   The earlier download keeps running; its result goes to History and a notification.

## Who presents the result
The service owns the result of every download:
- On success it writes the History entry itself (before the `done` event). Dart never writes history.
- Each task has an owner: the activity that started it (`ShareActivity` for shared links, otherwise the activity whose Dart called `startDownload`).
  When the task ends, the owner "can present" if it is started (between `onStart` and `onStop`), not finishing, and still showing that task
  (for the pop-up: no newer share took it over).
  - Can present → `notified: false`. The pop-up's Dart calls `shareFile` and `finish`; the Grab page shows its result card.
  - Cannot (Home pressed, screen off, newer share, activity destroyed) → `notified: true` and a notification in channel "Finished downloads":
    "Download finished" with a **Share** action (share sheet) and tap → opens the file (or the app if no player is installed);
    for errors "Download failed", tap → app. A pop-up that is still alive in the background for that task is closed.
- `copyError`: the pop-up shows "Couldn't save a copy to your gallery." as a toast (`showToast`) right before the share sheet; the Grab page
  shows it on the result card; the notification text includes it.

## yt-dlp updates
- One timestamp pair, native (`UpdateClock`, SharedPreferences file `grabbit`): last success and last attempt.
  An automatic update is due 24 h after the last success and not within 1 h of the last attempt.
- After a download ends and no other task is left, the service runs the update if due (stable channel), staying in the foreground
  ("Updating the downloader…") until it is done. The result of the download was delivered before, so the share sheet is not delayed.
- `autoUpdateYtDlp` (Dart, when the full app opens) uses the same clock, so nothing updates twice. `updateYtDlp` (button) always checks and resets the clock.
- An update never runs while a yt-dlp process is active (read/write lock in `YtdlpUpdate`): automatic updates are skipped, the button gets `busy`.
  A download that starts during an update waits in `fetching` until it is installed.
- If a download fails with `unknown` or `unsupported`, no other download is running and the last update attempt is more than 1 h ago,
  the service checks for an update; if a newer yt-dlp was installed, it retries the download once (state goes back to `fetching`).

## Implementation notes (native, 2026-12-11, updated for v1.0.1)
- webm is real webm only where the site offers it (YouTube). Otherwise the file is the site's native container, so `mimeType` and the extension follow the actual file.
- Files are in `filesDir/downloads/<taskId>/…` with ASCII-only names and are deleted after 7 days.
- A new EventChannel listener gets the latest event of each unfinished task replayed. The last event of the 16 most recently
  finished tasks is kept for `getShareTask`.
- History: SharedPreferences file `grabbit`, key `history` (max 30 entries, one per file path). On first use the v1.0.0 history
  (`flutter.history` in `FlutterSharedPreferences`, written by Dart then) is imported.
- Full yt-dlp downloads (`YtdlpProgress`): `progress` and `etaSeconds` cover **all** files of the download (YouTube: video,
  then audio), not one stream at a time. yt-dlp runs with `--newline --progress-template "download:[download] GRABBIT
  status|format_id|downloaded_bytes|total_bytes|total_bytes_estimate|eta"` and `--print-to-file before_dl:…` (the chosen
  formats, duration, total size, bitrate and each requested format's filesize / filesize_approx / tbr) into the task's meta
  folder. Expected total = sum over the requested formats (a file's own `total_bytes` replaces the estimate once known; a
  format that only shows up in the progress is added); done = sum of `downloaded_bytes`. `progress` never goes backwards
  (`MonotonicPercent`); the ETA is `EtaEstimator` on those bytes with the speed averaged over about the time so far
  (`tauFraction` 1, at least 8 s), none in the first 3 s. Why: yt-dlp's ETA restarts at the audio file and is measured per
  10 MB chunk of a DASH file, so it jumps several-fold at every chunk (recorded on the homelab: 37 s → 248 s → 37 s within
  seconds for a 4K download); a slow (throttled) chunk on a phone moved the old smoothed ETA by minutes.
  yt-dlp's own section download (ffmpeg, fallback) still uses yt-dlp's percent/ETA, smoothed (`EtaSmoother`: median of the
  last 5 values, then an EMA with a 5 s time constant; none in the first 3 s of each stream).
- Timing log: `adb logcat -s GrabbitTiming` shows one line per phase (`info`, `info-cache hit|miss`, `select formats=…`,
  `hls-playlists`, `hls-download segments= bytes= workers=`, `hls-cut path=copy codec= videoFrames= audioFrames= bytes=`,
  `hls-section`, `hls-section-failed reason=…`, `ytdlp-section`, `ytdlp-download cachedInfo=`,
  `cut path=copy|transformer-trim|transformer|mp3 sectionMs= bytes=`, `cut-copy-failed reason=…`,
  `task state= path= format= quality=`, `ytdlp-init` when yt-dlp/ffmpeg had to be unpacked first, `ytdlp-update-wait` when a
  yt-dlp run waited for a yt-dlp update) with durations in ms. Never links, titles or file names.
- Extra PlatformException codes: `bad_args`, `file_missing`, `no_app`, `native_error`, `busy`.
- keepCopy on Android 7–9 asks for WRITE_EXTERNAL_STORAGE. If denied, or if the copy fails, `done` arrives with `savedUri: null`
  and `copyError` set (not an error).
- JVM unit tests for `Formats`, `Errors`, `Urls`, `HistoryJson`, `UpdateClock`, `ClipRange`, `Clips`, `InfoJson`, `Mp3Cutter`, `TikTok`,
  `Hls`/`TsDemuxer`/`Adts`/`HlsTiming`/`HlsAssembler`/`HlsSection.plan`, `VideoTrim`/`AudioTrim`/`CopyCutter`/`Mp4Durations`/
  `Vp9Config`/`OpusConfig` (small ffmpeg-made TS/ADTS/MP4/WebM fixtures, results read back with media3's Mp4Extractor; `src/test/java/android/...` holds JVM stand-ins for TextUtils/Pair/SparseArray), `EtaEstimator`,
  `EtaSmoother`, `SizeEstimate`, `YtdlpProgress` (replays yt-dlp progress recorded on the homelab, `src/test/resources/progress/`),
  `SizeEstimates` (formats of real `-J` output, `src/test/resources/info/`), `InfoCache`: `cd android && ./gradlew :app:testDebugUnitTest`. Manual checks against real segments
  or YouTube: `HlsSampleTest`, `HlsSectionTest.liveDownload`, `CopyCutTest.manualCut`/`manualProbe` (environment variables
  in their docs; skipped otherwise).
- Worker tests: `cd server && node --test`.
