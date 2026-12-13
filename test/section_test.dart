import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:grabbit/app_state.dart';
import 'package:grabbit/clip.dart';
import 'package:grabbit/clip_picker.dart';
import 'package:grabbit/download_flow.dart';
import 'package:grabbit/downloader.dart';
import 'package:grabbit/home.dart';
import 'package:grabbit/models.dart';
import 'package:grabbit/store.dart';
import 'package:grabbit/update_service.dart';
import 'package:grabbit/video_info.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'fakes.dart';
import 'helpers.dart';

const url = 'https://youtu.be/abc123';
const twoMinutes = VideoInfo(url: url, title: 'Cat video', durationMs: 125000, previewUrl: 'https://cdn/18');

void main() {
  group('clip logic', () {
    test('formatClock', () {
      expect(formatClock(0), '0:00');
      expect(formatClock(5400), '0:05');
      expect(formatClock(70000), '1:10');
      expect(formatClock(3723000), '1:02:03');
      expect(formatClock(-5), '0:00');
    });

    test('label and validity', () {
      expect(const ClipRange(42000, 70000).label, '0:42–1:10');
      expect(const ClipRange(0, 1000).isValid, isTrue);
      expect(const ClipRange(0, 999).isValid, isFalse);
      expect(const ClipRange(-1, 5000).isValid, isFalse);
    });

    test('adjustClip rounds to seconds and keeps the minimum length', () {
      const old = ClipRange(0, 125000);
      expect(adjustClip(old: old, startMs: 42400, endMs: 125000, durationMs: 125000), const ClipRange(42000, 125000));
      // Start dragged onto the end: the start stops a second before it.
      expect(adjustClip(old: const ClipRange(10000, 20000), startMs: 19800, endMs: 20000, durationMs: 125000),
          const ClipRange(19000, 20000));
      // End dragged onto the start: the end stays a second after it.
      expect(adjustClip(old: const ClipRange(10000, 20000), startMs: 10000, endMs: 10200, durationMs: 125000),
          const ClipRange(10000, 11000));
      // At the edges the other handle is pushed.
      expect(adjustClip(old: const ClipRange(0, 3000), startMs: 0, endMs: 300, durationMs: 125000),
          const ClipRange(0, 1000));
      expect(adjustClip(old: const ClipRange(120000, 125000), startMs: 124900, endMs: 125000, durationMs: 125000),
          const ClipRange(124000, 125000));
      // The very end is kept exactly, even when the duration is not whole seconds.
      expect(adjustClip(old: const ClipRange(0, 1000), startMs: 0, endMs: 125400, durationMs: 125400),
          const ClipRange(0, 125400));
    });

    test('movedHandle', () {
      expect(movedHandle(const ClipRange(0, 10000), 3000, 10000), ClipHandle.start);
      expect(movedHandle(const ClipRange(0, 10000), 0, 8000), ClipHandle.end);
    });

    test('VideoInfo from the channel map', () {
      final i = VideoInfo.fromMap(url, {
        'title': 'T',
        'durationMs': 125400,
        'thumbnailUrl': 'https://img',
        'previewUrl': 'https://cdn',
        'previewHeaders': {'User-Agent': 'UA'},
        'previewIsHls': true,
        'isLive': false,
      });
      expect(i.durationMs, 125400);
      expect(i.previewHeaders, {'User-Agent': 'UA'});
      expect(i.previewIsHls, isTrue);
      expect(i.canSection, isTrue);
      expect(i.noSectionReason, isNull);
    });

    test('no section without a known length', () {
      expect(const VideoInfo(url: url, isLive: true).canSection, isFalse);
      expect(const VideoInfo(url: url, isLive: true).noSectionReason, contains('Live'));
      expect(const VideoInfo(url: url).noSectionReason, contains('unknown'));
      expect(const VideoInfo(url: url, durationMs: 1500).noSectionReason, contains('too short'));
    });

    test('history entries keep the section', () {
      final e = HistoryEntry(
        title: 'T',
        url: url,
        path: '/d/x.mp4',
        mimeType: 'video/mp4',
        format: 'mp4',
        date: DateTime(2026, 12, 13),
        clip: const ClipRange(42000, 70000),
      );
      final back = HistoryEntry.decodeList(HistoryEntry.encodeList([e])).single;
      expect(back.clip, const ClipRange(42000, 70000));
      // Entries written by the native side without a section.
      final plain = HistoryEntry.decodeList('[{"title":"a","path":"/p","date":"2026-12-13T10:00:00.000"}]').single;
      expect(plain.clip, isNull);
    });

    test('the flow sends the section and reports cutting', () async {
      final d = FakeDownloader();
      final flow = DownloadFlow(d);
      final done = flow.start(url, const AppSettings(format: VideoFormat.webm), clip: const ClipRange(42000, 70000));
      await Future<void>.delayed(Duration.zero);
      expect(d.lastStart?['clipStartMs'], 42000);
      expect(d.lastStart?['clipEndMs'], 70000);
      d.controller.add(const DownloadEvent(taskId: 't1', state: DownloadState.running, progress: -1));
      await Future<void>.delayed(Duration.zero);
      expect(flow.statusText, 'Downloading section…');
      d.controller.add(const DownloadEvent(taskId: 't1', state: DownloadState.running, progress: 30, etaSeconds: 12));
      await Future<void>.delayed(Duration.zero);
      expect(flow.statusText, 'Downloading section 30% · ~12 s left');
      d.controller.add(const DownloadEvent(taskId: 't1', state: DownloadState.clipping, progress: 0));
      await Future<void>.delayed(Duration.zero);
      expect(flow.statusText, 'Cutting…');
      d.controller.add(const DownloadEvent(taskId: 't1', state: DownloadState.clipping, progress: 41.6));
      await Future<void>.delayed(Duration.zero);
      expect(flow.statusText, 'Cutting… 42%');
      d.controller.add(const DownloadEvent(
          taskId: 't1', state: DownloadState.done, filePath: '/d/x_0m42s-1m10s.mp4', mimeType: 'video/mp4'));
      final r = await done;
      expect(r?.clip, const ClipRange(42000, 70000));
      expect(r?.format, 'mp4', reason: 'WebM sections are written as MP4');
      flow.dispose();
    });

    test('clip_failed has its own message', () {
      expect(friendlyError('clip_failed'), contains("couldn't cut the section"));
    });
  });

  group('Grab page', () {
    late FakeDownloader d;
    late FakeInfoSource info;
    late List<FakeFramePreview> previews;

    Future<void> pump(WidgetTester tester, {bool previewWorks = true, Map<String, Object> prefs = const {}}) async {
      SharedPreferences.setMockInitialValues(prefs);
      d = FakeDownloader();
      info = FakeInfoSource()..infos[url] = twoMinutes;
      previews = [];
      final state = AppState(
        d,
        Store(await SharedPreferences.getInstance()),
        info: info,
        previews: (i) {
          final p = FakeFramePreview(i, works: previewWorks);
          previews.add(p);
          return p;
        },
      );
      await tester.pumpWidget(GrabbitApp(state: state, updates: const UpdateService.disabled()));
      await tester.pumpAndSettle();
    }

    Future<void> enterLink(WidgetTester tester, String text) async {
      await tester.scrollUntilVisible(find.byType(TextField), -120, scrollable: grabList());
      await tester.enterText(find.byType(TextField), text);
      await tester.pump();
      await tester.pump(infoDebounce);
      await tester.pumpAndSettle();
    }

    ButtonSegment<bool> sectionSegment(WidgetTester tester) =>
        tester.widget<SegmentedButton<bool>>(find.byKey(const Key('grab-part'))).segments.last;

    Future<void> chooseSection(WidgetTester tester) async {
      await showOnGrabPage(tester, find.text('Section'));
      await tester.tap(find.text('Section'));
      await tester.pumpAndSettle();
    }

    Future<void> grab(WidgetTester tester) => tapGrab(tester);

    testWidgets('Section is off until the video details are there', (tester) async {
      await pump(tester);
      expect(sectionSegment(tester).enabled, isFalse);
      expect(find.text('Paste a link to cut a section.'), findsOneWidget);

      info.gate = Completer<void>();
      await tester.enterText(find.byType(TextField), 'look $url');
      await tester.pump(infoDebounce);
      expect(find.byKey(const Key('grab-info-loading')), findsOneWidget);
      expect(sectionSegment(tester).enabled, isFalse);

      info.gate!.complete();
      await tester.pumpAndSettle();
      expect(info.asked, [url]);
      expect(find.text('Cat video'), findsOneWidget);
      expect(find.text('2:05'), findsOneWidget);
      expect(sectionSegment(tester).enabled, isTrue);
    });

    testWidgets('typing does not ask for info on every key', (tester) async {
      await pump(tester);
      await tester.enterText(find.byType(TextField), 'https://youtu.be/a');
      await tester.pump(const Duration(milliseconds: 100));
      await tester.enterText(find.byType(TextField), url);
      await tester.pump(infoDebounce);
      await tester.pumpAndSettle();
      expect(info.asked, [url]);
    });

    testWidgets('full video is the default and sends no section', (tester) async {
      await pump(tester);
      await enterLink(tester, url);
      await grab(tester);
      expect(d.lastStart, {'url': url, 'format': 'mp4', 'quality': 'best', 'keepCopy': false});
    });

    testWidgets('a section is sent with the grab and shown on the result', (tester) async {
      await pump(tester);
      await enterLink(tester, url);
      await chooseSection(tester);
      expect(find.byType(ClipPicker), findsOneWidget);
      expect(find.byKey(const Key('clip-start')), findsOneWidget);
      expect(tester.widget<Text>(find.byKey(const Key('clip-end'))).data, '2:05');

      // Drag the start handle (at the left end) a third of the way.
      final slider = find.byKey(const Key('clip-slider'));
      await showOnGrabPage(tester, slider);
      final box = tester.getRect(slider);
      final left = Offset(box.left + 24, box.center.dy);
      await tester.dragFrom(left, Offset((box.width - 48) / 3, 0));
      await tester.pumpAndSettle();
      final start = tester.widget<Text>(find.byKey(const Key('clip-start'))).data!;
      expect(start, isNot('0:00'));
      expect(tester.widget<Text>(find.byKey(const Key('clip-preview-label'))).data, 'Start $start');

      await grab(tester);
      final s = d.lastStart!;
      expect(s['clipEndMs'], 125000);
      expect(s['clipStartMs'], greaterThan(30000));
      expect((s['clipStartMs'] as int) % 1000, 0);

      d.history = HistoryEntry.encodeList([
        HistoryEntry(
          title: 'Cat video',
          url: url,
          path: '/d/cat_0m42s-2m05s.mp4',
          mimeType: 'video/mp4',
          format: 'mp4',
          date: DateTime(2026, 12, 13),
          clip: ClipRange(s['clipStartMs'] as int, 125000),
        ),
      ]);
      d.controller.add(const DownloadEvent(taskId: 't1', state: DownloadState.clipping, progress: 50));
      await tester.pump();
      expect(find.text('Cutting… 50%'), findsOneWidget);
      d.controller.add(const DownloadEvent(
          taskId: 't1', state: DownloadState.done, filePath: '/d/cat_0m42s-2m05s.mp4', mimeType: 'video/mp4'));
      await tester.pumpAndSettle();
      expect(find.text('Section $start–2:05'), findsOneWidget);

      await tester.tap(find.text('History'));
      await tester.pumpAndSettle();
      expect(find.textContaining('Section $start–2:05'), findsOneWidget);
    });

    testWidgets('the preview follows the dragged handle, debounced', (tester) async {
      await pump(tester);
      await enterLink(tester, url);
      await chooseSection(tester);
      final p = previews.single;
      expect(p.seeks, [Duration.zero], reason: 'opens on the start');
      expect(find.byKey(const Key('fake-frame')), findsOneWidget);

      final slider = find.byKey(const Key('clip-slider'));
      await showOnGrabPage(tester, slider);
      final box = tester.getRect(slider);
      // Drag the end handle (right end) to the left in small steps.
      final gesture = await tester.startGesture(Offset(box.right - 24, box.center.dy));
      for (var i = 0; i < 5; i++) {
        await gesture.moveBy(const Offset(-20, 0));
        await tester.pump(const Duration(milliseconds: 20));
      }
      expect(p.seeks.length, 1, reason: 'no seek while the handle keeps moving');
      await tester.pump(previewDebounce);
      expect(p.seeks.length, 2);
      final end = tester.widget<Text>(find.byKey(const Key('clip-end'))).data!;
      expect(end, isNot('2:05'));
      expect(tester.widget<Text>(find.byKey(const Key('clip-preview-label'))).data, 'End $end');
      expect(p.seeks.last.inMilliseconds, lessThan(125000));
      await gesture.up();
      await tester.pumpAndSettle();

      // Back to full video: the preview player is released.
      await showOnGrabPage(tester, find.text('Full video'));
      await tester.tap(find.text('Full video'));
      await tester.pumpAndSettle();
      expect(p.disposed, isTrue);
      expect(find.byType(ClipPicker), findsNothing);
    });

    testWidgets('the thumbnail stays when the preview cannot load', (tester) async {
      await pump(tester, previewWorks: false);
      info.infos[url] = const VideoInfo(url: url, title: 'Cat video', durationMs: 125000);
      await enterLink(tester, url);
      await chooseSection(tester);
      expect(find.byKey(const Key('fake-frame')), findsNothing);
      expect(find.text("Preview isn't available for this video."), findsOneWidget);
      expect(find.descendant(of: find.byType(ClipPicker), matching: find.byIcon(Icons.movie)), findsOneWidget, reason: 'no thumbnail URL either: placeholder');
    });

    testWidgets('live videos cannot be cut', (tester) async {
      await pump(tester);
      info.infos[url] = const VideoInfo(url: url, title: 'Live now', isLive: true);
      await enterLink(tester, url);
      expect(find.text('Live'), findsOneWidget);
      expect(sectionSegment(tester).enabled, isFalse);
      expect(find.text("Live videos can't be cut into a section."), findsOneWidget);
    });

    testWidgets('failed details still allow a full grab', (tester) async {
      await pump(tester);
      await enterLink(tester, 'https://example.com/unknown');
      expect(find.byKey(const Key('grab-info-failed')), findsOneWidget);
      expect(sectionSegment(tester).enabled, isFalse);
      await grab(tester);
      expect(d.lastStart?['url'], 'https://example.com/unknown');
      expect(d.lastStart?.containsKey('clipStartMs'), isFalse);
    });

    testWidgets('a new link resets the section', (tester) async {
      await pump(tester);
      await enterLink(tester, url);
      await chooseSection(tester);
      expect(find.byType(ClipPicker), findsOneWidget);
      await enterLink(tester, 'https://youtu.be/other');
      expect(find.byType(ClipPicker), findsNothing);
      await grab(tester);
      expect(d.lastStart?.containsKey('clipStartMs'), isFalse);
    });

    testWidgets('WebM sections say they are saved as MP4', (tester) async {
      await pump(tester);
      await enterLink(tester, url);
      await showOnGrabPage(tester, find.text('WebM'));
      await tester.tap(find.text('WebM'));
      await tester.pumpAndSettle();
      expect(find.textContaining('WebM sections are saved as MP4'), findsNothing);
      await chooseSection(tester);
      expect(find.textContaining('WebM sections are saved as MP4'), findsOneWidget);
    });
  });
}
