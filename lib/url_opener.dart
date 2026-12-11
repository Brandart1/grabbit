import 'package:url_launcher/url_launcher.dart';

/// Opens [uri] in the browser; false if nothing could handle it.
Future<bool> openExternal(Uri uri) async {
  try {
    return await launchUrl(uri, mode: LaunchMode.externalApplication);
  } catch (_) {
    return false;
  }
}
