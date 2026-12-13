import 'package:flutter/services.dart';

import 'clip.dart';
import 'models.dart';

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
    this.sizes = const {},
    this.imageCount = 0,
    this.videoCount = 0,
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

  /// Rough size in bytes of the whole video (MP4) per [Quality.wire]; a quality
  /// without an estimate is missing. See `sizes` in docs/channel-contract.md.
  final Map<String, int> sizes;

  /// A post with pictures: an Instagram post read by our own extractor (`getPostInfo`)
  /// or a TikTok photo slideshow (`getWorkerInfo`): how many pictures and videos it
  /// has. Both 0 for anything else.
  final int imageCount;
  final int videoCount;

  /// A post with pictures: grabbed as pictures (+ MP4 for its videos).
  bool get isImagePost => imageCount > 0;

  /// "3 pictures, 1 video" for the Grab page.
  String get itemsLabel {
    String n(int c, String one) => '$c $one${c == 1 ? '' : 's'}';
    return [if (imageCount > 0) n(imageCount, 'picture'), if (videoCount > 0) n(videoCount, 'video')].join(', ');
  }

  /// Estimated bytes of the whole video at [q], or null when unknown.
  int? sizeAt(Quality q) => sizes[q.wire];

  /// A section can be cut only from a video with a known length.
  bool get canSection => !isImagePost && !isLive && durationMs != null && durationMs! >= minSectionVideoMs;

  /// Why a section is not possible, for the Grab page; null if it is.
  String? get noSectionReason {
    if (canSection) return null;
    if (isImagePost) return 'Posts with pictures are saved whole.';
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
        sizes: {
          for (final e in ((m['sizes'] as Map?) ?? const {}).entries)
            if (e.key is String && e.value is num && (e.value as num) > 0) e.key as String: (e.value as num).toInt(),
        },
        imageCount: (m['imageCount'] as num?)?.toInt() ?? 0,
        videoCount: (m['videoCount'] as num?)?.toInt() ?? 0,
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

/// Where video info comes from: our TikTok Worker ([WorkerVideoInfoSource]) for
/// TikTok links, yt-dlp on the device ([ChannelVideoInfoSource]) for everything
/// else and as the fallback ([PreferWorkerInfoSource]). A different download
/// backend can implement this without touching the UI.
abstract class VideoInfoSource {
  /// Throws [VideoInfoException].
  Future<VideoInfo> getInfo(String url);
}

const _channel = MethodChannel('io.github.brandart1.grabbit/downloader');

/// `getInfo` on the downloader channel (docs/channel-contract.md).
class ChannelVideoInfoSource implements VideoInfoSource {
  const ChannelVideoInfoSource({this.method = 'getInfo'});

  /// The channel method: `getInfo` (yt-dlp) or `getWorkerInfo` (TikTok Worker).
  final String method;

  @override
  Future<VideoInfo> getInfo(String url) async {
    try {
      final m = await _channel.invokeMapMethod<dynamic, dynamic>(method, {'url': url});
      if (m == null) throw const VideoInfoException('unknown');
      return VideoInfo.fromMap(url, m);
    } on PlatformException catch (e) {
      throw VideoInfoException(e.code, e.message);
    } on MissingPluginException catch (e) {
      throw VideoInfoException('unknown', e.message);
    }
  }
}

/// `getWorkerInfo`: TikTok links through the grabbit-api Worker (no yt-dlp).
class WorkerVideoInfoSource extends ChannelVideoInfoSource {
  const WorkerVideoInfoSource() : super(method: 'getWorkerInfo');
}

/// `getPostInfo`: Instagram post links through our own extractor (no yt-dlp).
class PostVideoInfoSource extends ChannelVideoInfoSource {
  const PostVideoInfoSource() : super(method: 'getPostInfo');
}

/// TikTok links ask [worker] first (fast), Instagram post links ask [posts]
/// (pictures; a post with videos only is better described by yt-dlp); if that
/// fails for any reason, or for any other link, [fallback] (yt-dlp) answers.
class PreferWorkerInfoSource implements VideoInfoSource {
  const PreferWorkerInfoSource({
    this.worker = const WorkerVideoInfoSource(),
    this.posts = const PostVideoInfoSource(),
    this.fallback = const ChannelVideoInfoSource(),
  });

  final VideoInfoSource worker;
  final VideoInfoSource posts;
  final VideoInfoSource fallback;

  @override
  Future<VideoInfo> getInfo(String url) async {
    if (isTikTokUrl(url)) {
      try {
        return await worker.getInfo(url);
      } on VideoInfoException {
        // Fall through to yt-dlp.
      }
    }
    if (linkKindOf(url) == LinkKind.instagramPost) {
      try {
        final info = await posts.getInfo(url);
        if (info.isImagePost) return info;
      } on VideoInfoException {
        // Fall through to yt-dlp.
      }
    }
    return fallback.getInfo(url);
  }
}
