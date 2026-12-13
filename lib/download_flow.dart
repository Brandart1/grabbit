import 'dart:async';

import 'package:flutter/foundation.dart';

import 'clip.dart';
import 'downloader.dart';
import 'models.dart';

enum FlowPhase { idle, running, done, error, cancelled }

/// Shows one download and exposes its state. Used by the share dialog and the
/// inline "paste a link" screen so both behave identically.
///
/// The native service owns the result (it writes the history entry and posts a
/// notification when no UI can present it), so this only reports.
class DownloadFlow extends ChangeNotifier {
  DownloadFlow(this.downloader);

  final Downloader downloader;

  FlowPhase phase = FlowPhase.idle;
  DownloadState? state;
  double progress = -1;
  int etaSeconds = -1;
  String? title;
  String? errorCode;
  String? errorMessage;
  HistoryEntry? result;
  String? url;

  /// "Keep a copy" was on, but the copy could not be saved.
  bool copyFailed = false;

  /// The native side already put the result in a notification (this UI was not
  /// on screen when the download ended), so don't open the share sheet.
  bool notified = false;

  String? _taskId;
  bool _cancelRequested = false;
  StreamSubscription<DownloadEvent>? _sub;
  final List<DownloadEvent> _early = [];
  Completer<HistoryEntry?>? _done;
  String _format = '';
  String _imageFormat = ImageFormat.jpg.wire;
  ClipRange? _clip;

  bool get isRunning => phase == FlowPhase.running;

  /// The download shown, once the native side named it.
  String? get taskId => _taskId;

  /// The native side said this download waits for a free slot (see "Queue" in the contract).
  bool get isQueued => isRunning && _taskId != null && _queuedSeen;
  bool _queuedSeen = false;

  /// Shows "Starting…" and collects events until [start] or [attach] names the
  /// task. Call it before asking the native side which task to attach to, so
  /// no event is missed in between.
  void prepare([String? url]) {
    // Whoever waited for the previous task gets "no result".
    _finish(null);
    this.url = url;
    phase = FlowPhase.running;
    state = DownloadState.queued;
    progress = -1;
    etaSeconds = -1;
    title = null;
    errorCode = null;
    errorMessage = null;
    result = null;
    copyFailed = false;
    notified = false;
    _taskId = null;
    _cancelRequested = false;
    _queuedSeen = false;
    _early.clear();
    _done = Completer<HistoryEntry?>();
    _sub ??= downloader.events.listen(_onEvent);
    notifyListeners();
  }

  /// Not awaited: the download works without notifications and must not wait
  /// for the permission prompt (or a denial).
  void _askForNotifications() => unawaited(downloader
      .requestNotificationPermission()
      .then<void>((_) {}, onError: (Object _) {}));

  /// Starts the download; completes when it ends. Returns the history entry on
  /// success, null otherwise (check [phase]). [clip]: keep only that section.
  Future<HistoryEntry?> start(String url, AppSettings settings, {ClipRange? clip}) async {
    prepare(url);
    _format = clip != null && settings.format == VideoFormat.webm
        ? VideoFormat.mp4.wire // sections are written as MP4
        : settings.wireFormat;
    _imageFormat = settings.imageFormat.wire;
    _clip = clip;
    final done = _done!;
    try {
      _askForNotifications();
      final id = await downloader.startDownload(
        url: url,
        format: settings.wireFormat,
        quality: settings.wireQuality,
        keepCopy: settings.keepCopy,
        clip: clip,
        imageFormat: settings.imageFormat.wire,
      );
      // Unless a newer prepare() took the flow over meanwhile.
      if (_done == done) {
        _taskId = id;
        if (_cancelRequested) {
          await downloader.cancelDownload(id);
        }
        _replayEarly();
      }
    } catch (e) {
      if (_done == done) _fail('unknown', e.toString());
    }
    return done.future;
  }

  /// Follows a download the native side already started (a shared link).
  /// [last] is its newest event at the time the native side was asked.
  /// Call [prepare] first.
  Future<HistoryEntry?> attach({
    required String taskId,
    required String url,
    DownloadEvent? last,
  }) async {
    if (!isRunning || _taskId != null) prepare(url);
    this.url = url;
    _format = '';
    _imageFormat = '';
    _clip = null;
    final done = _done!;
    _taskId = taskId;
    _askForNotifications();
    if (_cancelRequested) {
      try {
        await downloader.cancelDownload(taskId);
      } catch (_) {}
    }
    // Events collected so far are not newer than [last].
    _replayEarly();
    if (last != null && last.taskId == taskId) _onEvent(last);
    return done.future;
  }

  void _replayEarly() {
    final early = List.of(_early);
    _early.clear();
    for (final e in early) {
      _onEvent(e);
    }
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
    _queuedSeen = e.state == DownloadState.queued && e.waiting;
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
        final paths = e.filePaths;
        final mimes = e.mimeTypes;
        final files = paths != null && paths.length > 1
            ? [
                for (var i = 0; i < paths.length; i++)
                  HistoryFile(paths[i], mimes != null && i < mimes.length ? mimes[i] : 'application/octet-stream'),
              ]
            : null;
        final pictures = (mimes ?? [e.mimeType ?? '']).any((m) => m.startsWith('image/'));
        result = HistoryEntry(
          title: title ?? hostOf(url ?? ''),
          url: url ?? '',
          path: path,
          mimeType: e.mimeType ?? 'video/mp4',
          // A post's pictures: the image format (unknown for a pop-up that only attached).
          format: pictures ? _imageFormat : _format,
          date: DateTime.now(),
          clip: _clip,
          files: files,
        );
        copyFailed = e.copyError != null;
        notified = e.notified;
        phase = FlowPhase.done;
        _finish(result);
      case DownloadState.error:
        notified = e.notified;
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
    if (isQueued) return 'Waiting for other downloads to finish…';
    switch (state) {
      case DownloadState.fetching:
        return 'Getting video info…';
      case DownloadState.processing:
        return 'Processing…';
      case DownloadState.clipping:
        return progress > 0 ? 'Cutting… ${progress.round()}%' : 'Cutting…';
      case DownloadState.done:
        return 'Done';
      case DownloadState.running:
        // A section: only that part is downloaded (natively, when possible).
        final what = _clip != null ? 'Downloading section' : 'Downloading';
        if (progress < 0) return '$what…';
        final pct = progress.round();
        if (etaSeconds >= 0) return '$what $pct% · ~${_eta(etaSeconds)} left';
        return '$what $pct%';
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

/// Status line of a download in the queue list (from its newest event).
String queueStatusText(DownloadEvent e) {
  final pct = e.progress >= 0 ? ' ${e.progress.round()}%' : '…';
  return switch (e.state) {
    DownloadState.queued => e.waiting ? 'Waiting' : 'Starting…',
    DownloadState.fetching => 'Getting video info…',
    DownloadState.processing => 'Processing…',
    DownloadState.clipping => 'Cutting$pct',
    DownloadState.converting => 'Making a smaller copy$pct',
    _ => 'Downloading$pct',
  };
}

String _eta(int s) => s < 60 ? '$s s' : '${s ~/ 60} min ${s % 60} s';
