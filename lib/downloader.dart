import 'dart:async';

import 'package:flutter/services.dart';

/// Download lifecycle states, as sent by the native side.
enum DownloadState {
  queued,
  fetching,
  running,
  processing,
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
    this.savedUri,
    this.errorCode,
    this.errorMessage,
  });

  final String taskId;
  final DownloadState state;
  final double progress; // 0..100, -1 unknown
  final int etaSeconds; // -1 unknown
  final String? title;
  final String? filePath;
  final String? mimeType;
  final String? savedUri;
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
        savedUri: m['savedUri'] as String?,
        errorCode: m['errorCode'] as String?,
        errorMessage: m['errorMessage'] as String?,
      );
}

/// Dart side of the native downloader. Abstract so tests can fake it.
abstract class Downloader {
  Stream<DownloadEvent> get events;
  Future<String?> getSharedText();
  Future<String> startDownload({
    required String url,
    required String format,
    required String quality,
    required bool keepCopy,
  });
  Future<void> cancelDownload(String taskId);
  Future<void> shareFile(String path, String mimeType);
  Future<void> openFile(String path, String mimeType);
  Future<bool> fileExists(String path);

  /// Returns "updated" or "up_to_date"; throws on failure.
  Future<String> updateYtDlp();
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

  @override
  Future<String?> getSharedText() => _method.invokeMethod<String>('getSharedText');

  @override
  Future<String> startDownload({
    required String url,
    required String format,
    required String quality,
    required bool keepCopy,
  }) async {
    final id = await _method.invokeMethod<String>('startDownload', {
      'url': url,
      'format': format,
      'quality': quality,
      'keepCopy': keepCopy,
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
  Future<void> openFile(String path, String mimeType) =>
      _method.invokeMethod('openFile', {'path': path, 'mimeType': mimeType});

  @override
  Future<bool> fileExists(String path) async =>
      (await _method.invokeMethod<bool>('fileExists', {'path': path})) ?? false;

  @override
  Future<String> updateYtDlp() async =>
      (await _method.invokeMethod<String>('updateYtDlp')) ?? 'up_to_date';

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
