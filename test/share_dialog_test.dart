import 'package:flutter_test/flutter_test.dart';
import 'package:grabbit/downloader.dart';
import 'package:grabbit/share_dialog.dart';
import 'package:grabbit/store.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'fakes.dart';

Future<(FakeDownloader, Store)> setup(WidgetTester tester, String? text) async {
  SharedPreferences.setMockInitialValues({});
  final store = Store(await SharedPreferences.getInstance());
  final fake = FakeDownloader()..sharedText = text;
  await tester.pumpWidget(ShareApp(downloader: fake, store: store));
  await tester.pump();
  await tester.pump();
  return (fake, store);
}

void main() {
  testWidgets('download -> progress -> done shares file and finishes', (tester) async {
    final (fake, store) = await setup(tester, 'Fun clip https://vm.tiktok.com/ZM1/ #x');
    expect(fake.lastStart!['url'], 'https://vm.tiktok.com/ZM1/');
    expect(fake.lastStart!['format'], 'mp4');

    fake.controller.add(const DownloadEvent(taskId: 't1', state: DownloadState.running, progress: 42, etaSeconds: 12, title: 'Funny'));
    await tester.pump();
    expect(find.text('Funny'), findsOneWidget);
    expect(find.text('Downloading 42% · ~12 s left'), findsOneWidget);
    expect(find.text('Cancel'), findsOneWidget);

    fake.controller.add(const DownloadEvent(taskId: 't1', state: DownloadState.processing));
    await tester.pump();
    expect(find.text('Processing…'), findsOneWidget);

    fake.controller.add(const DownloadEvent(taskId: 't1', state: DownloadState.done, filePath: '/d/f.mp4', mimeType: 'video/mp4'));
    await tester.pump();
    await tester.pump();
    expect(fake.calls, containsAllInOrder(['share:/d/f.mp4:video/mp4', 'finish']));
    expect(store.loadHistory().single.path, '/d/f.mp4');
    expect(store.loadHistory().single.title, 'Funny');
  });

  testWidgets('error shows friendly text, details, retry', (tester) async {
    final (fake, _) = await setup(tester, 'https://youtu.be/abc');
    fake.controller.add(const DownloadEvent(taskId: 't1', state: DownloadState.error, errorCode: 'private', errorMessage: 'ERROR: raw yt-dlp line'));
    await tester.pump();
    expect(find.textContaining('private'), findsOneWidget);
    expect(find.text('Retry'), findsOneWidget);
    expect(find.text('Close'), findsOneWidget);
    expect(find.text('ERROR: raw yt-dlp line'), findsNothing);
    await tester.tap(find.text('Details'));
    await tester.pump();
    expect(find.text('ERROR: raw yt-dlp line'), findsOneWidget);

    await tester.tap(find.text('Retry'));
    await tester.pump(const Duration(milliseconds: 50));
    await tester.pump(const Duration(milliseconds: 50));
    expect(fake.calls.where((c) => c == 'start'), hasLength(2));
    expect(find.text('Cancel'), findsOneWidget);
  });

  testWidgets('no URL shows message and Close', (tester) async {
    final (fake, _) = await setup(tester, 'no link here');
    expect(find.textContaining("couldn't find a link"), findsOneWidget);
    expect(fake.calls, isNot(contains('start')));
    await tester.tap(find.text('Close'));
    expect(fake.calls, contains('finish'));
  });

  testWidgets('tapping outside a running download does nothing; cancel cancels', (tester) async {
    final (fake, _) = await setup(tester, 'https://youtu.be/abc');
    await tester.tapAt(const Offset(5, 5));
    await tester.pump();
    expect(fake.calls, isNot(contains('finish')));
    await tester.tap(find.text('Cancel'));
    await tester.pump();
    expect(fake.calls, contains('cancel'));
    fake.controller.add(const DownloadEvent(taskId: 't1', state: DownloadState.cancelled));
    await tester.pump();
    await tester.pump();
    expect(fake.calls, contains('finish'));
    await tester.pump(const Duration(seconds: 3));
  });
}
