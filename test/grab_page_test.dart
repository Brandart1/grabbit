import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:grabbit/app_state.dart';
import 'package:grabbit/download_flow.dart';
import 'package:grabbit/downloader.dart';
import 'package:grabbit/home.dart';
import 'package:grabbit/store.dart';
import 'package:grabbit/update_service.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'fakes.dart';

void main() {
  Future<FakeDownloader> pumpApp(WidgetTester tester, Map<String, Object> prefs) async {
    SharedPreferences.setMockInitialValues(prefs);
    final d = FakeDownloader();
    final state = AppState(d, Store(await SharedPreferences.getInstance()));
    await tester.pumpWidget(GrabbitApp(state: state, updates: const UpdateService.disabled()));
    await tester.pumpAndSettle();
    return d;
  }

  testWidgets('the format picker starts on the default and is used for the grab', (tester) async {
    final d = await pumpApp(tester, {});
    expect(find.byKey(const Key('grab-format')), findsOneWidget);
    // Default MP4 shows the quality chips; pick MP3 instead.
    expect(find.text('720p'), findsOneWidget);
    await tester.tap(find.text('MP3'));
    await tester.pumpAndSettle();
    expect(find.text('720p'), findsNothing, reason: 'no quality for audio');

    await tester.enterText(find.byType(TextField), 'look https://youtu.be/abc123');
    await tester.tap(find.widgetWithText(FilledButton, 'Grab'));
    await tester.pump();
    expect(d.lastStart, {'url': 'https://youtu.be/abc123', 'format': 'mp3', 'quality': 'best', 'keepCopy': false});
  });

  testWidgets('video quality can be picked per grab', (tester) async {
    final d = await pumpApp(tester, {});
    await tester.tap(find.text('720p'));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextField), 'https://www.tiktok.com/@a/video/1');
    await tester.tap(find.widgetWithText(FilledButton, 'Grab'));
    await tester.pump();
    expect(d.lastStart?['format'], 'mp4');
    expect(d.lastStart?['quality'], '720');
  });

  test('fetching has its own status text', () async {
    SharedPreferences.setMockInitialValues({});
    final flow = DownloadFlow(FakeDownloader(), Store(await SharedPreferences.getInstance()))
      ..state = DownloadState.fetching;
    expect(flow.statusText, 'Getting video info…');
  });
}
