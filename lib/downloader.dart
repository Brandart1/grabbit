import 'dart:async';

import 'package:flutter/services.dart';

import 'clip.dart';

/// Download lifecycle states, as sent by the native side.
enum DownloadState {
  queued,
  fetching,
  running,
  processing,

  /// Cutting the chosen section out of the downloaded file (progress 0..100).
  clipping,

  /// Making a smaller copy of a finished video (progress 0..100).
  converting,
  done,
  error,
  cancelled;

  static DownloadState parse(String? s) => DownloadState.values.firstWhere(
        (e) => e.name == s,
        orElse: () => DownloadState.running,
      );
}

/// One progress event (see docs/channel-contract.md).
class DownloadEvent {
  const DownloadEvent({
    required this.taskId,
    required this.state,
    this.progress = -1,
    this.etaSeconds = -1,
    this.title,
    this.filePath,
    this.mimeType,
    this.filePaths,
    this.mimeTypes,
    this.savedUri,
    this.copyError,
    this.notified = false,
    this.errorCode,
    this.errorMessage,
    this.url,
    this.job = 'download',
    this.waiting = false,
    this.overTarget = false,
    this.expectedBytes = 0,
  });

  /// Smaller copy fetched again: even the smallest sensible version is bigger than the
  /// target (a long video); [expectedBytes] is its estimated size.
  final bool overTarget;
  final int expectedBytes;

  /// Queued behind other downloads (all slots busy), not just about to start.
  final bool waiting;

  final String taskId;

  /// The link being downloaded (null for a smaller copy and from older events).
  final String? url;

  /// `download` or `smallCopy`.
  final String job;
  bool get isDownload => job == 'download';

  bool get isFinished =>
      state == DownloadState.done || state == DownloadState.error || state == DownloadState.cancelled;
  final DownloadState state;
  final double progress; // 0..100, -1 unknown
  final int etaSeconds; // -1 unknown
  final String? title;
  final String? filePath;
  final String? mimeType;

  /// On done: every file of the result in order ([filePath] is the first); several
  /// for an Instagram post. Null from older events (then just [filePath]).
  final List<String>? filePaths;
  final List<String>? mimeTypes;
  final String? savedUri;

  /// On done: why the "keep a copy" copy is missing, null if it isn't.
  final String? copyError;

  /// On done/error: the native side posted a notification because the UI that
  /// started the download wasn't on screen. Don't open the share sheet then.
  final bool notified;
  final String? errorCode;
  final String? errorMessage;

  factory DownloadEvent.fromMap(Map<dynamic, dynamic> m) => DownloadEvent(
        taskId: (m['taskId'] ?? '') as String,
        state: DownloadState.parse(m['state'] as String?),
        progress: (m['progress'] as num?)?.toDouble() ?? -1,
        etaSeconds: (m['etaSeconds'] as num?)?.toInt() ?? -1,
        title: m['title'] as String?,
        filePath: m['filePath'] as String?,
        mimeType: m['mimeType'] as String?,
        filePaths: _strings(m['filePaths']),
        mimeTypes: _strings(m['mimeTypes']),
        savedUri: m['savedUri'] as String?,
        copyError: m['copyError'] as String?,
        notified: (m['notified'] as bool?) ?? false,
        errorCode: m['errorCode'] as String?,
        errorMessage: m['errorMessage'] as String?,
        url: m['url'] as String?,
        job: (m['job'] as String?) ?? 'download',
        waiting: (m['waiting'] as bool?) ?? false,
        overTarget: (m['overTarget'] as bool?) ?? false,
        expectedBytes: (m['expectedBytes'] as num?)?.toInt() ?? 0,
      );
}

List<String>? _strings(Object? v) => v is List ? [for (final e in v) if (e is String) e] : null;

/// What the share pop-up was opened with (`getShareTask`).
class ShareTask {
  const ShareTask({this.url, this.taskId, this.event});

  /// The link found in the shared text; null if there was none.
  final String? url;

  /// The download the native side already started for [url]; null if Dart has
  /// to start it.
  final String? taskId;

  /// The newest event of that download when asked (it may already be over).
  final DownloadEvent? event;

  static ShareTask? fromMap(Map<dynamic, dynamic>? m) {
    if (m == null) return null;
    final event = m['event'];
    return ShareTask(
      url: m['url'] as String?,
      taskId: m['taskId'] as String?,
      event: event is Map ? DownloadEvent.fromMap(event) : null,
    );
  }
}

/// Thrown by [Downloader.updateYtDlp] while a download is running.
class YtDlpBusyException implements Exception {
  const YtDlpBusyException();
}

/// Dart side of the native downloader. Abstract so tests can fake it.
abstract class Downloader {
  Stream<DownloadEvent> get events;

  /// The share pop-up's link and its natively started download; null when this
  /// isn't a share launch.
  Future<ShareTask?> getShareTask();

  /// Called when a new link was shared into the pop-up that is already open.
  set onShareChanged(void Function()? callback);

  /// [clip]: keep only this section (the Grab page); null = the full video.
  /// [imageFormat]: how the pictures of an Instagram post are saved (jpg/png/webp).
  Future<String> startDownload({
    required String url,
    required String format,
    required String quality,
    required bool keepCopy,
    ClipRange? clip,
    String imageFormat = 'jpg',
  });
  Future<void> cancelDownload(String taskId);

  /// "Share a smaller copy" of the finished video at [path] (H.264/AAC MP4 that fits
  /// about 100 MB, made by the native service). Returns a task id; its events end
  /// with `done` (the copy in `filePath`) like a download's.
  Future<String> startSmallCopy(String path, {String? title});

