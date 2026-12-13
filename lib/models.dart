import 'dart:convert';

import 'clip.dart';

/// First http(s) URL in [text], with trailing punctuation removed.
/// Share text from TikTok/Instagram/YouTube often has words around the link.
///
/// The share pop-up extracts the link natively (`Urls.extract` in Urls.kt) so the
/// download can start before Flutter is up. Keep the two in step; both are
/// tested with the same cases.
String? extractUrl(String? text) {
  if (text == null) return null;
  final m = RegExp(r'https?://[^\s<>"]+', caseSensitive: false).firstMatch(text);
  if (m == null) return null;
  var url = m.group(0)!;
  url = url.replaceFirst(RegExp("[.,;:!?)\\]}>'\"…]+\$"), '');
  return url.length > 'https://'.length ? url : null;
}

String hostOf(String url) {
  final host = Uri.tryParse(url)?.host ?? '';
  return host.startsWith('www.') ? host.substring(4) : host;
}

/// TikTok links (any *.tiktok.com host) go to our Worker first; same rule as
/// Kotlin's `TikTok.isTikTok`.
bool isTikTokUrl(String url) {
  final uri = Uri.tryParse(url.trim());
  if (uri == null || (uri.scheme != 'http' && uri.scheme != 'https')) return false;
  final host = uri.host.toLowerCase();
  return host == 'tiktok.com' || host.endsWith('.tiktok.com');
}

/// What kind of link this is (docs/channel-contract.md, "Link kinds"). Same rules
/// as Kotlin's `LinkKind.of`; both are tested with the same cases.
enum LinkKind {
  youtube('youtube', VideoKind.youtube),
  tiktok('tiktok', VideoKind.tiktok),
  instagramReel('instagram_reel', VideoKind.instagram),
  instagramPost('instagram_post', VideoKind.instagram),
  other('other', VideoKind.other);

  const LinkKind(this.wire, this.videoKind);
  final String wire;

  /// The video default (format + quality) this kind uses. Instagram posts and
  /// reels share one: a post turns out to be pictures or a video only once it has
  /// been looked at.
  final VideoKind videoKind;
}

final _urlParts = RegExp(r'^https?://([^/?#]*)([^?#]*)', caseSensitive: false);
final _instagramMedia = RegExp(r'^(?:/(?!share/)[^/]+)?/(p|tv|reels?)/([^/]+)', caseSensitive: false);

/// Lower-case host without user info, port, trailing dot or "www."; null if [url]
/// isn't http(s). Same as Kotlin's `LinkKind.hostOf`.
String? _kindHost(String url) {
  final m = _urlParts.firstMatch(url.trim());
  if (m == null) return null;
  var host = m.group(1)!;
  final at = host.lastIndexOf('@');
  if (at >= 0) host = host.substring(at + 1);
  host = host.toLowerCase();
  if (host.startsWith('[')) {
    final end = host.indexOf(']');
    host = end >= 0 ? host.substring(0, end + 1) : host;
  } else {
    final colon = host.indexOf(':');
    if (colon >= 0) host = host.substring(0, colon);
  }
  while (host.endsWith('.')) {
    host = host.substring(0, host.length - 1);
  }
  if (host.startsWith('www.')) host = host.substring(4);
  return host.isEmpty ? null : host;
}

bool _isHost(String host, String domain) => host == domain || host.endsWith('.$domain');

LinkKind linkKindOf(String url) {
  final host = _kindHost(url);
  if (host == null) return LinkKind.other;
  if (host == 'youtu.be' || _isHost(host, 'youtube.com') || _isHost(host, 'youtube-nocookie.com')) {
    return LinkKind.youtube;
  }
  if (_isHost(host, 'tiktok.com')) return LinkKind.tiktok;
  if (_isHost(host, 'instagram.com')) {
    final path = _urlParts.firstMatch(url.trim())!.group(2) ?? '';
    final m = _instagramMedia.firstMatch(path);
    return m != null && m.group(1)!.toLowerCase() == 'p' ? LinkKind.instagramPost : LinkKind.instagramReel;
  }
  return LinkKind.other;
}

