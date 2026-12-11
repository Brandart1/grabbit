import 'dart:async';

import 'package:grabbit/downloader.dart';
import 'package:grabbit/models.dart';

class FakeDownloader implements Downloader {
  final controller = StreamController<DownloadEvent>.broadcast();

  /// What getShareTask answers; null = not a share launch.
  ShareTask? shareTask;
  final calls = <String>[];
  Map<String, Object?>? lastStart;

  /// The native-owned history (JSON, like the channel returns it).
  String history = '[]';
  Object? updateError;
  void Function()? shareChanged;

  @override
  Stream<DownloadEvent> get events => controller.stream;
  @override
  Future<ShareTask?> getShareTask() async => shareTask;
  @override
  set onShareChanged(void Function()? callback) => shareChanged = callback;
  @override
  Future<String> startDownload({required String url, required String format, required String quality, required bool keepCopy}) async {
    calls.add('start');
    lastStart = {'url': url, 'format': format, 'quality': quality, 'keepCopy': keepCopy};
    return 't1';
  }

  @override
  Future<void> cancelDownload(String taskId) async => calls.add('cancel:$taskId');
  @override
  Future<void> shareFile(String path, String mimeType) async => calls.add('share:$path:$mimeType');
  @override
  Future<void> openFile(String path, String mimeType) async => calls.add('open');
  @override
  Future<bool> fileExists(String path) async => true;
  @override
  Future<String> getHistory() async {
    calls.add('getHistory');
    return history;
  }

  @override
  Future<String> removeHistory(String path) async {
    calls.add('removeHistory:$path');
    history = HistoryEntry.encodeList(
      HistoryEntry.decodeList(history).where((e) => e.path != path).toList(),
    );
    return history;
  }

  @override
  Future<void> showToast(String message) async => calls.add('toast:$message');
  @override
  Future<String> updateYtDlp() async {
    calls.add('updateYtDlp');
    if (updateError != null) throw updateError!;
    return 'up_to_date';
  }

  @override
  Future<void> autoUpdateYtDlp() async => calls.add('autoUpdateYtDlp');
  @override
  Future<String?> getYtDlpVersion() async => '2026.01.01';
  @override
  Future<bool> requestNotificationPermission() async => false;
  @override
  Future<List<String>> getSupportedAbis() async => ['arm64-v8a'];
  @override
  Future<void> finish() async => calls.add('finish');
}
