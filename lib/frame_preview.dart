import 'dart:async';

import 'package:flutter/widgets.dart';
import 'package:video_player/video_player.dart' as vp;

import 'video_info.dart';

/// Shows one still frame of a video at a time, for the section picker.
abstract class FramePreview extends ChangeNotifier {
  /// A frame can be shown.
  bool get ready;

  /// The preview cannot load; show the thumbnail instead.
  bool get failed;

  /// Shows the frame at [position]. Calls while a seek runs are coalesced to the newest.
  Future<void> seek(Duration position);

  Widget build(BuildContext context);
}

typedef FramePreviewFactory = FramePreview Function(VideoInfo info);

/// A paused ExoPlayer (video_player) on the low-resolution stream; seeking it
/// renders the exact frame at that time.
class VideoPlayerFramePreview extends FramePreview {
  VideoPlayerFramePreview(VideoInfo info) {
    final url = info.previewUrl;
    if (url == null) {
      _failed = true;
      return;
    }
    final c = vp.VideoPlayerController.networkUrl(
      Uri.parse(url),
      httpHeaders: info.previewHeaders,
      formatHint: info.previewIsHls ? vp.VideoFormat.hls : null,
      videoPlayerOptions: vp.VideoPlayerOptions(mixWithOthers: true),
    );
    _controller = c;
    unawaited(_init(c));
  }

  vp.VideoPlayerController? _controller;
  bool _ready = false;
  bool _failed = false;
  bool _disposed = false;
  bool _seeking = false;
  Duration? _pending;

  @override
  bool get ready => _ready;
  @override
  bool get failed => _failed;

  Future<void> _init(vp.VideoPlayerController c) async {
    try {
      await c.initialize().timeout(const Duration(seconds: 20));
      await c.setVolume(0);
      await c.pause();
      if (_disposed) return;
      _ready = !c.value.hasError;
      _failed = c.value.hasError;
      final p = _pending;
      _pending = null;
      if (p != null) unawaited(seek(p));
    } catch (_) {
      _failed = true;
    }
    if (!_disposed) notifyListeners();
  }

  @override
  Future<void> seek(Duration position) async {
    final c = _controller;
    if (c == null || _failed || _disposed) return;
    if (!_ready || _seeking) {
      _pending = position;
      return;
    }
    _seeking = true;
    try {
      await c.seekTo(position);
    } catch (_) {
      // Keep the last frame.
    } finally {
      _seeking = false;
    }
    final p = _pending;
    _pending = null;
    if (p != null && p != position && !_disposed) await seek(p);
  }

  @override
  Widget build(BuildContext context) {
    final c = _controller;
    if (c == null || !_ready) return const SizedBox.shrink();
    final ratio = c.value.aspectRatio;
    return Center(
      child: AspectRatio(aspectRatio: ratio > 0 ? ratio : 16 / 9, child: vp.VideoPlayer(c)),
    );
  }

  @override
  void dispose() {
    _disposed = true;
    _controller?.dispose();
    super.dispose();
  }
}
