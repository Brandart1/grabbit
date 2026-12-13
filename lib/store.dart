import 'package:shared_preferences/shared_preferences.dart';

import 'models.dart';

/// Settings persistence (shared_preferences).
///
/// The native side reads these keys directly (`FlutterPrefs` / `DownloadSettings.forKind`
/// in Prefs.kt) to start a shared link's download before Flutter is up, so don't
/// rename them or change their types without changing both sides. Dart is the only
/// writer. History and the yt-dlp update time live on the native side (see
/// docs/channel-contract.md).
///
/// Keys: `format.<kind>` / `quality.<kind>` per [VideoKind], `imageFormat`,
/// `keepCopy`, `clipboardCheck` (Dart only), `clipboardLastLink` (Dart only); `format` / `quality` are the single default of older versions, only
/// read (each kind without its own value starts with it).
class Store {
  Store(this._prefs);
  final SharedPreferences _prefs;

  static Future<Store> open() async => Store(await SharedPreferences.getInstance());

  static const _kFormat = 'format';
  static const _kQuality = 'quality';
  static const _kKeep = 'keepCopy';
  static const _kImageFormat = 'imageFormat';
  static const _kClipboardCheck = 'clipboardCheck';
  static const _kClipboardLast = 'clipboardLastLink';
  static String formatKey(VideoKind k) => 'format.${k.key}';
  static String qualityKey(VideoKind k) => 'quality.${k.key}';

  String? _string(String key) {
    final v = _prefs.get(key);
    return v is String ? v : null;
  }

  AppSettings loadSettings() {
    final legacy = KindDefault(VideoFormat.parse(_string(_kFormat)), Quality.parse(_string(_kQuality)));
    final kinds = <VideoKind, KindDefault>{};
    for (final k in VideoKind.values) {
      final f = _string(formatKey(k));
      final q = _string(qualityKey(k));
      if (f == null && q == null) continue;
      kinds[k] = KindDefault(
        f == null ? legacy.format : VideoFormat.parse(f),
        q == null ? legacy.quality : Quality.parse(q),
      );
    }
    final keep = _prefs.get(_kKeep);
    final clip = _prefs.get(_kClipboardCheck);
    return AppSettings(
      format: legacy.format,
      quality: legacy.quality,
      keepCopy: keep is bool ? keep : false,
      imageFormat: ImageFormat.parse(_string(_kImageFormat)),
      kinds: kinds,
      clipboardCheck: clip is bool ? clip : true,
    );
  }

  Future<void> saveSettings(AppSettings s) async {
    for (final k in VideoKind.values) {
      final d = s.defaultFor(k);
      await _prefs.setString(formatKey(k), d.format.wire);
      await _prefs.setString(qualityKey(k), d.quality.wire);
    }
    await _prefs.setString(_kImageFormat, s.imageFormat.wire);
    await _prefs.setBool(_kKeep, s.keepCopy);
    await _prefs.setBool(_kClipboardCheck, s.clipboardCheck);
  }

  /// The link last offered from the clipboard or grabbed, so it is offered only once
  /// (kept on the phone only, like the history).
  String? get lastClipboardLink => _string(_kClipboardLast);

  Future<void> setLastClipboardLink(String url) async {
    await _prefs.setString(_kClipboardLast, url);
  }
}
