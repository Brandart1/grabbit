import 'dart:async';

import 'package:flutter/foundation.dart';

import 'downloader.dart';
import 'models.dart';
import 'store.dart';

enum FlowPhase { idle, running, done, error, cancelled }

/// Runs one download and exposes its state. Used by the share dialog and the
/// inline "paste a link" screen so both behave identically.
class DownloadFlow extends ChangeNotifier {
  DownloadFlow(this.downloader, this.store);

  final Downloader downloader;
  final Store store;

  FlowPhase phase = FlowPhase.idle;
  DownloadState? state;
  double progress = -1;
  int etaSeconds = -1;
  String? title;
  String? errorCode;
  String? errorMessage;
  HistoryEntry? result;
  String? url;

  String? _taskId;
  bool _cancelRequested = false;
  StreamSubscription<DownloadEvent>? _sub;
  final List<DownloadEvent> _early = [];
  Completer<HistoryEntry?>? _done;
  AppSettings _settings = const AppSettings();

  bool get isRunning => phase == FlowPhase.running;

  /// Starts the download; completes when it ends. Returns the history entry on
  /// success, null otherwise (check [phase]).
  Future<HistoryEntry?> start(String url, AppSettings settings) async {
    this.url = url;
    _settings = settings;
    phase = FlowPhase.running;
    state = DownloadState.queued;
    progress = -1;
    etaSeconds = -1;
    title = null;
    errorCode = null;
    errorMessage = null;
    result = null;
    _taskId = null;
    _cancelRequested = false;
    _early.clear();
    _done = Completer<HistoryEntry?>();
    notifyListeners();

    unawaited(_sub?.cancel());
    _sub = downloader.events.listen(_onEvent);

    try {
      // Don't wait for the permission prompt (or a denial): the download
      // works without notifications and should start right away.
      unawaited(downloader
          .requestNotificationPermission()
          .then<void>((_) {}, onError: (Object _) {}));
      final id = await downloader.startDownload(
        url: url,
        format: settings.wireFormat,
        quality: settings.wireQuality,
        keepCopy: settings.keepCopy,
      );
      _taskId = id;
      if (_cancelRequested) {
        await downloader.cancelDownload(id);
      }
      for (final e in List.of(_early)) {
        _onEvent(e);
      }
      _early.clear();
    } catch (e) {
      _fail('unknown', e.toString());
    }
    return _done!.future;
  }

  Future<void> cancel() async {
    if (!isRunning) return;
    _cancelRequested = true;
    final id = _taskId;
    if (id != null) {
      try {
        await downloader.cancelDownload(id);
      } catch (_) {}
    }
  }

  void _onEvent(DownloadEvent e) {
    if (phase != FlowPhase.running) return;
    if (_taskId == null) {
      _early.add(e);
      return;
    }
    if (e.taskId != _taskId) return;
    state = e.state;
    if (e.progress >= 0 || e.state == DownloadState.queued) progress = e.progress;
    etaSeconds = e.etaSeconds;
    if (e.title != null) title = e.title;
    switch (e.state) {
      case DownloadState.done:
        final path = e.filePath;
        if (path == null) {
          _fail('unknown', 'The download finished but no file was reported.');
          return;
        }
        result = HistoryEntry(
          title: title ?? hostOf(url ?? ''),
          url: url ?? '',
          path: path,
          mimeType: e.mimeType ?? 'video/mp4',
          format: _settings.wireFormat,
          date: DateTime.now(),
        );
        phase = FlowPhase.done;
        store.addHistory(result!);
        _finish(result);
      case DownloadState.error:
        _fail(e.errorCode, e.errorMessage);
      case DownloadState.cancelled:
        phase = FlowPhase.cancelled;
        _finish(null);
      default:
        break;
    }
    notifyListeners();
  }

  void _fail(String? code, String? message) {
    if (code == 'cancelled') {
      phase = FlowPhase.cancelled;
    } else {
      phase = FlowPhase.error;
      errorCode = code;
      errorMessage = message;
    }
    _finish(null);
    notifyListeners();
  }

  void _finish(HistoryEntry? r) {
    final c = _done;
    if (c != null && !c.isCompleted) c.complete(r);
  }

  /// Human status line for the progress UI.
  String get statusText {
    switch (state) {
      case DownloadState.fetching:
        return 'Getting video info…';
      case DownloadState.processing:
        return 'Processing…';
      case DownloadState.done:
        return 'Done';
      case DownloadState.running:
        if (progress < 0) return 'Downloading…';
        final pct = progress.round();
        if (etaSeconds >= 0) return 'Downloading $pct% · ~${_eta(etaSeconds)} left';
        return 'Downloading $pct%';
      default:
        return 'Starting…';
    }
  }

  @override
  void dispose() {
    _sub?.cancel();
    super.dispose();
  }
}

String _eta(int s) => s < 60 ? '$s s' : '${s ~/ 60} min ${s % 60} s';
