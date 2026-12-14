import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:grabbit/app_state.dart';
import 'package:grabbit/download_flow.dart';
import 'package:grabbit/downloader.dart';
import 'package:grabbit/home.dart';
import 'package:grabbit/models.dart';
import 'package:grabbit/store.dart';
import 'package:grabbit/update_service.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'fakes.dart';
import 'helpers.dart';

void main() {
  Future<FakeDownloader> pumpApp(WidgetTester tester, Map<String, Object> prefs) async {
    SharedPreferences.setMockInitialValues(prefs);
    final d = FakeDownloader();
    final state = AppState(
      d,
      Store(await SharedPreferences.getInstance()),
      info: FakeInfoSource(),
      previews: FakeFramePreview.new,
    );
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
    await tapGrab(tester);
    expect(d.lastStart, {'url': 'https://youtu.be/abc123', 'format': 'mp3', 'quality': 'best', 'keepCopy': false});
  });

  testWidgets('video quality can be picked per grab', (tester) async {
    final d = await pumpApp(tester, {});
    await tester.tap(find.text('720p'));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextField), 'https://www.tiktok.com/@a/video/1');
    await tapGrab(tester);
    expect(d.lastStart?['format'], 'mp4');
    expect(d.lastStart?['quality'], '720');
  });

  testWidgets('Max quality can be picked and has a hint', (tester) async {
    final d = await pumpApp(tester, {});
    expect(find.text('Best (most compatible)'), findsOneWidget);
    expect(find.textContaining('Max can be 4K, but may not play everywhere.'), findsOneWidget);
    await tester.tap(find.text('Max (any codec)'));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextField), 'https://youtu.be/abc123');
    await tapGrab(tester);
    expect(d.lastStart, {'url': 'https://youtu.be/abc123', 'format': 'mp4', 'quality': 'max', 'keepCopy': false});
  });

  testWidgets('Settings explains Best and Max', (tester) async {
    await pumpApp(tester, {});
    await tester.tap(find.text('Settings'));
    await tester.pumpAndSettle();
    // One quality per kind of link (YouTube, TikTok, Instagram, other); some may be below the fold.
    expect(
      find.descendant(of: find.byType(SettingsPage), matching: find.text('Best (most compatible)'), skipOffstage: false),
      findsNWidgets(4),
    );
    final hint = find.textContaining('Max can be 4K, but may not play everywhere. Picture posts');
    await showInSettings(tester, hint);
    expect(hint, findsOneWidget);
  });

  String historyJson(String path) => HistoryEntry.encodeList([
        HistoryEntry(
          title: 'Clip',
          url: 'https://youtu.be/abc123',
          path: path,
          mimeType: 'video/mp4',
          format: 'mp4',
          date: DateTime(2026, 12, 11),
        ),
      ]);

  testWidgets('a finished grab is in History once, as written by the native side', (tester) async {
    final d = await pumpApp(tester, {});
    await tester.enterText(find.byType(TextField), 'https://youtu.be/abc123');
    await tapGrab(tester);

    // The service writes the entry, then reports "done".
    d.history = historyJson('/d/f.mp4');
    d.controller.add(const DownloadEvent(taskId: 't1', state: DownloadState.done, title: 'Clip', filePath: '/d/f.mp4', mimeType: 'video/mp4'));
    await tester.pumpAndSettle();
    expect(find.text('Done'), findsOneWidget);
    expect(find.text("Couldn't save a copy to your gallery."), findsNothing);

    await tester.tap(find.text('History'));
    await tester.pumpAndSettle();
    expect(find.descendant(of: find.byType(ListTile), matching: find.text('Clip')), findsOneWidget);
    // Dart keeps no history of its own any more.
    final prefs = await SharedPreferences.getInstance();
    expect(prefs.getKeys().where((k) => k.contains('history')), isEmpty);
  });

  testWidgets('History tells a Max grab from a Best grab of the same video', (tester) async {
    final d = await pumpApp(tester, {});
    d.history = '[{"title":"Clip","url":"https://youtu.be/abc123","path":"/d/max.mp4","mimeType":"video/mp4",'
        '"format":"mp4","date":"2026-12-11T10:00:00.000","width":3840,"height":2160,"videoCodec":"VP9","quality":"max"},'
        '{"title":"Clip","url":"https://youtu.be/abc123","path":"/d/best.mp4","mimeType":"video/mp4",'
        '"format":"mp4","date":"2026-12-11T09:00:00.000","width":1920,"height":1080,"videoCodec":"H.264","quality":"best"}]';
    d.controller.add(const DownloadEvent(taskId: 'x', state: DownloadState.done, filePath: '/d/max.mp4', mimeType: 'video/mp4', notified: true));
    await tester.pumpAndSettle();
    await tester.tap(find.text('History'));
    await tester.pumpAndSettle();
    expect(find.textContaining('MP4 · 2160p VP9 · Max'), findsOneWidget);
    expect(find.textContaining('MP4 · 1080p H.264 · Best'), findsOneWidget);
  });

  testWidgets('a download finished elsewhere (share pop-up) shows up in History', (tester) async {
    final d = await pumpApp(tester, {});
    d.history = historyJson('/d/shared.mp4');
    d.controller.add(const DownloadEvent(taskId: 'from-share', state: DownloadState.done, filePath: '/d/shared.mp4', mimeType: 'video/mp4', notified: true));
    await tester.pumpAndSettle();
    await tester.tap(find.text('History'));
    await tester.pumpAndSettle();
    expect(find.text('Clip'), findsOneWidget);
  });

  testWidgets('History shows the storage in use and Delete all empties it', (tester) async {
    SharedPreferences.setMockInitialValues({});
    final d = FakeDownloader()
      ..history = historyJson('/d/f.mp4')
      ..storageBytes = 15000000000;
    final state = AppState(d, Store(await SharedPreferences.getInstance()));
    await tester.pumpWidget(GrabbitApp(state: state, updates: const UpdateService.disabled()));
    await tester.pumpAndSettle();
    await tester.tap(find.text('History'));
    await tester.pumpAndSettle();
    expect(find.textContaining('Downloads use 15 GB'), findsOneWidget);
    await tester.tap(find.byKey(const Key('delete-all')));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Cancel'));
    await tester.pumpAndSettle();
    expect(d.calls, isNot(contains('clearHistory')));
    await tester.tap(find.byKey(const Key('delete-all')));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Delete'));
    await tester.pumpAndSettle();
    expect(d.calls, contains('clearHistory'));
    expect(state.history, isEmpty);
    expect(find.textContaining('Nothing here yet'), findsOneWidget);
  });

  testWidgets('swiping a History entry asks first, then deletes it', (tester) async {
    SharedPreferences.setMockInitialValues({});
    final d = FakeDownloader()..history = historyJson('/d/f.mp4');
    final state = AppState(d, Store(await SharedPreferences.getInstance()));
    await tester.pumpWidget(GrabbitApp(state: state, updates: const UpdateService.disabled()));
    await tester.pumpAndSettle();
    await tester.tap(find.text('History'));
    await tester.pumpAndSettle();
    await tester.drag(find.byType(Dismissible), const Offset(-600, 0));
    await tester.pumpAndSettle();
    expect(find.text('Delete this file?'), findsOneWidget);
    await tester.tap(find.text('Delete'));
    await tester.pumpAndSettle();
    expect(d.calls, contains('removeHistory:/d/f.mp4'));
    expect(state.history, isEmpty);
  });

  testWidgets('removing a History entry goes through the native store', (tester) async {
    SharedPreferences.setMockInitialValues({});
    final d = FakeDownloader()..history = historyJson('/d/f.mp4');
    final state = AppState(d, Store(await SharedPreferences.getInstance()));
    await tester.pumpWidget(GrabbitApp(state: state, updates: const UpdateService.disabled()));
    await tester.pumpAndSettle();
    expect(state.history.single.path, '/d/f.mp4');
    await state.remove(state.history.single);
    expect(d.calls, contains('removeHistory:/d/f.mp4'));
    expect(state.history, isEmpty);
    expect(d.history, '[]');
  });

  testWidgets('the result card says when the gallery copy failed', (tester) async {
    final d = await pumpApp(tester, {'flutter.keepCopy': true});
    await tester.enterText(find.byType(TextField), 'https://youtu.be/abc123');
    await tapGrab(tester);
    expect(d.lastStart?['keepCopy'], isTrue);
    d.controller.add(const DownloadEvent(
      taskId: 't1',
      state: DownloadState.done,
      title: 'Clip',
      filePath: '/d/f.mp4',
      mimeType: 'video/mp4',
      copyError: 'permission_denied',
    ));
    await tester.pumpAndSettle();
    expect(find.text('Done'), findsOneWidget);
    expect(find.text("Couldn't save a copy to your gallery."), findsOneWidget);
    expect(find.text('Share'), findsOneWidget);
  });

  testWidgets('the daily yt-dlp update is left to the native side', (tester) async {
    final d = await pumpApp(tester, {});
    expect(d.calls, contains('autoUpdateYtDlp'));
    expect(d.calls, isNot(contains('updateYtDlp')));
  });

  testWidgets('Update yt-dlp says when a download is in the way', (tester) async {
    final d = await pumpApp(tester, {});
    d.updateError = const YtDlpBusyException();
    await tester.tap(find.text('Settings'));
    await tester.pumpAndSettle();
    await showInSettings(tester, find.text('Update yt-dlp'));
    await tester.tap(find.text('Update yt-dlp'));
    await tester.pumpAndSettle();
    expect(find.textContaining('A download is running'), findsOneWidget);
  });

  test('fetching has its own status text', () async {
    final flow = DownloadFlow(FakeDownloader())..state = DownloadState.fetching;
    expect(flow.statusText, 'Getting video info…');
  });
}
