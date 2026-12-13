import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:grabbit/app_state.dart';
import 'package:grabbit/downloader.dart';
import 'package:grabbit/home.dart';
import 'package:grabbit/share_dialog.dart';
import 'package:grabbit/models.dart';
import 'package:grabbit/store.dart';
import 'package:grabbit/update_service.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'fakes.dart';
import 'helpers.dart';

void main() {
  test('events carry the link, the job and whether they wait', () {
    final e = DownloadEvent.fromMap(
        {'taskId': 'a', 'state': 'queued', 'url': 'https://youtu.be/x', 'job': 'download', 'waiting': true});
    expect(e.url, 'https://youtu.be/x');
    expect(e.isDownload, isTrue);
    expect(e.waiting, isTrue);
    final old = DownloadEvent.fromMap({'taskId': 'b', 'state': 'converting'});
    expect(old.isDownload, isTrue, reason: 'older events are downloads');
    expect(old.state, DownloadState.converting);
    expect(DownloadEvent.fromMap({'taskId': 'c', 'state': 'done', 'job': 'smallCopy'}).isDownload, isFalse);
  });

  group('Grab page', () {
    Future<(FakeDownloader, AppState)> pumpApp(WidgetTester tester) async {
      SharedPreferences.setMockInitialValues({});
      final d = FakeDownloader();
      final state = AppState(d, Store(await SharedPreferences.getInstance()),
          info: FakeInfoSource(), previews: FakeFramePreview.new, clipboard: FakeClipboard());
      await tester.pumpWidget(GrabbitApp(state: state, updates: const UpdateService.disabled()));
      await tester.pumpAndSettle();
      return (d, state);
    }

    final queue = find.byKey(const Key('queue-list'));

    testWidgets('grabbing while one runs queues the next; the earlier one moves to the list', (tester) async {
      final (d, _) = await pumpApp(tester);
      await tester.enterText(find.byType(TextField), 'https://youtu.be/first');
      await tapGrab(tester);
      d.controller.add(const DownloadEvent(
          taskId: 't1', state: DownloadState.running, progress: 30, title: 'First', url: 'https://youtu.be/first'));
      await tester.pump();
      expect(queue, findsNothing, reason: 'the one shown above is not listed again');

      // The field and the button stay usable.
      await tester.scrollUntilVisible(find.byType(TextField), -200, scrollable: grabList());
      await tester.enterText(find.byType(TextField), 'https://youtu.be/second');
      await tapGrab(tester);
      expect(d.calls.where((c) => c == 'start').length, 2);
      expect(d.lastStart?['url'], 'https://youtu.be/second');
      d.controller.add(const DownloadEvent(taskId: 't2', state: DownloadState.queued, url: 'https://youtu.be/second'));
      d.controller.add(const DownloadEvent(
          taskId: 't1', state: DownloadState.running, progress: 55, title: 'First', url: 'https://youtu.be/first'));
      await tester.pump();
      await showOnGrabPage(tester, queue);
      expect(find.descendant(of: queue, matching: find.text('First')), findsOneWidget);
      expect(find.descendant(of: queue, matching: find.text('Downloading 55%')), findsOneWidget);

      // Cancel from the list.
      await tester.tap(find.descendant(of: find.byKey(const Key('queue-t1')), matching: find.byTooltip('Cancel')));
      await tester.pump();
      expect(d.calls, contains('cancel:t1'));
      d.controller.add(const DownloadEvent(taskId: 't1', state: DownloadState.cancelled, errorCode: 'cancelled'));
      await tester.pump();
      expect(queue, findsNothing);
    });

    testWidgets('downloads from elsewhere (share pop-up, restored) show up with "Waiting"', (tester) async {
      final (d, state) = await pumpApp(tester);
      d.controller
        ..add(const DownloadEvent(taskId: 'a', state: DownloadState.running, progress: 10, url: 'https://youtu.be/a'))
        ..add(const DownloadEvent(taskId: 'b', state: DownloadState.fetching, url: 'https://www.tiktok.com/@x/video/1'))
        ..add(const DownloadEvent(taskId: 'c', state: DownloadState.queued, url: 'https://youtu.be/c', waiting: true))
        // A smaller copy is not a download.
        ..add(const DownloadEvent(taskId: 's', state: DownloadState.converting, job: 'smallCopy'));
      await tester.pump();
      expect(state.activeDownloads.map((e) => e.taskId), ['a', 'b', 'c']);
      await showOnGrabPage(tester, queue);
      expect(find.text('Also in progress (3)'), findsOneWidget);
      expect(find.textContaining('downloads 2 at a time'), findsOneWidget);
      expect(find.text('Waiting'), findsOneWidget);
      expect(find.text('Getting video info…'), findsOneWidget);

      // Titles stick once known; finished ones leave the list.
      d.controller
        ..add(const DownloadEvent(taskId: 'a', state: DownloadState.running, progress: 20, title: 'Alpha', url: 'https://youtu.be/a'))
        ..add(const DownloadEvent(taskId: 'a', state: DownloadState.processing, url: 'https://youtu.be/a'))
        ..add(const DownloadEvent(taskId: 'b', state: DownloadState.done, filePath: '/d/b.mp4'))
        ..add(const DownloadEvent(taskId: 'c', state: DownloadState.error, errorCode: 'unknown'));
      await tester.pump();
      expect(state.activeDownloads.single.title, 'Alpha');
      expect(find.text('Also in progress'), findsOneWidget);
    });
  });

  group('share pop-up', () {
    testWidgets('a queued download says it waits and can be closed', (tester) async {
      final fake = FakeDownloader()
        ..shareTask = const ShareTask(
          url: 'https://youtu.be/abc',
          taskId: 'n1',
          event: DownloadEvent(taskId: 'n1', state: DownloadState.queued, waiting: true),
        );
      await tester.pumpWidget(ShareApp(downloader: fake, loadSettings: () async => const AppSettings()));
      await tester.pump();
      await tester.pump();
      expect(find.text('Waiting for other downloads to finish…'), findsOneWidget);
      expect(find.byKey(const Key('share-queued')), findsOneWidget);
      await tester.tap(find.text('Close'));
      await tester.pump();
      expect(fake.calls, contains('finish'));
      expect(fake.calls, isNot(contains('cancel:n1')), reason: 'closing keeps the download');

      // Its turn comes: the note goes away.
      fake.controller.add(const DownloadEvent(taskId: 'n1', state: DownloadState.running, progress: 5));
      await tester.pump();
      expect(find.byKey(const Key('share-queued')), findsNothing);
      expect(find.text('Close'), findsNothing);
    });

    testWidgets('queued with a free slot is just "Starting…"', (tester) async {
      final fake = FakeDownloader()
        ..shareTask = const ShareTask(
          url: 'https://youtu.be/abc',
          taskId: 'n1',
          event: DownloadEvent(taskId: 'n1', state: DownloadState.queued),
        );
      await tester.pumpWidget(ShareApp(downloader: fake, loadSettings: () async => const AppSettings()));
      await tester.pump();
      await tester.pump();
      expect(find.text('Starting…'), findsOneWidget);
      expect(find.byKey(const Key('share-queued')), findsNothing);
    });
  });
}
