import 'package:flutter_test/flutter_test.dart';
import 'package:grabbit/downloader.dart';
import 'package:grabbit/models.dart';
import 'package:grabbit/share_dialog.dart';

import 'fakes.dart';

const _queued = DownloadEvent(taskId: 'n1', state: DownloadState.queued);

/// A pop-up whose link the native side is already downloading as task "n1".
ShareTask nativeTask(String url, {DownloadEvent event = _queued}) =>
    ShareTask(url: url, taskId: event.taskId, event: event);

Future<FakeDownloader> setup(
  WidgetTester tester,
  ShareTask? task, {
  AppSettings settings = const AppSettings(),
}) async {
  final fake = FakeDownloader()..shareTask = task;
  await tester.pumpWidget(ShareApp(downloader: fake, loadSettings: () async => settings));
  await tester.pump();
  await tester.pump();
  return fake;
}

void main() {
  testWidgets('attaches to the native download: progress -> done shares the file and finishes', (tester) async {
    final fake = await setup(tester, nativeTask('https://vm.tiktok.com/ZM1/'));
    expect(fake.calls, isNot(contains('start')), reason: 'the native side already started it');
    expect(find.text('Starting…'), findsOneWidget);

    // Another download's events don't belong in this pop-up.
    fake.controller.add(const DownloadEvent(taskId: 'other', state: DownloadState.running, progress: 99, title: 'Other'));
    await tester.pump();
    expect(find.text('Other'), findsNothing);

    fake.controller.add(const DownloadEvent(taskId: 'n1', state: DownloadState.running, progress: 42, etaSeconds: 12, title: 'Funny'));
    await tester.pump();
    expect(find.text('Funny'), findsOneWidget);
    expect(find.text('Downloading 42% · ~12 s left'), findsOneWidget);
    expect(find.text('Cancel'), findsOneWidget);

    fake.controller.add(const DownloadEvent(taskId: 'n1', state: DownloadState.processing));
    await tester.pump();
    expect(find.text('Processing…'), findsOneWidget);

    fake.controller.add(const DownloadEvent(taskId: 'n1', state: DownloadState.done, filePath: '/d/f.mp4', mimeType: 'video/mp4'));
    await tester.pump();
    await tester.pump();
    expect(fake.calls, containsAllInOrder(['share:/d/f.mp4:video/mp4', 'finish']));
    expect(fake.calls, isNot(contains('start')));
    expect(fake.calls.where((c) => c.startsWith('toast')), isEmpty);
  });

  testWidgets('a download that ended before Flutter was up is shared right away', (tester) async {
    final fake = await setup(
      tester,
      nativeTask(
        'https://youtu.be/abc',
        event: const DownloadEvent(taskId: 'n1', state: DownloadState.done, title: 'Quick', filePath: '/d/q.mp4', mimeType: 'video/mp4'),
      ),
    );
    expect(fake.calls, containsAllInOrder(['share:/d/q.mp4:video/mp4', 'finish']));
    expect(fake.calls, isNot(contains('start')));
  });

  testWidgets('events that arrive while asking for the task are not lost', (tester) async {
    final fake = FakeDownloader()..shareTask = nativeTask('https://youtu.be/abc');
    await tester.pumpWidget(ShareApp(downloader: fake, loadSettings: () async => const AppSettings()));
    // Before getShareTask has answered.
    fake.controller.add(const DownloadEvent(taskId: 'n1', state: DownloadState.running, progress: 10, title: 'Early'));
    await tester.pump();
    await tester.pump();
    expect(find.text('Early'), findsOneWidget);
  });

  testWidgets('result already in a notification: no share sheet, just close', (tester) async {
    final fake = await setup(tester, nativeTask('https://youtu.be/abc'));
    fake.controller.add(const DownloadEvent(taskId: 'n1', state: DownloadState.done, filePath: '/d/f.mp4', mimeType: 'video/mp4', notified: true));
    await tester.pump();
    await tester.pump();
    expect(fake.calls.where((c) => c.startsWith('share')), isEmpty);
    expect(fake.calls, contains('finish'));
  });

  testWidgets('a failed gallery copy is mentioned without holding up the share sheet', (tester) async {
    final fake = await setup(tester, nativeTask('https://youtu.be/abc'));
    fake.controller.add(const DownloadEvent(
      taskId: 'n1',
      state: DownloadState.done,
      filePath: '/d/f.mp4',
      mimeType: 'video/mp4',
      copyError: 'permission_denied',
    ));
    await tester.pump();
    await tester.pump();
    expect(
      fake.calls,
      containsAllInOrder(["toast:Couldn't save a copy to your gallery.", 'share:/d/f.mp4:video/mp4', 'finish']),
    );
  });

  testWidgets('error shows friendly text and details; Retry starts a download from Dart', (tester) async {
    final fake = await setup(
      tester,
      nativeTask('https://youtu.be/abc'),
      settings: const AppSettings(format: VideoFormat.webm, quality: Quality.max, keepCopy: true),
    );
    fake.controller.add(const DownloadEvent(taskId: 'n1', state: DownloadState.error, errorCode: 'unavailable', errorMessage: 'ERROR: raw yt-dlp line'));
    await tester.pump();
    expect(find.textContaining("isn't available anymore"), findsOneWidget);
    expect(find.text('Retry'), findsOneWidget);
    expect(find.text('Close'), findsOneWidget);
    expect(find.text('ERROR: raw yt-dlp line'), findsNothing);
    await tester.tap(find.text('Details'));
    await tester.pump();
    expect(find.text('ERROR: raw yt-dlp line'), findsOneWidget);
    expect(fake.calls, isNot(contains('start')));

    await tester.tap(find.text('Retry'));
    await tester.pump(const Duration(milliseconds: 50));
    await tester.pump(const Duration(milliseconds: 50));
    expect(fake.calls.where((c) => c == 'start'), hasLength(1));
    expect(fake.lastStart, {'url': 'https://youtu.be/abc', 'format': 'webm', 'quality': 'max', 'keepCopy': true});
    expect(find.text('Cancel'), findsOneWidget);

    // The retried download is task "t1" now.
    fake.controller.add(const DownloadEvent(taskId: 't1', state: DownloadState.done, filePath: '/d/r.webm', mimeType: 'video/webm'));
    await tester.pump();
    await tester.pump();
    expect(fake.calls, containsAllInOrder(['share:/d/r.webm:video/webm', 'finish']));
  });

  testWidgets('out of storage has its own message', (tester) async {
    final fake = await setup(tester, nativeTask('https://youtu.be/abc'));
    fake.controller.add(const DownloadEvent(taskId: 'n1', state: DownloadState.error, errorCode: 'storage'));
    await tester.pump();
    expect(find.text('Your phone is out of storage space.'), findsOneWidget);
  });

  testWidgets('no URL shows message and Close', (tester) async {
    final fake = await setup(tester, const ShareTask());
    expect(find.textContaining("couldn't find a link"), findsOneWidget);
    expect(fake.calls, isNot(contains('start')));
    await tester.tap(find.text('Close'));
    expect(fake.calls, contains('finish'));
  });

  testWidgets('not a share launch shows the no-link message too', (tester) async {
    await setup(tester, null);
    expect(find.textContaining("couldn't find a link"), findsOneWidget);
  });

  testWidgets('without a native task Dart starts the download itself', (tester) async {
    final fake = await setup(tester, const ShareTask(url: 'https://vm.tiktok.com/ZM1/'));
    expect(fake.calls.where((c) => c == 'start'), hasLength(1));
    expect(fake.lastStart!['url'], 'https://vm.tiktok.com/ZM1/');
    expect(fake.lastStart!['format'], 'mp4');
  });

  testWidgets('a second share takes the pop-up over; the first result is left to the native side', (tester) async {
    final fake = await setup(tester, nativeTask('https://youtu.be/first'));
    fake.controller.add(const DownloadEvent(taskId: 'n1', state: DownloadState.running, progress: 30, title: 'First'));
    await tester.pump();
    expect(find.text('First'), findsOneWidget);

    fake.shareTask = const ShareTask(
      url: 'https://youtu.be/second',
      taskId: 'n2',
      event: DownloadEvent(taskId: 'n2', state: DownloadState.queued),
    );
    fake.shareChanged!();
    await tester.pump();
    await tester.pump();
    expect(find.text('First'), findsNothing);
    expect(find.text('Starting…'), findsOneWidget);

    // The first download ends: History and a notification, natively. Not this pop-up's business.
    fake.controller.add(const DownloadEvent(taskId: 'n1', state: DownloadState.done, filePath: '/d/1.mp4', mimeType: 'video/mp4', notified: true));
    await tester.pump();
    await tester.pump();
    expect(fake.calls.where((c) => c.startsWith('share')), isEmpty);
    expect(fake.calls, isNot(contains('finish')));

    fake.controller.add(const DownloadEvent(taskId: 'n2', state: DownloadState.running, progress: 5, title: 'Second'));
    await tester.pump();
    expect(find.text('Second'), findsOneWidget);
    fake.controller.add(const DownloadEvent(taskId: 'n2', state: DownloadState.done, filePath: '/d/2.mp4', mimeType: 'video/mp4'));
    await tester.pump();
    await tester.pump();
    expect(fake.calls.where((c) => c.startsWith('share')), ['share:/d/2.mp4:video/mp4']);
    expect(fake.calls, contains('finish'));
    expect(fake.calls, isNot(contains('start')));
  });

  testWidgets('a second share without a link replaces the progress with the message', (tester) async {
    final fake = await setup(tester, nativeTask('https://youtu.be/first'));
    fake.shareTask = const ShareTask();
    fake.shareChanged!();
    await tester.pump();
    await tester.pump();
    expect(find.textContaining("couldn't find a link"), findsOneWidget);
    fake.controller.add(const DownloadEvent(taskId: 'n1', state: DownloadState.done, filePath: '/d/1.mp4', mimeType: 'video/mp4', notified: true));
    await tester.pump();
    expect(fake.calls.where((c) => c.startsWith('share')), isEmpty);
  });

  testWidgets('tapping outside a running download does nothing; cancel cancels the native task', (tester) async {
    final fake = await setup(tester, nativeTask('https://youtu.be/abc'));
    await tester.tapAt(const Offset(5, 5));
    await tester.pump();
    expect(fake.calls, isNot(contains('finish')));
    await tester.tap(find.text('Cancel'));
    await tester.pump();
    expect(fake.calls, contains('cancel:n1'));
    fake.controller.add(const DownloadEvent(taskId: 'n1', state: DownloadState.cancelled));
    await tester.pump();
    await tester.pump();
    expect(fake.calls, contains('finish'));
    await tester.pump(const Duration(seconds: 3));
  });
}
