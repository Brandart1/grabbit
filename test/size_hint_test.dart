import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:grabbit/app_state.dart';
import 'package:grabbit/clip.dart';
import 'package:grabbit/home.dart';
import 'package:grabbit/models.dart';
import 'package:grabbit/size_hint.dart';
import 'package:grabbit/store.dart';
import 'package:grabbit/update_service.dart';
import 'package:grabbit/video_info.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'fakes.dart';
import 'helpers.dart';

const url = 'https://youtu.be/abc123';

/// A one-hour 4K video: ~9 GB at Max, ~1.4 GB at Best (MP4 estimates from getInfo).
const hour4k = VideoInfo(
  url: url,
  title: 'Mountains',
  durationMs: 3600000,
  previewUrl: 'https://cdn/18',
  sizes: {'max': 9000000000, 'best': 1400000000, '1080': 1400000000, '720': 700000000, 'smallest': 60000000},
);

void main() {
  group('sizeHintFor', () {
    const mp4 = AppSettings();
    AppSettings at(Quality q, [VideoFormat f = VideoFormat.mp4]) => mp4.copyWith(quality: q, format: f);

    test('a large grab at Max names both sizes', () {
      final h = sizeHintFor(hour4k, at(Quality.max))!;
      expect(h.bytes, 9000000000);
      expect(h.bestBytes, 1400000000);
      expect(h.message, "About 9 GB at Max — this can take a long time. 'Best' is about 1.4 GB.");
    });

    test('a section is estimated by its share of the video', () {
      // 15 min of the hour: ~2.25 GB at Max, still worth a hint.
      final h = sizeHintFor(hour4k, at(Quality.max), section: const ClipRange(0, 900000))!;
      expect(h.bytes, 2250000000);
      expect(h.bestBytes, 350000000);
      // 5 min: ~750 MB, no hint.
      expect(sizeHintFor(hour4k, at(Quality.max), section: const ClipRange(0, 300000)), isNull);
    });

    test('no hint without a reason', () {
      expect(sizeHintFor(null, at(Quality.max)), isNull);
      expect(sizeHintFor(hour4k, at(Quality.best)), isNull, reason: 'Best is what we would suggest');
      expect(sizeHintFor(hour4k, at(Quality.max, VideoFormat.m4a)), isNull, reason: 'audio');
      expect(sizeHintFor(hour4k, at(Quality.p720)), isNull, reason: 'small enough');
      expect(sizeHintFor(const VideoInfo(url: url, durationMs: 3600000), at(Quality.max)), isNull, reason: 'no sizes');
      // Big, but Best is not notably smaller (a 1080p video: Max = Best).
      const hour1080 = VideoInfo(url: url, durationMs: 3600000, sizes: {'max': 2000000000, 'best': 1600000000});
      expect(sizeHintFor(hour1080, at(Quality.max)), isNull);
    });

    test('formatBytes', () {
      expect(formatBytes(12400000000), '12 GB');
      expect(formatBytes(9000000000), '9 GB');
      expect(formatBytes(1000000000), '1 GB');
      expect(formatBytes(1449000000), '1.4 GB');
      expect(formatBytes(850400000), '850 MB');
      expect(formatBytes(1200), '2 KB');
    });

    test('getInfo sizes are read, odd values dropped', () {
      final i = VideoInfo.fromMap(url, {
        'durationMs': 1000,
        'sizes': {'max': 9000000000, 'best': 1400000000.0, '720': null, 'smallest': 0, 1: 5},
      });
      expect(i.sizes, {'max': 9000000000, 'best': 1400000000});
      expect(i.sizeAt(Quality.best), 1400000000);
      expect(i.sizeAt(Quality.p720), isNull);
      expect(VideoInfo.fromMap(url, const {}).sizes, isEmpty);
    });
  });

  group('Grab page', () {
    late FakeDownloader d;
    late FakeInfoSource info;

    Future<void> pump(WidgetTester tester, {String quality = 'max', VideoInfo video = hour4k}) async {
      SharedPreferences.setMockInitialValues({'flutter.quality': quality});
      d = FakeDownloader();
      info = FakeInfoSource()..infos[url] = video;
      final state = AppState(
        d,
        Store(await SharedPreferences.getInstance()),
        info: info,
        previews: (i) => FakeFramePreview(i),
      );
      await tester.pumpWidget(GrabbitApp(state: state, updates: const UpdateService.disabled()));
      await tester.pumpAndSettle();
      await tester.enterText(find.byType(TextField), url);
      await tester.pump();
      await tester.pump(infoDebounce);
      await tester.pumpAndSettle();
    }

    final hint = find.byKey(const Key('grab-size-hint'));

    testWidgets('a long grab at Max suggests Best; one tap switches', (tester) async {
      await pump(tester);
      await showOnGrabPage(tester, hint);
      expect(find.text("About 9 GB at Max — this can take a long time. 'Best' is about 1.4 GB."), findsOneWidget);

      await tester.tap(find.byKey(const Key('grab-use-best')));
      await tester.pumpAndSettle();
      expect(hint, findsNothing);
      await tapGrab(tester);
      expect(d.lastStart?['quality'], 'best');
    });

    testWidgets('the hint does not block grabbing at Max', (tester) async {
      await pump(tester);
      await showOnGrabPage(tester, hint);
      await tapGrab(tester);
      expect(d.lastStart?['quality'], 'max');
    });

    testWidgets('no hint at Best; it follows the quality picked on the page', (tester) async {
      await pump(tester, quality: 'best');
      expect(hint, findsNothing);
      await showOnGrabPage(tester, find.text('Max (any codec)'));
      await tester.tap(find.text('Max (any codec)'));
      await tester.pumpAndSettle();
      await showOnGrabPage(tester, hint);
      expect(hint, findsOneWidget);
      // A section starts as the whole video, so the hint stays (its size follows
      // the section's length: see 'a section is estimated by its share').
      await showOnGrabPage(tester, find.text('Section'));
      await tester.tap(find.text('Section'));
      await tester.pumpAndSettle();
      await showOnGrabPage(tester, hint);
      expect(hint, findsOneWidget);
    });

    testWidgets('no hint for a small video', (tester) async {
      await pump(tester, video: const VideoInfo(url: url, durationMs: 300000, sizes: {'max': 900000000, 'best': 150000000}));
      expect(hint, findsNothing);
    });
  });
}
