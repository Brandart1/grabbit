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
| `startDownload` | `{url: String, format: "mp4"\|"webm"\|"m4a"\|"mp3", quality: "max"\|"best"\|"1080"\|"720"\|"smallest", keepCopy: bool, clipStartMs: int?, clipEndMs: int?, imageFormat: "jpg"\|"png"\|"webp"?}` | `String` taskId. `imageFormat` (missing or unknown = jpg) only matters for Instagram posts with pictures (see "Instagram posts"); `format`/`quality` are then used if the post turns out to have videos only. Download runs in a foreground service. The calling activity becomes the task's owner (see "Who presents the result"). `clipStartMs`/`clipEndMs` (both or neither; start ≥ 0, end − start ≥ 1000) = keep only that section, see "Sections"; else `PlatformException(code: "bad_args")`. The share pop-up never sends them. |
| `getInfo` | `{url: String}` | `{title: String?, durationMs: int?, thumbnailUrl: String?, previewUrl: String?, previewHeaders: Map<String,String>?, previewIsHls: bool, isLive: bool, sizes: Map<String,int>}` for the Grab page, from `yt-dlp -J --no-playlist` with the same `--cache-dir` as downloads (waits while yt-dlp updates). `durationMs` is null for live/upcoming videos, unknown lengths and posts with several videos. `previewUrl` = a low-resolution (ideally 240–480p H.264, progressive before HLS) stream for the preview player, opened with `previewHeaders`; null if there is none (e.g. audio only). `sizes` = rough bytes of the **whole** video as MP4 (picture + sound) per video quality (`max`, `best`, `1080`, `720`, `smallest`; a quality without an estimate is missing, empty for live videos and when nothing is known; `SizeEstimates` in `Clips.kt`): yt-dlp's filesize / filesize_approx, else bitrate × duration; HLS variants only when nothing else has a size (their bitrate is a peak, ~3× YouTube's real size); the format picked loosely like `Formats.args` (Max: highest resolution, then fps, H.264 before VP9 before the rest, SDR; the others: H.264 first up to their height; checked against yt-dlp's own choice on the two test videos, within 1 %). Dart scales it by a section's share of the length. `getWorkerInfo` sends no `sizes`. A newer `getInfo` call stops the running one, which then fails with code `cancelled`. The full `-J` JSON is kept for the download that follows (see "Info cache"). Errors: `PlatformException` whose code is an error code (see "Error codes") and whose message is yt-dlp's error line(s). |
| `getWorkerInfo` | `{url: String}` | Same map as `getInfo`, for TikTok links only, from the `grabbit-api` Worker (see "TikTok via the Worker"); no yt-dlp. `previewUrl` = the smallest H.264 video (from `formats` or `videoOnly`; the preview needs no sound), `previewHeaders` = the Worker's download headers (User-Agent, Referer, Cookie). A **photo slideshow** (see "TikTok photo slideshows") answers like `getPostInfo`: `imageCount` = its pictures, `videoCount` 0, `durationMs`/`previewUrl` null, `sizes` empty, `title` = the caption or "Photos by @user"; the Grab page then shows picture formats. Errors: `unsupported` (not a TikTok link, or the Worker is turned off in this build), `worker_failed` (anything else). Dart (`PreferWorkerInfoSource`) then calls `getInfo`. |
| `getPostInfo` | `{url: String}` | Same map as `getInfo`, for Instagram post links (`/p/`) only, from our own extractor (see "Instagram posts"), plus `imageCount: int`, `videoCount: int`. `durationMs`/`previewUrl` null, `sizes` empty. Errors: `unsupported` (not a post link, or nothing in it), `login_required`, `private`, `unavailable`, `network`, `unknown`. Dart (`PreferWorkerInfoSource`) uses it only when `imageCount > 0` and calls `getInfo` (yt-dlp) otherwise and on any error. The post is cached in memory for the download that follows. |
| `cancelDownload` | `{taskId: String}` | `null` (also cancels a smaller copy) |
| `startSmallCopy` | `{path: String, title: String?, targetBytes: int?}` | `String` taskId of a "smaller copy" job for the finished video at `path` (see "Smaller copies"; `targetBytes` default 100 000 000). Runs in the service like a download (events, owner/notified, cancel), writes **no** history. Errors: `file_missing` (not a file in the downloads folder). |
| `takeSmallCopyRequest` | – | MainActivity only: `{path, title}` of a "Share smaller" tap in a finished-download notification that opened the app, once (then null); null elsewhere. |
| `shareFile` | `{path: String, mimeType: String}` | `null`; opens the system share sheet (FileProvider URI) |
| `shareFiles` | `{paths: List<String>, mimeTypes: List<String>}` | `null`; one share sheet for several files (`ACTION_SEND_MULTIPLE`, FileProvider URIs, type = the common MIME type: the type itself when all are equal, `image/*` or `video/*` when they share the top level, else `*/*`; `Formats.commonMime`). Used for Instagram posts. Errors like `shareFile` (`file_missing` if any file is gone). |
| `openFile` | `{path: String, mimeType: String}` | `null`; `ACTION_VIEW` (used from history) |
| `fileExists` | `{path: String}` | `bool` |
| `getHistory` | – | `String` JSON array, newest first, of `{title, url, path, mimeType, format, date, clipStartMs?, clipEndMs?, files?, thumbnail?, width?, height?, videoCodec?, audioKbps?, quality?}` (`date` = local ISO-8601 without zone; `clipStartMs`/`clipEndMs` only for a section, in ms). Since 2.0.0-alpha.8 the native side records what the file really is (`MediaFacts.probe`, MediaExtractor on the finished file, whichever path made it): `width`/`height` (pixels) and `videoCodec` (`H.264`, `H.265`, `VP9`, `AV1`, …) for video, `audioKbps` for audio-only files (the track's bitrate, else size × 8 / length, snapped to 8 kbps steps when within 2), and `quality` = the quality setting of the grab (`max`/`best`/`1080`/`720`/`smallest`; video formats only). Picture posts have none. History shows `MP4 · 2160p VP9 · Max` / `M4A · 128 kbps` (resolution = the short side; settings `1080`/`720` as `≤1080p`/`≤720p`); older entries keep "MP4 video". Instagram posts with pictures: **one** entry per post, `files` = `[{path, mimeType}]` of all items in order (`path` = the first, `mimeType` = their common type), `format` = the image format (`jpg`/`png`/`webp`), `thumbnail` = path of the first picture. Dart opens/shares such an entry with `shareFiles` (all items). The history is owned and written by the native side. |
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
| `smallCopyRequested` | – | Only in `MainActivity`: a "Share smaller" notification tap reached the running app. Dart calls `takeSmallCopyRequest`. |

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
  job: "download" | "smallCopy",   // what the task is (missing = download)
  url: String?,            // the link of a download (null for a smaller copy)
  waiting: bool,           // state queued and behind MAX_PARALLEL earlier tasks (see "Queue")
  state: "queued" | "fetching" | "running" | "processing" | "clipping" | "converting" | "done" | "error" | "cancelled",
  progress: double,        // 0..100, -1 if unknown (running and clipping)
  etaSeconds: int,         // -1 if unknown
  title: String?,          // video title once known
  filePath: String?,       // on done: absolute path in app storage (shareable via FileProvider);
                           //   the first file when there are several
  mimeType: String?,       // on done (of filePath)
  filePaths: [String]?,    // on done: all files in order (one, or every item of an Instagram post)
  mimeTypes: [String]?,    // on done: their MIME types
  savedUri: String?,       // on done, if keepCopy: MediaStore uri of the gallery/Downloads copy
                           //   (of the first file; null unless every file was copied)
  copyError: "permission_denied" | "failed" | null,
                           // on done: set exactly when keepCopy was asked for and savedUri is null
  notified: bool,          // on done/error: true = the owner UI could not present the result, so a
                           // notification was posted; Dart must not open the share sheet then
  errorCode: "private" | "unavailable" | "unsupported" | "network" | "login_required" | "storage"
           | "clip_failed" | "export_failed" | "file_missing" | "cancelled" | "unknown" | null,
  errorMessage: String?,   // raw last line(s) from yt-dlp, for a "details" expander
  overTarget: bool,        // smaller copy fetched again: even the smallest sensible version (≈ 360p) is over the target
  expectedBytes: int       //   … and its estimated size (0 = unknown / not applicable)
}
```
"queued" = registered, waiting for a slot of the worker pool (`waiting: true`) or about to start (`waiting: false`; Dart shows
"Starting…").
"fetching" = yt-dlp is starting and extracting the video info (before the first `[download]` line).
"processing" = yt-dlp finished downloading, ffmpeg merging/converting.
"clipping" = only for a section: the finished download is being cut (progress 0..100 when known), see "Sections".
"converting" = only for a smaller copy (`startSmallCopy`): re-encoding (progress 0..100 when known), see "Smaller copies".
A smaller copy that is fetched again from the site goes through `fetching` → `running` (→ `clipping` for a section) instead.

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

## Link kinds
`LinkKind.of` (Kotlin, `LinkKind.kt`) and `linkKindOf` (Dart, `lib/models.dart`) give the same answer; both are tested with the
same cases (`LinkKindTest.kt`, `test/link_kind_test.dart`); change them together. Only `^https?://` links (case-insensitive);
host = the part before the first `/`, `?` or `#`, without user info (`…@`), port, trailing dots and a leading `www.`, lower case.
- `youtube`: `youtu.be`, `youtube.com` or `youtube-nocookie.com` and their subdomains (`m.`, `music.`).
- `tiktok`: `tiktok.com` and subdomains (`vm.`, `vt.`).
- `instagram_post`: `instagram.com` and subdomains, path `^(/<user>)?/p/<shortcode>` (like yt-dlp's InstagramIE; `<user>` is
  not `share`, case-insensitive).
- `instagram_reel`: every other `instagram.com` link (`/reel/`, `/reels/`, `/tv/`, stories, `/share/…`).
- `other`: everything else.

## Defaults per kind (Settings)
- Video defaults per **video kind**: `youtube`, `tiktok`, `instagram` (reels, video posts, and the videos-only fallback of
  `/p/` links), `other`. `instagram_post` and `instagram_reel` both use `instagram`: a `/p/` link is pictures or a video only
  once it has been read. One picture format (`imageFormat`: jpg/png/webp, Settings "Picture posts") for Instagram posts with pictures and
  TikTok photo slideshows. "Also save a copy"
  stays one global switch.
- Storage (Dart's `shared_preferences`, file `FlutterSharedPreferences`, keys with the plugin's `flutter.` prefix; Dart's
  `Store` is the only writer, the native side reads them, `DownloadSettings.forKind` in `Prefs.kt`):
  `flutter.format.<kind>` / `flutter.quality.<kind>` (String), `flutter.imageFormat` (String), `flutter.keepCopy` (Boolean).
- Migration: `flutter.format` / `flutter.quality` (the single default before 2.0.0-alpha.7) are only read: a kind without its
  own key takes them (each key on its own), so every video kind starts with the old default; nothing is rewritten. Dart writes
  all kinds' keys on every settings change. Missing/unknown values: mp4 / best / jpg / false; audio formats send quality `best`.
- The share pop-up starts with the default of the link's kind (native, before Flutter is up); its Retry (Dart) uses
  `AppSettings.forLink`. The Grab page preselects the kind's default of the link in the field (`other` while it is empty);
  a format/quality picked on the page wins for that grab.

## Copied links (Dart only)
- The Grab page offers a copied link in a banner above the field ("Grab copied link?" + `host/path`, Grab / Dismiss;
  nothing is filled in or started before Grab). No native code: Flutter's `Clipboard` behind `ClipboardReader`
  (`lib/clipboard_offer.dart`).
- When: at start-up and each time the app comes back from the background (`hidden`/`paused` → `resumed`; Flutter reports
  `resumed` on Android only once the window has focus, which Android 10+ needs to read the clipboard), and only while the
  Grab tab is shown (else when the user switches to it). An `inactive` spell alone (notification shade) is no new visit.
  At most one read per visit; first `Clipboard.hasStrings` (only the clip's description, no toast), then one
  `getData('text/plain')` (Android 12+ shows its "pasted from your clipboard" toast for that read).
- What: the first link in the text (`extractUrl`), only for YouTube/TikTok/Instagram links (`linkKindOf` ≠ other), not
  the link in the field, not the last link offered or grabbed (`flutter.clipboardLastLink`, written when offered and on
  every Grab), not while a grab runs. Settings switch "Offer copied links" (`flutter.clipboardCheck`, Bool, default on;
  off = no clipboard access at all). Both keys are Dart-only.

## Instagram posts
yt-dlp saves no pictures, so `/p/` links (kind `instagram_post`) go through our own extractor on the phone first
(`Instagram.kt` pure and JVM-tested, `InstagramWebView.kt` + `InstagramClient.kt` on the phone). No login.

### Hidden WebView (first, since 2.0.0-alpha.8)
The 2.0.0-alpha.7 phone test got only `login_required` from the native requests below (OkHttp has no browser TLS fingerprint;
yt-dlp itself needs curl-cffi impersonation for the GraphQL step), while yt-dlp's reels still worked. So `InstagramClient.post`
first loads the post page in a **hidden WebView** (`InstagramWebView.read`, blocking, not on the main thread):
- Created on the main looper with the **application context** (works from the service, no window, no activity), laid out
  off-screen at 1080×2280, `onResume`/`resumeTimers`. JavaScript and DOM storage on; images not loaded (`blockNetworkImage`, the
  links are in the page); no cache (`LOAD_NO_CACHE`); no file/content access, no pop-ups; navigation only to `https://*.instagram.com`
  (no app links / `intent:`).
- User agent: WebView's default minus its markers (`; wv`, `Version/4.0`, `Build/…`; `Instagram.chromeUserAgent`), i.e. what
  Chrome on the same phone sends — the common practice; a desktop UA would get the desktop page and not match the fingerprint.
  `X-Requested-With: <package>` off where WebView supports it (`androidx.webkit` `REQUESTED_WITH_HEADER_ALLOW_LIST`).
- Loads `https://www.instagram.com/p/<shortcode>/`. A **document-start script** (`HOOK_SCRIPT`, `androidx.webkit`
  `addDocumentStartJavaScript`; injected in `onPageStarted` where unsupported) keeps the page's own XHR/fetch answers that
  contain one of the media keys (max 30). Once the page finished (or 4 s after the load began), every 0.7 s `PAGE_SCRIPT`
  (evaluateJavascript) reports `{path, loginForm, notFound, scripts, captured, dom}`: the page's `<script type="application/json">`
  texts and the captured answers that mention the shortcode and one of `xdt_api__v1__media__shortcode__web_info`,
  `xig_polaris_media`, `shortcode_media`, `carousel_media`, `image_versions2`, `video_versions`, plus the `<img>` (src, srcset,
  alt) and `<video>` of the post's `<article>` (else `<main>`).
- `Instagram.checkPage` (JVM-tested, `InstagramWebPageTest`): path `/accounts/login`, `/challenge`, `/accounts/suspended`,
  `/accounts/emailsignup` → **login wall** (`login_required`, the existing message). JSON (scripts first, then captured; `for (;;);`
  prefix and one-object-per-line answers handled) through `Instagram.find(json, shortcode)`: `xig_polaris_media.if_not_gated_logged_out`,
  `xdt_api__v1__media__shortcode__web_info.items[0]` (gallery-dl's shape), `xdt_shortcode_media`/`shortcode_media`, else any media
  object (`carousel_media`, `image_versions2`, `video_versions`, `edge_sidecar_to_children`, `display_resources`, `display_url`,
  `video_url`) whose `code`/`shortcode` is the post — objects of other posts (related posts on the page) are skipped. Parsed by
  `Instagram.parse` as before. "Page isn't available" → `unavailable`. **DOM fallback** only when no JSON showed up 5 s after the
  page finished: the largest `srcset` candidate of each picture ≥ 320 px wide on Instagram's CDN (avatars "… profile picture"
  skipped, the same picture once), `<video>` with an https CDN source (blob: skipped); no caption (title = shortcode), and
  carousel slides that are not in the DOM yet are missing.
- Timeout **20 s** → `login_required` ("showed no post data", or "only to logged-in users" when a login form / only the gated
  object was seen); page never loaded → IOException (`network`); main-frame error → `network`, HTTP 404/410 → `unavailable`,
  401/403/429 → `login_required`. Cancel stops the polling (download task's cancel flag).
- One page at a time (lock); the post cache is checked again inside it, so `getPostInfo` and the download that follows share one
  page load. Afterwards the WebView is destroyed and **the app's WebView cookies, web storage and cache are cleared** (Grabbit has
  no other WebView): nothing from Instagram stays on the phone and every grab looks like a first visit, like yt-dlp's cookie-less
  requests. Not measured whether keeping the cookies would help against Instagram's anonymous limit.
- Logcat tag `GrabbitInstagram` (no links, no titles): `webview: created (document-start hook on|off)`, `webview: loading the
  post page`, `webview: page finished (post|login|home|other)`, `webview: page failed to load (error N)`, `webview: page answered
  HTTP N`, `webview: poll N scripts= xhr= dom= loginHint=` (when the counts change), `webview: found the post via script|xhr|dom
  items= images=`, `webview: login page`, `webview: post not available`, `webview: timeout after N polls (…)`,
  `webview: destroyed, cookies/storage/cache cleared`, `post: webview gave up (<code>)`, `post: native requests`,
  `post: native requests gave up (<code>)`; timing lines `instagram-webview`, `instagram-post via=webview|native items= images=`.
- No WebView (`InstagramWebView.Unavailable`), timeout or nothing found → the native requests below; the login page or
  `unavailable` from the WebView → reported at once (the native requests would see the same). Both failing → the WebView's
  reason. Then, as before, yt-dlp is tried for video-only posts.

### Native requests (fallback)
No stored cookies (the cookies Instagram sets are kept in memory for one extraction). The request shape is yt-dlp's (`yt_dlp/extractor/instagram.py`, InstagramIE, logged-out
path, 2026.12.12; Unlicense, credited in the code), with a desktop Chrome User-Agent:
1. `GET https://www.instagram.com/` → LSD token (`<script id="__eqmc">` JSON key `l`, else `["LSD",[],{"token":"…"}`).
2. `GET /api/v1/web/get_ruling_for_content/?content_type=MEDIA&target_id=<media id>` with `X-IG-App-ID: 936619743392459`,
   `X-ASBD-ID: 359341`, `X-IG-WWW-Claim: 0`, `Origin`, `Accept: */*` → `csrftoken` cookie; a non-`ok` status carries a reason
   ("Restricted Video" → `login_required`, else the usual error words, default `unavailable`). Media id = the shortcode as base 64
   (`A–Z a–z 0–9 - _`); shortcodes longer than 28 characters (private posts) lose their last 28.
3. `POST https://www.instagram.com/api/graphql`, form `lsd`, `fb_api_caller_class=RelayModern`,
   `fb_api_req_friendly_name=PolarisLoggedOutDesktopWWWPostRootContentQuery`, `server_timestamps=true`,
   `variables={"media_id":"<id>"}`, `doc_id=27130156389949648`; headers as in 2 plus `X-FB-Friendly-Name`, `X-CSRFToken`
   (only when step 2 said ok), `X-FB-LSD`, `X-Requested-With: XMLHttpRequest`, `Referer: <post URL>` →
   `data.xig_polaris_media.if_not_gated_logged_out` (Instagram's v1 media shape). An HTML answer counts as empty.
4. Empty: a stated reason from step 2 is reported; a long (private) shortcode → `private`; else `GET /p/<shortcode>/` and the same
   object in its `<script data-sjs>` JSON. A redirect to `/accounts/login` (Instagram's anonymous rate limit) → `login_required`.
   Nothing found (or only the gated object) → `login_required`. HTTP 401/403/429 → `login_required`, 404/410 → `unavailable`.
- Parsing (`Instagram.parse`): `carousel_media` items, or the post itself; also the older GraphQL shape
  (`edge_sidecar_to_children`, `display_resources`, `video_url`). Video item = `video_versions` (the most pixels, first of
  equals); picture item = `image_versions2.candidates` / `display_resources` (the most pixels). Title = first caption line
  (≤ 100 chars), else "Post by @user", else the shortcode.
- A post read once is kept **in memory for 30 min** (`TimedCache`, 16 posts), so `getPostInfo` and the download that follows
  ask Instagram once.
- Download (`DownloadService.downloadInstagramPost`, only without a section): a post **with pictures** → every item, in order,
  straight from Instagram's CDN (https, `*.cdninstagram.com` / `*.fbcdn.net` only, `Referer: https://www.instagram.com/`);
  pictures in `imageFormat`, videos as the MP4 Instagram serves (no other option). Files in the task folder named
  `<caption-or-shortcode>_<n>.<ext>` (ASCII, caption ≤ 60 bytes, used when ≥ 3 characters survive, else the shortcode; `n` from
  1, zero-padded to the item count's width). Progress `running` = items done + the current item's bytes; no ETA.
  - JPG: the original file byte for byte (a non-JPEG picture is re-encoded at quality 95). PNG: lossless from the decoded picture.
    WebP: **lossy, quality 90** (`WEBP_LOSSY` on Android 11+, `WEBP` below; lossless WebP of a JPEG would be several times its
    size); a picture that already is WebP is kept. Converted pictures are turned upright by their EXIF orientation (Bitmap +
    `android.media.ExifInterface`; `ImageFiles.orientation`) and carry no EXIF; a kept JPEG keeps its EXIF.
  - A post with **videos only** → yt-dlp as before (all formats, qualities and sections).
  - The extractor failing (any reason) → yt-dlp is tried; if yt-dlp then fails with `unsupported`, `unknown` or
    `login_required` (e.g. "There is no video in this post"), the extractor's error is reported instead (`login_required`,
    `private`, `unavailable`, `network`). A failure while downloading the items of a picture post is reported directly.
- Result: `done` with `filePaths`/`mimeTypes` (all items); "keep a copy": pictures into `Pictures/Grabbit` (MediaStore Images;
  Android 7–9: file copy, never overwriting), videos into `Movies/Grabbit`; one history entry with `files` and `thumbnail`; the
  pop-up and the Grab page's Share use `shareFiles`; the "Download finished · N items" notification shares all items on tap and
  on Share (`ACTION_SEND_MULTIPLE`). The Grab page: once `getPostInfo` says the post has pictures, the format choice becomes
  JPG / PNG / WebP (per-grab, default from Settings), no quality chips, no section ("Posts with pictures are saved whole.").
- Not verified live from the homelab (2026-12-13): Instagram answered the GraphQL query and the post page with its logged-out
  HTML shell, no post data (datacenter IP; curl's TLS). The WebView path can't run here either (no device); its parsing is tested
  against made-up fixtures shaped like the page data yt-dlp and gallery-dl read.

## TikTok photo slideshows
- The app asks the Worker with `images=1` (`WorkerClient.resolve`); then a photo post answers `kind: "images"` with
  `images` (pictures in order, `url` + `fallbackUrls` mirrors, `headers`, `width`/`height`) and `music` (the background
  sound, MP3 or M4A, not used by the app yet), and empty `formats`/`videoOnly`/`audio` (server/README.md). Apps before
  2.0.0-alpha.7 don't send `images=1` and keep getting `unsupported` (→ yt-dlp, as before). Videos carry `kind: "video"`.
- Download (`DownloadService.downloadViaWorker` → `downloadTikTokPictures`): every full TikTok grab (any format) asks the
  Worker first, so a photo post is found whatever the TikTok video default is; mp4/m4a then continue on the Worker video
  path, webm/mp3 videos go to yt-dlp. A photo post → each picture from TikTok's CDN (`TikTok.isMediaHost`, the Worker's
  headers, mirrors as fallbacks), saved in `imageFormat` exactly like Instagram pictures (`ImageConverter`; TikTok serves
  JPEG), names `<title>_<id>_<n>.<ext>` (`TikTok.pictureFileName`). Progress, result (`filePaths`, one history entry with
  `files`/`thumbnail` and `format` = the image format), Pictures/Grabbit copies, `shareFiles` and the "N items"
  notification are the Instagram post pipeline (`downloadPostItems`). A section is ignored for photo posts (the Grab page
  offers none). The Worker failing → yt-dlp as before; a picture download failing → reported (yt-dlp can't save pictures).
- Timing line `tiktok-pictures items= format=`, task path `worker-pictures`.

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
- **Any** failure on this path (Worker error or non-2xx, network, parse, unsupported post,
  download, mux or audio extraction error) is silent (photo slideshows: see "TikTok photo slideshows"): partial files are deleted, the task goes back to `fetching` and the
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
  yt-dlp's `getInfo` without UI changes. The app uses `PreferWorkerInfoSource`: `getWorkerInfo` for TikTok links, `getPostInfo` for Instagram
  post links (kept only for posts with pictures), `getInfo` otherwise and whenever those fail. The preview is a paused `video_player` (ExoPlayer) on `previewUrl`, seeked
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

## Smaller copies ("Share a smaller copy")
- Offered for single videos: History (⋮ → "Share a smaller copy"), the Grab page's result card ("Share smaller") and the
  "Download finished" notification (action "Share smaller": opens MainActivity with action
  `io.github.brandart1.grabbit.SMALL_COPY` + `path`/`title`; Dart takes it with `takeSmallCopyRequest` at start and on
  `smallCopyRequested`). Dart's dialog (`lib/small_copy.dart`) starts `startSmallCopy`, shows progress with Cancel, and on
  `done` (not `notified`) opens the share sheet (`shareFile`, `video/mp4`) and closes. The share pop-up does not offer it.
- Native (`DownloadService.runSmallCopy`, `SmallCopy.kt`): output `<name>_small.mp4` **next to the original** (the original is
  never changed); a copy newer than the original is reused at once. A source that is already H.264 MP4 with AAC (or no)
  sound, ≤ 1080 short side and ≤ the target is shared as is (`done` with the original's path).
- **Fetched again** (since 2.0.0-alpha.8; re-encoding a 1 h 4K VP9 video took far too long on the phone): when the History
  entry of the original (looked up by path, `HistoryStore.find`) has a YouTube, TikTok or Instagram link
  (`SmallCopy.canRedownload`), the copy is downloaded again in a version that fits, into a temporary folder, then moved to
  `<name>_small.part.mp4` → `<name>_small.mp4`:
  - yt-dlp sites: the info JSON (cached `getInfo`, else `yt-dlp -J`); `SmallCopy.pickFormats` (JVM-tested): H.264 video (≤ 1080
    short side) with AAC sound (one format or video + audio), size = `filesize`/`filesize_approx` (scaled to a section) else
    `tbr` × seconds; the highest resolution whose estimate is ≤ 95 % of the target (bigger estimate at equal resolution);
    never above the original's short side (but at least 360p) and never below 360p while 360p or more exists; nothing fits → the smallest 360p (or the lowest available ≥ 360p) with
    `overTarget`. Full video: yt-dlp `-f <ids> --merge-output-format mp4 --remux-video mp4 --load-info-json` (retried once without
    the cached info). **Section** (History `clipStartMs`/`clipEndMs`): HLS formats only when the info has HLS (YouTube) → the own
    HLS section path (`HlsSection`, parallel segments, cut while assembling at the same range); else yt-dlp `--download-sections`
    with the chosen ids + the copy cut (`cutSection`) at the same range.
  - TikTok: the Worker's MP4s with sound (`SmallCopy.pickTikTok`: H.264 first, ≤ 1080 and ≤ the original, size scaled to a section, highest that
    fits, else the smallest with `overTarget`), downloaded from TikTok's CDN, a section copy-cut afterwards.
  - Events: `fetching` → `running` (progress/ETA) → `clipping` (sections); `overTarget`/`expectedBytes` set as soon as the choice
    is made. Dart's dialog shows "Finding a smaller version… / Downloading a smaller version… N % / Cutting the section…" and,
    with `overTarget`, "This video is too long for 100 MB: the copy will be about N MB (360p)." (also as a SnackBar after the share).
  - Any failure (no link, unsupported site, no H.264/AAC, network, yt-dlp, cut) → cleaned up, `overTarget` reset, and the
    Transformer re-encode below runs (state `converting`). Cancel works in every step. Timing lines `small-copy-redownload
    formats= short= full|hls|ytdlp-section|tiktok fits= bytes=` / `small-copy-redownload-failed reason=`, `small-copy how=redownload …`.
- Re-encode (no link, other sites, or the re-download failed): media3 Transformer:
  H.264 + AAC in MP4, `Presentation.createForShortSide`, encoder bitrates from `SmallCopy.plan`, HDR tone-mapped to SDR,
  encoder fallback on. Partial output `<name>_small.part.mp4`, deleted on cancel/failure. Timing line `small-copy`.
- `SmallCopy.plan` (JVM-tested, `SmallCopyTest`): budget = target × 8 × 0.95 / duration − audio (AAC 128 kbps, 96 kbps when
  the whole copy gets < 1 Mbps). Resolution by budget, after Android's guidance for shared video
  (developer.android.com/media/optimize/sharing: ≥ 5 Mbps 1080p, 1.5–5 Mbps 720p, below SD): ≥ 5 Mbps → 1080p (cap 8 Mbps),
  ≥ 1.5 Mbps → 720p (cap 5 Mbps; Android recommends 4–5 Mbps at 720p for sharing), ≥ 0.7 Mbps → 480p (cap 2.5 Mbps), else
  360p (cap 1.2 Mbps, floor 250 kbps: a very long video then exceeds the target). Never above the source's short side
  (even pixels) or its video bitrate. Unknown length → 720p at 4 Mbps. With 100 MB: up to ~2 min 1080p, ~8 min 720p,
  ~18 min 480p, longer 360p.
- Why ~100 MB: WhatsApp sends a video message at most as 720p ("HD", since 2023; "SD" = 480p) and re-encodes what it gets,
  so more than ~1080p/8 Mbps only costs upload time; a 1 h 4K original took ~15 min to upload (alpha.6 test) while WhatsApp
  compressed it to ~180 MB anyway. Files sent as a document are kept as is (up to 2 GB), so the original stays the choice
  for that. Not measured: whether WhatsApp skips its own re-encode for our copies.
- Result: `done` with `filePath`/`filePaths` = the copy, `mimeType` `video/mp4`; not presentable → notification "Smaller copy
  ready" (Share, tap opens). Errors: `export_failed` (Transformer failed, e.g. no encoder), `file_missing`; not presentable →
  "Couldn't make a smaller copy" notification.

## Share flow (native start)
1. `ShareActivity.onCreate` (before the Flutter engine exists) and `onNewIntent`: take `EXTRA_TEXT`, extract the URL natively,
   read the default settings and call the service. The pop-up activity is the task's owner.
2. Settings storage: Dart saves them with `shared_preferences` (`lib/store.dart`); native reads the same storage read-only
   (`FlutterPrefs.settings(context, url)` in `Prefs.kt`): the defaults of the link's kind, see "Defaults per kind".
   Unknown or missing values fall back to mp4 / best / jpg / false on both sides; audio formats use quality `best`.
3. Dart `shareMain` listens to the EventChannel, calls `getShareTask` and follows that task (progress, Cancel via `cancelDownload`).
   No URL → the Dart "couldn't find a link" message. Retry after an error → Dart `startDownload` (the pop-up then presents the new task).
4. A second share while the pop-up is open: native starts the new download, the pop-up presents the new task and Dart gets `shareChanged`.
   The earlier download keeps running; its result goes to History and a notification.

## Queue
- At most **2** downloads run at the same time (`DownloadQueue.MAX_PARALLEL`; Dart's `maxParallelDownloads` for the text): the
  service's fixed worker pool of that size takes tasks in the order they were started (FIFO), smaller copies included. Why 2:
  a yt-dlp run is a Python process plus ffmpeg and HLS sections already fetch 6 segments at once, so more would mostly make
  each download slower and the phone hotter, while 2 still lets a short video shared after a long one start right away.
  Every task is in state `queued` from `startDownload` / the share until a slot takes it (`waiting: true` when it is behind
  2 earlier tasks). Cancel of a queued task ends it right away (`cancelled`); the pool then skips it.
- Grab page: Grab stays enabled while a grab runs; the new grab is the one the page shows, the others are listed under the
  status card ("Also in progress", from `AppState.activeDownloads`: every `job: download` event of an unfinished task, the
  shown one left out) with title (or host), status, progress and a Cancel button (`cancelDownload`). The list includes
  downloads from the share pop-up and restored ones (a new EventChannel listener gets every unfinished task replayed).
- Share pop-up: a `waiting` download shows "Waiting for other downloads to finish…", a note that it can be closed, and
  **Close** (`finish`; the download goes on, its result goes to History and a notification) next to Cancel. A second share
  while the pop-up is open is queued like any other (`shareChanged` as before).
- Foreground notification: one task → its title, status, progress, Cancel. Several → title "2 downloading, 3 waiting"
  (`DownloadQueue.summary`), text and progress of the first working task, one line per task (Inbox style, 6 at most), and
  **Cancel all**.
- Persistence: the waiting and running downloads (not smaller copies) are written in order to SharedPreferences file `grabbit`,
  key `queue` (`QueueStore`, JSON of `{id, url, format, quality, keepCopy, imageFormat, clipStartMs?, clipEndMs?}`, synchronous
  commit) whenever one is added or ends. If the process is killed, the next activity start (MainActivity or the share
  pop-up, before its own share; once per process: `DownloadService.restorePersisted`) queues them again with the same ids, in
  order, from the start (their partial task folders are deleted). The service stays `START_NOT_STICKY`: Android 12+ may not
  let a restarted service go back to the foreground from the background, so nothing resumes without the app being opened.
  Restored tasks have no owner: their results go to History and a notification.

## Who presents the result
The service owns the result of every download:
- On success it writes the History entry itself (before the `done` event). Dart never writes history.
- Each task has an owner: the activity that started it (`ShareActivity` for shared links, otherwise the activity whose Dart called `startDownload`).
  When the task ends, the owner "can present" if it is started (between `onStart` and `onStop`), not finishing, and still showing that task
  (for the pop-up: no newer share took it over; for MainActivity: it is the newest download, or the newest smaller copy, started
  there — an earlier grab still queued or running when the next Grab starts is presented by a notification).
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
  `task state= path= format= quality=`, `instagram-post via= items= images=`, `instagram-webview`, `small-copy how=`,
  `small-copy-redownload …`, `instagram-download items= images= format=`, `ytdlp-init` when yt-dlp/ffmpeg had to be unpacked first, `ytdlp-update-wait` when a
  yt-dlp run waited for a yt-dlp update) with durations in ms. Never links, titles or file names.
- Extra PlatformException codes: `bad_args`, `file_missing`, `no_app`, `native_error`, `busy`.
- keepCopy on Android 7–9 asks for WRITE_EXTERNAL_STORAGE. If denied, or if the copy fails, `done` arrives with `savedUri: null`
  and `copyError` set (not an error).
- JVM unit tests for `DownloadQueue` (persistence JSON, notification summary), `SmallCopy` (plan, cache, `pickFormats`,
  `pickTikTok`, `canRedownload`), `MediaFacts` (codec names, kbps), `InstagramWebPageTest` (`checkPage`, srcset, user agent),
  `LinkKind` + `DownloadSettings.forKind`, `Instagram` (made-up fixtures in `src/test/resources/instagram/`)
  + `ImageFiles` + `TimedCache`, `Formats`, `Errors`, `Urls`, `HistoryJson`, `UpdateClock`, `ClipRange`, `Clips`, `InfoJson`, `Mp3Cutter`, `TikTok`,
  `Hls`/`TsDemuxer`/`Adts`/`HlsTiming`/`HlsAssembler`/`HlsSection.plan`, `VideoTrim`/`AudioTrim`/`CopyCutter`/`Mp4Durations`/
  `Vp9Config`/`OpusConfig` (small ffmpeg-made TS/ADTS/MP4/WebM fixtures, results read back with media3's Mp4Extractor; `src/test/java/android/...` holds JVM stand-ins for TextUtils/Pair/SparseArray), `EtaEstimator`,
  `EtaSmoother`, `SizeEstimate`, `YtdlpProgress` (replays yt-dlp progress recorded on the homelab, `src/test/resources/progress/`),
  `SizeEstimates` (formats of real `-J` output, `src/test/resources/info/`), `InfoCache`: `cd android && ./gradlew :app:testDebugUnitTest`. Manual checks against real segments
  or YouTube: `HlsSampleTest`, `HlsSectionTest.liveDownload`, `CopyCutTest.manualCut`/`manualProbe` (environment variables
  in their docs; skipped otherwise).
- Worker tests: `cd server && node --test`.
