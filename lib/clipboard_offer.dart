import 'package:flutter/services.dart';

import 'models.dart';

/// The clipboard, behind an interface so widget tests can fake it.
///
/// Android 10+ lets an app read the clipboard only while its window has focus, and
/// Android 12+ shows a "Grabbit pasted from your clipboard" toast on every read. So
/// [hasText] (which only looks at the clip's description: no toast) comes first, and
/// the Grab page reads at most once each time the app comes back to the foreground.
abstract class ClipboardReader {
  /// True when the clipboard holds text (a copied link is text/plain). No toast.
  Future<bool> hasText();

  /// The clipboard's text, or null. Shows Android 12+'s toast.
  Future<String?> readText();
}

class SystemClipboardReader implements ClipboardReader {
  const SystemClipboardReader();

  @override
  Future<bool> hasText() async {
    try {
      return await Clipboard.hasStrings();
    } catch (_) {
      return false;
    }
  }

  @override
  Future<String?> readText() async {
    try {
      return (await Clipboard.getData(Clipboard.kTextPlain))?.text;
    } catch (_) {
      return null;
    }
  }
}

/// The link to offer from clipboard [text], or null: the first link in it (same rules
/// as the field, [extractUrl]), only for the sites Grabbit knows (YouTube, TikTok,
/// Instagram; a random copied link is not worth a banner), and not when it is [last]
/// (offered or grabbed before) or already in the field ([current]).
String? clipboardOffer(String? text, {String? last, String? current}) {
  if (text == null || text.length > 4000) return null;
  final url = extractUrl(text);
  if (url == null) return null;
  if (linkKindOf(url) == LinkKind.other) return null;
  if (url == last || url == current) return null;
  return url;
}

/// "tiktok.com/@user/video/74…" for the banner: host without www. plus the path, at
/// most [max] characters (an ellipsis marks the cut). No query string.
String shortLink(String url, {int max = 36}) {
  final u = Uri.tryParse(url);
  var s = u == null || u.host.isEmpty
      ? url.replaceFirst(RegExp(r'^https?://', caseSensitive: false), '')
      : '${u.host.replaceFirst(RegExp(r'^www\.'), '')}${u.path == '/' ? '' : u.path}';
  if (s.length > max) s = '${s.substring(0, max - 1)}…';
  return s;
}
