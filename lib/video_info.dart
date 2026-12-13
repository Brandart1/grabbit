import 'package:flutter/services.dart';

import 'clip.dart';

/// What the Grab page knows about a link before downloading it.
class VideoInfo {
  const VideoInfo({
    required this.url,
    this.title,
    this.durationMs,
    this.thumbnailUrl,
    this.previewUrl,
    this.previewHeaders = const {},
    this.previewIsHls = false,
    this.isLive = false,
  });

  final String url;
  final String? title;

  /// Null when the length is unknown (live, upcoming, several videos in one post).
  final int? durationMs;
  final String? thumbnailUrl;

  /// A low-resolution stream the preview player can open; null if there is none.
  final String? previewUrl;

  /// HTTP headers the site wants for [previewUrl] (e.g. User-Agent).
  final Map<String, String> previewHeaders;
  final bool previewIsHls;
  final bool isLive;

  /// A section can be cut only from a video with a known length.
  bool get canSection => !isLive && durationMs != null && durationMs! >= minSectionVideoMs;

  /// Why a section is not possible, for the Grab page; null if it is.
  String? get noSectionReason {
    if (canSection) return null;
    if (isLive) return "Live videos can't be cut into a section.";
    if (durationMs == null) return "This video's length is unknown, so it can't be cut into a section.";
    return 'This video is too short to cut a section from.';
  }

  factory VideoInfo.fromMap(String url, Map<dynamic, dynamic> m) => VideoInfo(
        url: url,
        title: m['title'] as String?,
        durationMs: (m['durationMs'] as num?)?.toInt(),
        thumbnailUrl: m['thumbnailUrl'] as String?,
        previewUrl: m['previewUrl'] as String?,
        previewHeaders: {
          for (final e in ((m['previewHeaders'] as Map?) ?? const {}).entries)
            if (e.key is String && e.value is String) e.key as String: e.value as String,
        },
        previewIsHls: (m['previewIsHls'] as bool?) ?? false,
        isLive: (m['isLive'] as bool?) ?? false,
      );
}

/// Why [VideoInfoSource.getInfo] failed; [code] is one of the error codes of
/// docs/channel-contract.md ("network", "private", …) or "cancelled".
class VideoInfoException implements Exception {
  const VideoInfoException(this.code, [this.message]);
  final String code;
  final String? message;

  @override
  String toString() => 'VideoInfoException($code, $message)';
}

/// Where video info comes from. Today that is yt-dlp on the device
/// ([ChannelVideoInfoSource]); a different download backend can implement this
/// without touching the UI.
abstract class VideoInfoSource {
  /// Throws [VideoInfoException].
  Future<VideoInfo> getInfo(String url);
}

/// `getInfo` on the downloader channel (docs/channel-contract.md).
class ChannelVideoInfoSource implements VideoInfoSource {
  const ChannelVideoInfoSource();

  static const _method = MethodChannel('io.github.brandart1.grabbit/downloader');

  @override
  Future<VideoInfo> getInfo(String url) async {
    try {
      final m = await _method.invokeMapMethod<dynamic, dynamic>('getInfo', {'url': url});
      if (m == null) throw const VideoInfoException('unknown');
      return VideoInfo.fromMap(url, m);
    } on PlatformException catch (e) {
      throw VideoInfoException(e.code, e.message);
    } on MissingPluginException catch (e) {
      throw VideoInfoException('unknown', e.message);
    }
  }
}
