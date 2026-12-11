import 'package:flutter/foundation.dart';

import 'downloader.dart';
import 'models.dart';
import 'store.dart';

/// Settings + history shared by the full-app screens.
class AppState extends ChangeNotifier {
  AppState(this.downloader, this.store)
      : settings = store.loadSettings(),
        history = store.loadHistory();

  final Downloader downloader;
  final Store store;
  AppSettings settings;
  List<HistoryEntry> history;

  Future<void> updateSettings(AppSettings s) async {
    settings = s;
    notifyListeners();
    await store.saveSettings(s);
  }

  /// Re-reads history (the flow writes to the store directly).
  Future<void> reloadHistory() async {
    await store.reload();
    history = store.loadHistory();
    notifyListeners();
  }

  Future<void> remove(HistoryEntry e) async {
    history = await store.removeHistory(e);
    notifyListeners();
  }

  /// Silent yt-dlp update at most once per 24 h.
  Future<void> autoUpdateYtDlp() async {
    if (!store.ytDlpUpdateDue) return;
    try {
      await downloader.updateYtDlp();
      await store.markYtDlpUpdated();
    } catch (_) {
      // Silent; will retry on a later start.
    }
  }

  Future<String> updateYtDlpNow() async {
    final r = await downloader.updateYtDlp();
    await store.markYtDlpUpdated();
    return r;
  }
}
