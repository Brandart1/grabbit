# Dart ⇄ Kotlin channel contract

Both sides must match this file. Change it together with the code.

## Entry points
- `MainActivity` (launcher) runs Dart `main()` — the full app: settings, paste-a-link, history.
- `ShareActivity` (share target for `ACTION_SEND` `text/plain`) is a `FlutterActivity` with a translucent theme
  (`BackgroundMode.transparent`) that runs Dart entrypoint **`shareMain`** (`@pragma('vm:entry-point') void shareMain()` in `lib/main.dart`).
  Dart draws a small centered dialog card over a dimmed background.

## MethodChannel `io.github.brandart1.grabbit/downloader`
| method | args | returns |
|---|---|---|
| `getSharedText` | – | `String?` the `EXTRA_TEXT` of the share intent (null when not a share launch) |
| `startDownload` | `{url: String, format: "mp4"\|"webm"\|"m4a"\|"mp3", quality: "best"\|"1080"\|"720"\|"smallest", keepCopy: bool}` | `String` taskId. Download runs in a foreground service. |
| `cancelDownload` | `{taskId: String}` | `null` |
| `shareFile` | `{path: String, mimeType: String}` | `null`; opens the system share sheet (FileProvider URI) |
| `openFile` | `{path: String, mimeType: String}` | `null`; `ACTION_VIEW` (used from history) |
| `fileExists` | `{path: String}` | `bool` |
| `updateYtDlp` | – | `String` `"updated"` \| `"up_to_date"`; throws `PlatformException(code: "update_failed")` |
| `getYtDlpVersion` | – | `String?` |
| `requestNotificationPermission` | – | `bool` granted (Android 13+; true below) |
| `getSupportedAbis` | – | `List<String>` `Build.SUPPORTED_ABIS`, most preferred first (e.g. `["arm64-v8a", "armeabi-v7a"]`); the in-app updater picks the release APK `grabbit-<tag>-<abi>.apk` for the first one that has an asset |
| `finish` | – | `null`; closes the calling activity (used by the share dialog) |

Extracting the URL from shared text is done in **Dart** (first `https?://` match).

## EventChannel `io.github.brandart1.grabbit/progress`
Broadcast stream of maps, one per state change / progress tick:
```
{
  taskId: String,
  state: "queued" | "fetching" | "running" | "processing" | "done" | "error" | "cancelled",
  progress: double,        // 0..100, -1 if unknown
  etaSeconds: int,         // -1 if unknown
  title: String?,          // video title once known
  filePath: String?,       // on done: absolute path in app storage (shareable via FileProvider)
  mimeType: String?,       // on done
  savedUri: String?,       // on done, if keepCopy: MediaStore uri of the gallery/Downloads copy
  errorCode: "private" | "unsupported" | "network" | "login_required" | "cancelled" | "unknown" | null,
  errorMessage: String?    // raw last line(s) from yt-dlp, for a "details" expander
}
```
"fetching" = yt-dlp is starting and extracting the video info (before the first `[download]` line).
"processing" = yt-dlp finished downloading, ffmpeg merging/converting.

## Formats
- mp4: prefer H.264/AAC in MP4 (plays everywhere, WhatsApp-friendly); merge to mp4.
- webm: best webm.
- m4a / mp3: audio only, extract audio (`-x --audio-format`).
- quality caps height (`best` = no cap, `smallest` = worst video that still has audio).

## Implementation notes (native, 2026-12-11)
- webm is real webm only where the site offers it (YouTube). Otherwise the file is the site's native container, so `mimeType` and the extension follow the actual file.
- Files are in `filesDir/downloads/<taskId>/…` with ASCII-only names and are deleted after 7 days.
- A new EventChannel listener gets the latest event of each unfinished task replayed.
- For video+audio downloads, `progress` runs 0→100 once per stream, then `processing`.
- Extra PlatformException codes: `bad_args`, `file_missing`, `no_app`, `native_error`.
- keepCopy on Android 7–9 asks for WRITE_EXTERNAL_STORAGE. If denied, or if the copy fails, `done` arrives with `savedUri: null` (not an error).
- If no Flutter UI is listening when a download ends, a notification is posted.
