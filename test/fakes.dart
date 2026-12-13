import 'dart:async';

import 'package:flutter/widgets.dart';
import 'package:grabbit/clip.dart';
import 'package:grabbit/clipboard_offer.dart';
import 'package:grabbit/downloader.dart';
import 'package:grabbit/frame_preview.dart';
import 'package:grabbit/models.dart';
import 'package:grabbit/video_info.dart';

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
  Future<String> startDownload({
    required String url,
    required String format,
    required String quality,
    required bool keepCopy,
    ClipRange? clip,
    String imageFormat = 'jpg',
  }) async {
    calls.add('start');
    lastStart = {
      'url': url,
      'format': format,
      'quality': quality,
      'keepCopy': keepCopy,
      if (imageFormat != 'jpg') 'imageFormat': imageFormat,
      if (clip != null) 'clipStartMs': clip.startMs,
      if (clip != null) 'clipEndMs': clip.endMs,
    };
    // t1, t2, … for grabs in a row.
    return 't${calls.where((c) => c == 'start').length}';
  }

  @override
  Future<void> cancelDownload(String taskId) async => calls.add('cancel:$taskId');

  /// What takeSmallCopyRequest answers (once).
  Map<String, String?>? smallCopyRequest;
  void Function()? smallCopyRequested;

  @override
  Future<String> startSmallCopy(String path, {String? title}) async {
    calls.add('smallCopy:$path');
    return 's1';
  }

  @override
  Future<Map<String, String?>?> takeSmallCopyRequest() async {
    final r = smallCopyRequest;
    smallCopyRequest = null;
    return r;
  }

  @override
  set onSmallCopyRequested(void Function()? callback) => smallCopyRequested = callback;
  @override
  Future<void> shareFile(String path, String mimeType) async => calls.add('share:$path:$mimeType');
  @override
  Future<void> shareFiles(List<String> paths, List<String> mimeTypes) async =>
      calls.add('shareFiles:${paths.join(',')}:${mimeTypes.join(',')}');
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

/// Answers getInfo from [infos]; a missing URL fails like an unknown error.
class FakeInfoSource implements VideoInfoSource {
  final infos = <String, VideoInfo>{};
  final asked = <String>[];

  /// When set, getInfo waits for it (to test the loading state).
  Completer<void>? gate;

  @override
  Future<VideoInfo> getInfo(String url) async {
    asked.add(url);
    await gate?.future;
    final info = infos[url];
    if (info == null) throw const VideoInfoException('unknown', 'no info');
    return info;
  }
}

/// Records seeks instead of decoding video.
class FakeFramePreview extends FramePreview {
  FakeFramePreview(this.info, {this.works = true});
  final VideoInfo info;
  final bool works;
  final seeks = <Duration>[];
  bool disposed = false;

  @override
  bool get ready => works;
  @override
  bool get failed => !works;

  @override
  Future<void> seek(Duration position) async => seeks.add(position);

  @override
  Widget build(BuildContext context) =>
      Text('frame ${seeks.isEmpty ? '-' : seeks.last.inMilliseconds}', key: const Key('fake-frame'));

  @override
  void dispose() {
    disposed = true;
    super.dispose();
  }
}

/// A clipboard for the copied-link offer; counts reads (each one is a toast on Android 12+).
class FakeClipboard implements ClipboardReader {
  String? text;
  int hasTextCalls = 0;
  int reads = 0;

  @override
  Future<bool> hasText() async {
    hasTextCalls++;
    return text != null;
  }

  @override
  Future<String?> readText() async {
    reads++;
    return text;
  }
}