/// The groups of video defaults in Settings. [key] is the storage suffix
/// (`format.<key>` / `quality.<key>`), read by the native side too.
enum VideoKind {
  youtube('youtube', 'YouTube'),
  tiktok('tiktok', 'TikTok'),
  instagram('instagram', 'Instagram reels and videos'),
  other('other', 'Other sites');

  const VideoKind(this.key, this.label);
  final String key;
  final String label;
}

/// How the pictures of an Instagram post are saved.
enum ImageFormat {
  jpg('jpg', 'JPG', 'JPG (original, as the site sends it)'),
  png('png', 'PNG', 'PNG (lossless, bigger files)'),
  webp('webp', 'WebP', 'WebP (high quality, small files)');

  const ImageFormat(this.wire, this.short, this.label);
  final String wire;
  final String short;
  final String label;

  static ImageFormat parse(String? s) =>
      ImageFormat.values.firstWhere((e) => e.wire == s, orElse: () => ImageFormat.jpg);
}

enum VideoFormat {
  mp4('mp4', 'MP4 video', false),
  webm('webm', 'WebM video', false),
  m4a('m4a', 'M4A audio', true),
  mp3('mp3', 'MP3 audio', true);

  const VideoFormat(this.wire, this.label, this.isAudio);
  final String wire;
  final String label;
  final bool isAudio;

  static VideoFormat parse(String? s) =>
      VideoFormat.values.firstWhere((e) => e.wire == s, orElse: () => VideoFormat.mp4);
}

enum Quality {
  max('max', 'Max (any codec)'),
  best('best', 'Best (most compatible)'),
  p1080('1080', '1080p'),
  p720('720', '720p'),
  smallest('smallest', 'Smallest');

  const Quality(this.wire, this.label);
  final String wire;
  final String label;

  static Quality parse(String? s) =>
      Quality.values.firstWhere((e) => e.wire == s, orElse: () => Quality.best);
}

/// The default format and quality of one [VideoKind].
class KindDefault {
  const KindDefault(this.format, this.quality);
  final VideoFormat format;
  final Quality quality;

  @override
  bool operator ==(Object other) =>
      other is KindDefault && other.format == format && other.quality == quality;

  @override
  int get hashCode => Object.hash(format, quality);
}

/// The settings, and also what one download is started with.
///
/// [format]/[quality] are the video choice of a grab; as stored settings they are
/// the old single default (app versions before 2.0.0-alpha.7), which every
/// [VideoKind] without its own entry in [kinds] uses. That is the migration: the
/// old default becomes each kind's initial value without rewriting anything.
class AppSettings {
  const AppSettings({
    this.format = VideoFormat.mp4,
    this.quality = Quality.best,
    this.keepCopy = false,
    this.imageFormat = ImageFormat.jpg,
    this.kinds = const {},
    this.clipboardCheck = true,
  });

  final VideoFormat format;
  final Quality quality;
  final bool keepCopy;

  /// Pictures of picture posts (Instagram posts, TikTok photo slideshows).
  final ImageFormat imageFormat;

  /// Per-kind video defaults; a missing kind uses [format]/[quality].
  final Map<VideoKind, KindDefault> kinds;

  /// Offer a copied link on the Grab page when the app comes to the foreground.
  final bool clipboardCheck;

  /// Quality is meaningless for audio, so it is sent as "best".
  String get wireFormat => format.wire;
  String get wireQuality => format.isAudio ? Quality.best.wire : quality.wire;

  KindDefault defaultFor(VideoKind kind) => kinds[kind] ?? KindDefault(format, quality);

  /// What a grab of [url] starts with: its kind's video default, the image format
  /// and "keep a copy".
  AppSettings forLink(String url) => forKind(linkKindOf(url).videoKind);

  AppSettings forKind(VideoKind kind) {
    final d = defaultFor(kind);
    return AppSettings(
        format: d.format, quality: d.quality, keepCopy: keepCopy, imageFormat: imageFormat, clipboardCheck: clipboardCheck);
  }

  AppSettings withKind(VideoKind kind, KindDefault value) =>
      copyWith(kinds: {for (final k in VideoKind.values) k: defaultFor(k), kind: value});

