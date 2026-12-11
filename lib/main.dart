import 'package:flutter/material.dart';

import 'app_state.dart';
import 'downloader.dart';
import 'home.dart';
import 'share_dialog.dart';
import 'store.dart';
import 'update_service.dart';

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  final downloader = ChannelDownloader();
  final store = await Store.open();
  runApp(GrabbitApp(
    state: AppState(downloader, store),
    // The update check lives here only, never in the share dialog.
    updates: UpdateService.production(downloader),
  ));
}

/// Entrypoint of the share-target activity (see docs/channel-contract.md).
@pragma('vm:entry-point')
Future<void> shareMain() async {
  WidgetsFlutterBinding.ensureInitialized();
  final store = await Store.open();
  runApp(ShareApp(downloader: ChannelDownloader(), store: store));
}
