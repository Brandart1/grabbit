import 'package:shared_preferences/shared_preferences.dart';

import 'models.dart';

/// Settings + history persistence (shared_preferences).
class Store {
  Store(this._prefs);
  final SharedPreferences _prefs;

  static Future<Store> open() async => Store(await SharedPreferences.getInstance());

  static const _kFormat = 'format';
  static const _kQuality = 'quality';
  static const _kKeep = 'keepCopy';
  static const _kHistory = 'history';
  static const _kLastUpdate = 'lastYtDlpUpdate';

  Future<void> reload() => _prefs.reload();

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

  List<HistoryEntry> loadHistory() => HistoryEntry.decodeList(_prefs.getString(_kHistory));

  Future<void> saveHistory(List<HistoryEntry> h) =>
      _prefs.setString(_kHistory, HistoryEntry.encodeList(h));

  /// Adds [e] at the top, de-duplicating by path and capping at [maxHistory].
  Future<List<HistoryEntry>> addHistory(HistoryEntry e) async {
    await _prefs.reload(); // the share dialog and main app run in separate engines
    final list = [e, ...loadHistory().where((x) => x.path != e.path)];
    final capped = list.take(maxHistory).toList();
    await saveHistory(capped);
    return capped;
  }

  Future<List<HistoryEntry>> removeHistory(HistoryEntry e) async {
    final list = loadHistory()
        .where((x) => !(x.path == e.path && x.date == e.date))
        .toList();
    await saveHistory(list);
    return list;
  }

  bool get ytDlpUpdateDue {
    final ms = _prefs.getInt(_kLastUpdate);
    if (ms == null) return true;
    return DateTime.now().difference(DateTime.fromMillisecondsSinceEpoch(ms)) >
        const Duration(hours: 24);
  }

  Future<void> markYtDlpUpdated() =>
      _prefs.setInt(_kLastUpdate, DateTime.now().millisecondsSinceEpoch);
}