  AppSettings copyWith({
    VideoFormat? format,
    Quality? quality,
    bool? keepCopy,
    ImageFormat? imageFormat,
    Map<VideoKind, KindDefault>? kinds,
    bool? clipboardCheck,
  }) =>
      AppSettings(
        format: format ?? this.format,
        quality: quality ?? this.quality,
        keepCopy: keepCopy ?? this.keepCopy,
        imageFormat: imageFormat ?? this.imageFormat,
        kinds: kinds ?? this.kinds,
        clipboardCheck: clipboardCheck ?? this.clipboardCheck,
      );
}

/// One file of a history entry (an Instagram post has several).
class HistoryFile {
  const HistoryFile(this.path, this.mimeType);
  final String path;
  final String mimeType;
}

class HistoryEntry {
  const HistoryEntry({
    required this.title,
    required this.url,
    required this.path,
    required this.mimeType,
    required this.format,
    required this.date,
    this.clip,
    List<HistoryFile>? files,
    this.thumbnail,
    this.width,
    this.height,
    this.videoCodec,
    this.audioKbps,
    this.quality,
  }) : _files = files; // ignore: prefer_initializing_formals

  /// What the file really is (recorded since 2.0.0-alpha.8; null in older entries).
  final int? width;
  final int? height;

  /// "H.264", "VP9", … of the file's video track.
  final String? videoCodec;

  /// Bitrate of an audio file's sound.
  final int? audioKbps;

  /// The quality setting the grab used (wire value: max, best, 1080, 720, smallest).
  final String? quality;

  final String title;
  final String url;
  final String path;
  final String mimeType;
  final String format; // wire value
  final DateTime date;

  /// The section this file holds; null for the full video.
  final ClipRange? clip;

  final List<HistoryFile>? _files;

  /// Every file of the entry in order; [path] is the first. One for a video.
  List<HistoryFile> get files => _files ?? [HistoryFile(path, mimeType)];

  /// A picture to show in the list (an Instagram post's first picture), if any.
  final String? thumbnail;

  /// Several files (a post): opening and sharing hand over all of them.
  bool get isMulti => files.length > 1;

  /// A single video: "Share a smaller copy" is offered for it.
  bool get canShrink => !isMulti && mimeType.startsWith('video/');

  String get host => hostOf(url);

  Map<String, dynamic> toJson() => {
        'title': title,
        'url': url,
        'path': path,
        'mimeType': mimeType,
        'format': format,
        'date': date.toIso8601String(),
        if (clip != null) 'clipStartMs': clip!.startMs,
        if (clip != null) 'clipEndMs': clip!.endMs,
        if (_files != null) 'files': [for (final f in _files) {'path': f.path, 'mimeType': f.mimeType}],
        if (thumbnail != null) 'thumbnail': thumbnail,
        if (width != null) 'width': width,
        if (height != null) 'height': height,
        if (videoCodec != null) 'videoCodec': videoCodec,
        if (audioKbps != null) 'audioKbps': audioKbps,
        if (quality != null) 'quality': quality,
      };

  factory HistoryEntry.fromJson(Map<String, dynamic> j) => HistoryEntry(
        title: (j['title'] as String?) ?? '',
        url: (j['url'] as String?) ?? '',
        path: (j['path'] as String?) ?? '',
        mimeType: (j['mimeType'] as String?) ?? 'video/mp4',
        format: (j['format'] as String?) ?? 'mp4',
        date: DateTime.tryParse((j['date'] as String?) ?? '') ??
            DateTime.fromMillisecondsSinceEpoch(0),
        clip: _clipOf(j['clipStartMs'], j['clipEndMs']),
        files: _filesOf(j['files']),
        thumbnail: j['thumbnail'] as String?,
        width: (j['width'] as num?)?.toInt(),
        height: (j['height'] as num?)?.toInt(),
        videoCodec: j['videoCodec'] as String?,
        audioKbps: (j['audioKbps'] as num?)?.toInt(),
        quality: j['quality'] as String?,
      );