  /// A "Share smaller" tap in a finished-download notification that opened the app:
  /// `{path, title}`, taken once; null if there is none.
  Future<Map<String, String?>?> takeSmallCopyRequest();

  /// Called when such a tap reaches the app while it is open.
  set onSmallCopyRequested(void Function()? callback);
  Future<void> shareFile(String path, String mimeType);

  /// Several files in one share sheet (ACTION_SEND_MULTIPLE).
  Future<void> shareFiles(List<String> paths, List<String> mimeTypes);
  Future<void> openFile(String path, String mimeType);
  Future<bool> fileExists(String path);

  /// The history as JSON (see `HistoryEntry.decodeList`), newest first.
  Future<String> getHistory();

  /// Removes the entry of the file at [path]; returns the new history JSON.
  Future<String> removeHistory(String path);

  /// A short system toast (visible over the share sheet).
  Future<void> showToast(String message);

  /// Returns "updated" or "up_to_date"; throws on failure
  /// ([YtDlpBusyException] while a download is running).
  Future<String> updateYtDlp();

  /// The once-a-day update; does nothing unless it is due.
  Future<void> autoUpdateYtDlp();
  Future<String?> getYtDlpVersion();
  Future<bool> requestNotificationPermission();

  /// The device's ABIs, most preferred first (`Build.SUPPORTED_ABIS`).
  Future<List<String>> getSupportedAbis();
  Future<void> finish();
}

class ChannelDownloader implements Downloader {
  ChannelDownloader();

  static const _method = MethodChannel('io.github.brandart1.grabbit/downloader');
  static const _progress = EventChannel('io.github.brandart1.grabbit/progress');

  @override
  late final Stream<DownloadEvent> events = _progress
      .receiveBroadcastStream()
      .where((e) => e is Map)
      .map((e) => DownloadEvent.fromMap(e as Map));

  void Function()? _onShareChanged;
  void Function()? _onSmallCopyRequested;

  void _listenToNative() {
    _method.setMethodCallHandler(_onShareChanged == null && _onSmallCopyRequested == null
        ? null
        : (call) async {
            if (call.method == 'shareChanged') _onShareChanged?.call();
            if (call.method == 'smallCopyRequested') _onSmallCopyRequested?.call();
          });
  }

  @override
  Future<ShareTask?> getShareTask() async =>
      ShareTask.fromMap(await _method.invokeMapMethod<dynamic, dynamic>('getShareTask'));

  @override
  set onShareChanged(void Function()? callback) {
    _onShareChanged = callback;
    _listenToNative();
  }

  @override
  set onSmallCopyRequested(void Function()? callback) {
    _onSmallCopyRequested = callback;
    _listenToNative();
  }

  @override
  Future<String> startSmallCopy(String path, {String? title}) async =>
      (await _method.invokeMethod<String>('startSmallCopy', {'path': path, 'title': title}))!;

  @override
  Future<Map<String, String?>?> takeSmallCopyRequest() async {
    final m = await _method.invokeMapMethod<String, dynamic>('takeSmallCopyRequest');
    if (m == null || m['path'] is! String) return null;
    return {'path': m['path'] as String, 'title': m['title'] as String?};
  }

  @override
  Future<String> startDownload({
    required String url,
    required String format,
    required String quality,
    required bool keepCopy,
    ClipRange? clip,
    String imageFormat = 'jpg',
  }) async {
    final id = await _method.invokeMethod<String>('startDownload', {
      'url': url,
      'format': format,
      'quality': quality,
      'keepCopy': keepCopy,
      'imageFormat': imageFormat,
      if (clip != null) 'clipStartMs': clip.startMs,
      if (clip != null) 'clipEndMs': clip.endMs,
    });
    return id!;
  }

  @override
  Future<void> cancelDownload(String taskId) =>
      _method.invokeMethod('cancelDownload', {'taskId': taskId});

  @override
  Future<void> shareFile(String path, String mimeType) =>
      _method.invokeMethod('shareFile', {'path': path, 'mimeType': mimeType});

  @override
  Future<void> shareFiles(List<String> paths, List<String> mimeTypes) =>
      _method.invokeMethod('shareFiles', {'paths': paths, 'mimeTypes': mimeTypes});

  @override
  Future<void> openFile(String path, String mimeType) =>
      _method.invokeMethod('openFile', {'path': path, 'mimeType': mimeType});

  @override
  Future<bool> fileExists(String path) async =>
      (await _method.invokeMethod<bool>('fileExists', {'path': path})) ?? false;

  @override
  Future<String> getHistory() async => (await _method.invokeMethod<String>('getHistory')) ?? '[]';

  @override
  Future<String> removeHistory(String path) async =>
      (await _method.invokeMethod<String>('removeHistory', {'path': path})) ?? '[]';

  @override
  Future<void> showToast(String message) =>
      _method.invokeMethod('showToast', {'message': message});

  @override
  Future<String> updateYtDlp() async {
    try {
      return (await _method.invokeMethod<String>('updateYtDlp')) ?? 'up_to_date';
    } on PlatformException catch (e) {
      if (e.code == 'busy') throw const YtDlpBusyException();
      rethrow;
    }
  }

  @override
  Future<void> autoUpdateYtDlp() => _method.invokeMethod('autoUpdateYtDlp');

  @override
  Future<String?> getYtDlpVersion() => _method.invokeMethod<String>('getYtDlpVersion');

  @override
  Future<bool> requestNotificationPermission() async =>
      (await _method.invokeMethod<bool>('requestNotificationPermission')) ?? false;

  @override
  Future<List<String>> getSupportedAbis() async =>
      (await _method.invokeListMethod<String>('getSupportedAbis')) ?? const [];

  @override
  Future<void> finish() => _method.invokeMethod('finish');
}
