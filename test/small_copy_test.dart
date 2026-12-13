import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:grabbit/app_state.dart';
import 'package:grabbit/downloader.dart';
import 'package:grabbit/home.dart';
import 'package:grabbit/models.dart';
import 'package:grabbit/store.dart';
import 'package:grabbit/update_service.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'fakes.dart';
import 'helpers.dart';

void main() {
  final video = HistoryEntry(
    title: 'Clip',
    url: 'https://youtu.be/abc123',
    path: '/d/t1/Clip_abc.mp4',
    mimeType: 'video/mp4',
    format: 'mp4',
    date: DateTime(2026, 12, 13),
  );
  final pictures = HistoryEntry(
    title: 'Lake day',
    url: 'https://www.instagram.com/p/X1/',
    path: '/d/t2/a_1.jpg',
    mimeType: 'image/jpeg',
    format: 'jpg',
    date: DateTime(2026, 12, 13),
    files: const [HistoryFile('/d/t2/a_1.jpg', 'image/jpeg'), HistoryFile('/d/t2/a_2.jpg', 'image/jpeg')],
  );

  Future<FakeDownloader> pumpApp(WidgetTester tester, {Map<String, String?>? request}) async {
    SharedPreferences.setMockInitialValues({});
    final d = FakeDownloader()
      ..history = HistoryEntry.encodeList([video, pictures])
      ..smallCopyRequest = request;
    final state = AppState(d, Store(await SharedPreferences.getInstance()),
        info: FakeInfoSource(), previews: FakeFramePreview.new, clipboard: FakeClipboard());
    await tester.pumpWidget(GrabbitApp(state: state, updates: const UpdateService.disabled()));
    if (request == null) {
      await tester.pumpAndSettle();
    } else {
      // The dialog's progress bar never settles.
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 500));
    }
    return d;
  }

  Future<void> openFromHistory(WidgetTester tester) async {
    await tester.tap(find.text('History'));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(Key('history-more-${video.path}')));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Share a smaller copy'));
    await tester.pump();
  }

  final dialog = find.byKey(const Key('small-copy-dialog'));

  testWidgets('History: a video offers a smaller copy, a picture post does not', (tester) async {
    await pumpApp(tester);
    await tester.tap(find.text('History'));
    await tester.pumpAndSettle();
    expect(find.byKey(Key('history-more-${video.path}')), findsOneWidget);
    expect(find.byKey(Key('history-more-${pictures.path}')), findsNothing);
  });

  testWidgets('progress, then the share sheet with the copy; the dialog closes', (tester) async {
    final d = await pumpApp(tester);
    await openFromHistory(tester);
    expect(d.calls, contains('smallCopy:${video.path}'));
    expect(dialog, findsOneWidget);
    expect(find.text('Making a copy for messaging…'), findsOneWidget);

    d.controller.add(const DownloadEvent(taskId: 's1', state: DownloadState.converting, progress: 42));
    await tester.pump();
    expect(find.text('Making a copy for messaging… 42 %'), findsOneWidget);

    // Another task's events are ignored.
    d.controller.add(const DownloadEvent(taskId: 'other', state: DownloadState.done, filePath: '/x.mp4'));
    await tester.pump();
    expect(dialog, findsOneWidget);

    d.controller.add(const DownloadEvent(
        taskId: 's1', state: DownloadState.done, filePath: '/d/t1/Clip_abc_small.mp4', mimeType: 'video/mp4'));
    await tester.pumpAndSettle();
    expect(d.calls, contains('share:/d/t1/Clip_abc_small.mp4:video/mp4'));
    expect(dialog, findsNothing);
  });

  testWidgets('a re-download shows its steps and says when a long video stays over 100 MB', (tester) async {
    final d = await pumpApp(tester);
    await openFromHistory(tester);
    d.controller.add(const DownloadEvent(taskId: 's1', state: DownloadState.fetching, job: 'smallCopy'));
    await tester.pump();
    expect(find.text('Finding a smaller version…'), findsOneWidget);
    expect(find.byKey(const Key('small-copy-over')), findsNothing);

    d.controller.add(const DownloadEvent(
        taskId: 's1', state: DownloadState.running, progress: 10, job: 'smallCopy', overTarget: true, expectedBytes: 156000000));
    await tester.pump();
    expect(find.text('Downloading a smaller version… 10 %'), findsOneWidget);
    expect(find.text('This video is too long for 100 MB: the copy will be about 156 MB (360p).'), findsOneWidget);

    d.controller.add(const DownloadEvent(
        taskId: 's1', state: DownloadState.done, filePath: '/d/t1/Clip_abc_small.mp4', mimeType: 'video/mp4',
        overTarget: true, expectedBytes: 156000000));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 500));
    expect(d.calls, contains('share:/d/t1/Clip_abc_small.mp4:video/mp4'));
    expect(dialog, findsNothing);
    // The note stays visible after the dialog closed.
    expect(find.text('This video is too long for 100 MB: the copy will be about 156 MB (360p).'), findsOneWidget);
  });

  test('the over-target event fields are read from the native map', () {
    final e = DownloadEvent.fromMap({'taskId': 'x', 'state': 'running', 'overTarget': true, 'expectedBytes': 5});
    expect(e.overTarget, isTrue);
    expect(e.expectedBytes, 5);
    final old = DownloadEvent.fromMap({'taskId': 'x', 'state': 'running'});
    expect(old.overTarget, isFalse);
  });

  testWidgets('Cancel cancels the task; no share', (tester) async {
    final d = await pumpApp(tester);
    await openFromHistory(tester);
    await tester.tap(find.text('Cancel'));
    await tester.pump();
    expect(d.calls, contains('cancel:s1'));
    d.controller.add(const DownloadEvent(taskId: 's1', state: DownloadState.cancelled, errorCode: 'cancelled'));
    await tester.pumpAndSettle();
    expect(dialog, findsNothing);
    expect(d.calls.where((c) => c.startsWith('share:')), isEmpty);
  });

  testWidgets('a failure is explained; a notified result is not shared again', (tester) async {
    final d = await pumpApp(tester);
    await openFromHistory(tester);
    d.controller.add(const DownloadEvent(taskId: 's1', state: DownloadState.error, errorCode: 'export_failed'));
    await tester.pump();
    expect(find.text("This phone couldn't make a smaller copy of this video."), findsOneWidget);
    await tester.tap(find.text('Close'));
    await tester.pumpAndSettle();

    await openFromHistory(tester);
    d.controller.add(const DownloadEvent(
        taskId: 's1', state: DownloadState.done, filePath: '/d/s.mp4', mimeType: 'video/mp4', notified: true));
    await tester.pumpAndSettle();
    expect(dialog, findsNothing);
    expect(d.calls.where((c) => c.startsWith('share:')), isEmpty);
  });

  testWidgets('"Share smaller" from a notification opens the dialog (at start and while open)', (tester) async {
    final d = await pumpApp(tester, request: {'path': video.path, 'title': 'Clip'});
    expect(dialog, findsOneWidget);
    expect(d.calls, contains('smallCopy:${video.path}'));
    d.controller.add(const DownloadEvent(taskId: 's1', state: DownloadState.cancelled));
    await tester.pumpAndSettle();
    expect(dialog, findsNothing);

    d.smallCopyRequest = {'path': '/d/t3/Other.mp4', 'title': null};
    d.smallCopyRequested!();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 500));
    expect(dialog, findsOneWidget);
    expect(d.calls, contains('smallCopy:/d/t3/Other.mp4'));
  });

  testWidgets('Grab page: a finished video offers "Share smaller"', (tester) async {
    final d = await pumpApp(tester);
    await tester.enterText(find.byType(TextField), 'https://youtu.be/abc123');
    await tapGrab(tester);
    d.controller.add(DownloadEvent(
        taskId: 't1', state: DownloadState.done, title: 'Clip', filePath: video.path, mimeType: 'video/mp4'));
    await tester.pumpAndSettle();
    final button = find.byKey(const Key('grab-small-copy'));
    await showOnGrabPage(tester, button);
    await tester.tap(button);
    await tester.pump();
    expect(d.calls, contains('smallCopy:${video.path}'));
    expect(dialog, findsOneWidget);
  });
}
