import 'package:shared_preferences/shared_preferences.dart';

import 'models.dart';

/// Settings persistence (shared_preferences).
///
/// The native side reads these three keys directly (`FlutterPrefs` in
/// Prefs.kt) to start a shared link's download before Flutter is up, so don't
/// rename them or change their types without changing both sides. History and
/// the yt-dlp update time live on the native side (see docs/channel-contract.md).
class Store {
  Store(this._prefs);
  final SharedPreferences _prefs;

  static Future<Store> open() async => Store(await SharedPreferences.getInstance());

  static const _kFormat = 'format';
  static const _kQuality = 'quality';
  static const _kKeep = 'keepCopy';

  AppSettings loadSettings() => AppSettings(
        format: VideoFormat.parse(_prefs.getString(_kFormat)),
        quality: Quality.parse(_prefs.getString(_kQuality)),
        keepCopy: _prefs.getBool(_kKeep) ?? false,
      );

  Future<void> saveSettings(AppSettings s) async {
    await _prefs.setString(_kFormat, s.format.wire);
    await _prefs.setString(_kQuality, s.quality.wire);
    await _prefs.setBool(_kKeep, s.keepCopy);
  }
}
