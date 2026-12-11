import 'dart:async';

import 'package:grabbit/downloader.dart';

class FakeDownloader implements Downloader {
  final controller = StreamController<DownloadEvent>.broadcast();
  String? sharedText;
  final calls = <String>[];
  Map<String, Object?>? lastStart;

  @override
  Stream<DownloadEvent> get events => controller.stream;
  @override
  Future<String?> getSharedText() async => sharedText;
  @override
  Future<String> startDownload({required String url, required String format, required String quality, required bool keepCopy}) async {
    calls.add('start');
    lastStart = {'url': url, 'format': format, 'quality': quality, 'keepCopy': keepCopy};
    return 't1';
  }

  @override
  Future<void> cancelDownload(String taskId) async => calls.add('cancel');
  @override
  Future<void> shareFile(String path, String mimeType) async => calls.add('share:$path:$mimeType');
  @override
  Future<void> openFile(String path, String mimeType) async => calls.add('open');
  @override
  Future<bool> fileExists(String path) async => true;
  @override
  Future<String> updateYtDlp() async => 'up_to_date';
  @override
  Future<String?> getYtDlpVersion() async => '2026.01.01';
  @override
  Future<bool> requestNotificationPermission() async => false;
  @override
  Future<List<String>> getSupportedAbis() async => ['arm64-v8a'];
  @override
  Future<void> finish() async => calls.add('finish');
}