  /// For the History list: "MP4 · 2160p VP9 · Max", "M4A · 128 kbps"; entries without
  /// the recorded details (older ones, pictures) show [formatLabel] as before.
  String get detailLabel {
    final hasVideo = width != null && height != null && width! > 0 && height! > 0;
    if (!hasVideo && videoCodec == null && audioKbps == null && quality == null) return formatLabel(format);
    final parts = <String>[format.toUpperCase()];
    final picture = [
      // Short side, so a portrait 1080×1920 TikTok is "1080p" like a landscape one.
      if (hasVideo) '${width! < height! ? width : height}p',
      if (videoCodec != null) videoCodec!,
    ].join(' ');
    if (picture.isNotEmpty) parts.add(picture);
    if (audioKbps != null && audioKbps! > 0) parts.add('$audioKbps kbps');
    final q = quality == null ? null : qualityShortLabel(quality!);
    if (q != null) parts.add(q);
    return parts.join(' · ');
  }

  static List<HistoryFile>? _filesOf(Object? list) {
    if (list is! List) return null;
    final files = [
      for (final f in list)
        if (f is Map && f['path'] is String)
          HistoryFile(f['path'] as String, (f['mimeType'] as String?) ?? 'application/octet-stream'),
    ];
    return files.isEmpty ? null : files;
  }

  static ClipRange? _clipOf(Object? start, Object? end) =>
      start is num && end is num ? ClipRange(start.toInt(), end.toInt()) : null;

  static String encodeList(List<HistoryEntry> list) =>
      jsonEncode(list.map((e) => e.toJson()).toList());

  static List<HistoryEntry> decodeList(String? s) {
    if (s == null || s.isEmpty) return [];
    try {
      return [
        for (final e in jsonDecode(s) as List) HistoryEntry.fromJson(e as Map<String, dynamic>),
      ];
    } catch (_) {
      return [];
    }
  }
}

/// One line under the quality choice, in Settings and on the Grab page.
const qualityHint = 'Max can be 4K, but may not play everywhere.';

/// Downloads the native side runs at the same time (`DownloadQueue.MAX_PARALLEL`).
const maxParallelDownloads = 2;

/// Shown when "keep a copy" was on but the copy could not be saved.
const copyFailedText = "Couldn't save a copy to your gallery.";

/// The quality setting in a History line: Max, Best, ≤1080p, ≤720p, Smallest.
String? qualityShortLabel(String wire) => switch (wire) {
      'max' => 'Max',
      'best' => 'Best',
      '1080' => '≤1080p',
      '720' => '≤720p',
      'smallest' => 'Smallest',
      _ => null,
    };

/// "MP4 video", "JPG pictures", … for a history entry's `format`.
String formatLabel(String wire) {
  for (final f in ImageFormat.values) {
    if (f.wire == wire) return '${f.short} pictures';
  }
  return VideoFormat.parse(wire).label;
}

/// Friendly text for an error code from the native side. [url]: the link, for
/// site-specific wording (Instagram posts).
String friendlyError(String? code, {String? url}) {
  final kind = url == null ? null : linkKindOf(url);
  if (kind == LinkKind.instagramPost || kind == LinkKind.instagramReel) {
    switch (code) {
      case 'login_required':
        return 'Instagram wants a login to show this, which Grabbit cannot do yet. '
            'If the post is public, Instagram may be limiting requests: try again later.';
      case 'private':
        return 'This post is private, so Grabbit cannot get it.';
      case 'unavailable':
        return "This post isn't available anymore. It may have been deleted or made private.";
    }
  }
  return _friendlyError(code);
}

String _friendlyError(String? code) => switch (code) {
      'private' => 'This video is private, so Grabbit cannot get it.',
      'unavailable' =>
        "This video isn't available anymore. It may have been deleted or made private.",
      'storage' => 'Your phone is out of storage space.',
      'unsupported' => "Grabbit doesn't know how to download from this link.",
      'network' => 'No connection. Check your internet and try again.',
      'clip_failed' => "The video was downloaded, but this phone couldn't cut the section.",
      'login_required' =>
        'This video needs you to be logged in, which Grabbit cannot do yet.',
      _ => 'Something went wrong while grabbing this video.',
    };
