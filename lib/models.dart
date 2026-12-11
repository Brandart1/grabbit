import 'dart:convert';

/// First http(s) URL in [text], with trailing punctuation removed.
/// Share text from TikTok/Instagram/YouTube often has words around the link.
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
  best('best', 'Best'),
  p1080('1080', '1080p'),
  p720('720', '720p'),
  smallest('smallest', 'Smallest');

  const Quality(this.wire, this.label);
  final String wire;
  final String label;

  static Quality parse(String? s) =>
      Quality.values.firstWhere((e) => e.wire == s, orElse: () => Quality.best);
}

class AppSettings {
  const AppSettings({
    this.format = VideoFormat.mp4,
    this.quality = Quality.best,
    this.keepCopy = false,
  });

  final VideoFormat format;
  final Quality quality;
  final bool keepCopy;

  /// Quality is meaningless for audio, so it is sent as "best".
  String get wireFormat => format.wire;
  String get wireQuality => format.isAudio ? Quality.best.wire : quality.wire;

  AppSettings copyWith({VideoFormat? format, Quality? quality, bool? keepCopy}) =>
      AppSettings(
        format: format ?? this.format,
        quality: quality ?? this.quality,
        keepCopy: keepCopy ?? this.keepCopy,
      );
}

class HistoryEntry {
  const HistoryEntry({
    required this.title,
    required this.url,
    required this.path,
    required this.mimeType,
    required this.format,
    required this.date,
  });

  final String title;
  final String url;
  final String path;
  final String mimeType;
  final String format; // wire value
  final DateTime date;

  String get host => hostOf(url);

  Map<String, dynamic> toJson() => {
        'title': title,
        'url': url,
        'path': path,
        'mimeType': mimeType,
        'format': format,
        'date': date.toIso8601String(),
      };

  factory HistoryEntry.fromJson(Map<String, dynamic> j) => HistoryEntry(
        title: (j['title'] as String?) ?? '',
        url: (j['url'] as String?) ?? '',
        path: (j['path'] as String?) ?? '',
        mimeType: (j['mimeType'] as String?) ?? 'video/mp4',
        format: (j['format'] as String?) ?? 'mp4',
        date: DateTime.tryParse((j['date'] as String?) ?? '') ??
            DateTime.fromMillisecondsSinceEpoch(0),
      );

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

const maxHistory = 30;

/// Friendly text for an error code from the native side.
String friendlyError(String? code) => switch (code) {
      'private' => 'This video is private or has been removed, so Grabbit cannot get it.',
      'unsupported' => "Grabbit doesn't know how to download from this link.",
      'network' => 'No connection. Check your internet and try again.',
      'login_required' =>
        'This video needs you to be logged in, which Grabbit cannot do yet.',
      _ => 'Something went wrong while grabbing this video.',
    };
