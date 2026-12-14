import 'dart:async';

import 'package:flutter/foundation.dart';

import 'clipboard_offer.dart';
import 'downloader.dart';
import 'frame_preview.dart';
import 'models.dart';
import 'store.dart';
import 'video_info.dart';

/// Settings + history shared by the full-app screens.
class AppState extends ChangeNotifier {
  AppState(
    this.downloader,
    this.store, {
    VideoInfoSource? info,
    FramePreviewFactory? previews,
    ClipboardReader? clipboard,
  })  : info = info ?? const PreferWorkerInfoSource(),
        clipboard = clipboard ?? const SystemClipboardReader(),
        previews = previews ?? VideoPlayerFramePreview.new,
        settings = store.loadSettings() {
    reloadHistory();
    // Any finished download (from here or from the share pop-up) is in the
    // history by the time its "done" event arrives.
    _sub = downloader.events.listen((e) {
      if (e.state == DownloadState.done) reloadHistory();
      _track(e);
    }, onError: (Object _) {});
  }

  final Downloader downloader;
  final Store store;

  /// Title/duration/preview of a link before grabbing it (Grab page only).
  final VideoInfoSource info;
  final FramePreviewFactory previews;

  /// For offering a copied link on the Grab page.
  final ClipboardReader clipboard;
  AppSettings settings;
  List<HistoryEntry> history = const [];
  StreamSubscription<DownloadEvent>? _sub;

  /// Downloads that are waiting or running (the queue), oldest first, with their
  /// newest event. A new listener gets every unfinished task replayed by the native
  /// side, so this is complete from the start (also for the share pop-up's downloads).
  final Map<String, DownloadEvent> _active = {};
  List<DownloadEvent> get activeDownloads => List.unmodifiable(_active.values);

  void _track(DownloadEvent e) {
    final known = _active.containsKey(e.taskId);
    if (e.isFinished) {
      if (_active.remove(e.taskId) != null) notifyListeners();
      return;
    }
    final old = _active[e.taskId];
    // Keep the title once known (events before it have none).
    _active[e.taskId] = e.title == null && old?.title != null
        ? DownloadEvent(
            taskId: e.taskId, state: e.state, progress: e.progress, etaSeconds: e.etaSeconds,
            title: old!.title, url: e.url ?? old.url, waiting: e.waiting)
        : e;
    // Progress ticks are frequent; rebuild on state changes and progress alike, but only
    // when something visible changed.
    if (!known || old?.state != e.state || old?.progress.round() != e.progress.round() || old?.title != e.title) {
      notifyListeners();
    }
  }

  @override
  void dispose() {
    _sub?.cancel();
    super.dispose();
  }

  Future<void> updateSettings(AppSettings s) async {
    settings = s;
    notifyListeners();
    await store.saveSettings(s);
  }

  /// Re-reads the history, which the native side owns and writes.
  Future<void> reloadHistory() async {
    try {
      history = HistoryEntry.decodeList(await downloader.getHistory());
      notifyListeners();
    } catch (_) {
      // Keep what we have.
    }
  }

  Future<void> remove(HistoryEntry e) async {
    // Right away, so the dismissed row is gone before the next build.
    history = history.where((x) => x.path != e.path).toList();
    notifyListeners();
    try {
      history = HistoryEntry.decodeList(await downloader.removeHistory(e.path));
      notifyListeners();
    } catch (_) {}
  }

  /// Empties the history and deletes all downloaded files.
  Future<void> clearHistory() async {
    try {
      history = HistoryEntry.decodeList(await downloader.clearHistory());
      notifyListeners();
    } catch (_) {
      await reloadHistory();
    }
  }

  /// Silent yt-dlp update at most once per 24 h. The native side keeps the
  /// time (it also updates after downloads), so this never updates twice.
  Future<void> autoUpdateYtDlp() async {
    try {
      await downloader.autoUpdateYtDlp();
    } catch (_) {
      // Silent; will retry on a later start.
    }
  }

  Future<String> updateYtDlpNow() => downloader.updateYtDlp();
}
