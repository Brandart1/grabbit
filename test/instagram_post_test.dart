import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:grabbit/app_state.dart';
import 'package:grabbit/downloader.dart';
import 'package:grabbit/home.dart';
import 'package:grabbit/models.dart';
import 'package:grabbit/share_dialog.dart';
import 'package:grabbit/store.dart';
import 'package:grabbit/update_service.dart';
import 'package:grabbit/video_info.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'fakes.dart';
import 'helpers.dart';

const post = 'https://www.instagram.com/p/DExAmPlE01a/';

void main() {
  late FakeInfoSource infos;

  Future<FakeDownloader> pumpApp(WidgetTester tester, Map<String, Object> prefs) async {
    SharedPreferences.setMockInitialValues(prefs);
    final d = FakeDownloader();
    infos = FakeInfoSource();
    final state = AppState(d, Store(await SharedPreferences.getInstance()), info: infos, previews: FakeFramePreview.new);
    await tester.pumpWidget(GrabbitApp(state: state, updates: const UpdateService.disabled()));
    await tester.pumpAndSettle();
    return d;
  }

  Future<void> enterLink(WidgetTester tester, String url) async {
    await tester.enterText(find.byType(TextField), url);
    await tester.pump(infoDebounce);
    await tester.pumpAndSettle();
  }

  group('Grab page', () {
    testWidgets('preselects the default of the link\'s kind', (tester) async {
      final d = await pumpApp(tester, {
        'flutter.format': 'mp4',
        'flutter.quality': 'best',
        'flutter.format.tiktok': 'm4a',
        'flutter.quality.tiktok': 'best',
        'flutter.format.youtube': 'webm',
        'flutter.quality.youtube': '720',
      });
      await enterLink(tester, 'https://vm.tiktok.com/ZM1/');
      expect(find.textContaining('Your default for TikTok is set in Settings.'), findsOneWidget);
      await tapGrab(tester);
      expect(d.lastStart, {'url': 'https://vm.tiktok.com/ZM1/', 'format': 'm4a', 'quality': 'best', 'keepCopy': false});

      // A YouTube link: its own default.
      d.controller.add(const DownloadEvent(taskId: 't1', state: DownloadState.cancelled));
      await tester.pumpAndSettle();
      await tester.enterText(find.byType(TextField), 'https://youtu.be/abc');
      await tester.pump(infoDebounce);
      await tester.pumpAndSettle();
      await tapGrab(tester);
      expect(d.lastStart?['format'], 'webm');
      expect(d.lastStart?['quality'], '720');
    });

    testWidgets('a pick on the page wins over the kind\'s default', (tester) async {
      final d = await pumpApp(tester, {'flutter.format.youtube': 'webm', 'flutter.quality.youtube': '720'});
      await enterLink(tester, 'https://youtu.be/abc');
      await tester.tap(find.text('MP4'));
      await tester.pumpAndSettle();
      await tapGrab(tester);
      expect(d.lastStart?['format'], 'mp4');
      expect(d.lastStart?['quality'], '720');
    });

    testWidgets('an Instagram post with pictures switches to picture formats', (tester) async {
      final d = await pumpApp(tester, {'flutter.imageFormat': 'webp'});
      infos.infos[post] = const VideoInfo(url: post, title: 'Lake day', imageCount: 3, videoCount: 1);
      await enterLink(tester, post);

      expect(find.text('3 pictures, 1 video'), findsOneWidget);
      expect(find.byKey(const Key('grab-image-format')), findsOneWidget);
      expect(find.byKey(const Key('grab-format')), findsNothing);
      expect(find.text('720p'), findsNothing, reason: 'no quality for pictures');
      expect(find.textContaining('Videos in the post are saved as MP4.'), findsOneWidget);
      // No section for picture posts.
      await showOnGrabPage(tester, find.byKey(const Key('grab-part-note')));
      expect(find.text('Posts with pictures are saved whole.'), findsOneWidget);

      // The default (WebP) is preselected; pick PNG for this grab.
      final segments = tester.widget<SegmentedButton<ImageFormat>>(find.byKey(const Key('grab-image-format')));
      expect(segments.selected, {ImageFormat.webp});
      await tester.tap(find.text('PNG'));
      await tester.pumpAndSettle();
      await tapGrab(tester);
      expect(d.lastStart?['url'], post);
      expect(d.lastStart?['imageFormat'], 'png');
      expect(d.lastStart?.containsKey('clipStartMs'), isFalse);
    });

    testWidgets('a TikTok photo slideshow switches to picture formats too', (tester) async {
      final d = await pumpApp(tester, {'flutter.imageFormat': 'png', 'flutter.format.tiktok': 'mp3'});
      const slideshow = 'https://www.tiktok.com/@someone/photo/7000000000000000002';
      infos.infos[slideshow] = const VideoInfo(url: slideshow, title: 'Photos by @someone', imageCount: 4);
      await enterLink(tester, slideshow);

      expect(find.text('4 pictures'), findsOneWidget);
      expect(find.byKey(const Key('grab-image-format')), findsOneWidget);
      expect(find.byKey(const Key('grab-format')), findsNothing);
      expect(find.textContaining('Videos in the post'), findsNothing);
      expect(find.textContaining('Your default for picture posts is set in Settings.'), findsOneWidget);
      final segments = tester.widget<SegmentedButton<ImageFormat>>(find.byKey(const Key('grab-image-format')));
      expect(segments.selected, {ImageFormat.png});
      await tapGrab(tester);
      expect(d.lastStart?['url'], slideshow);
      expect(d.lastStart?['imageFormat'], 'png');
      expect(d.lastStart?['format'], 'mp3', reason: "the TikTok video default is sent along unchanged");
    });

    testWidgets('Settings: one picture default named "Picture posts"', (tester) async {
      await pumpApp(tester, {});
      await tester.tap(find.text('Settings'));
      await tester.pumpAndSettle();
      await showInSettings(tester, find.textContaining('TikTok photo slideshows'));
      expect(find.text('Picture posts'), findsOneWidget);
      expect(find.textContaining('TikTok photo slideshows'), findsOneWidget);
    });

    testWidgets('a post with only a video keeps the video choices', (tester) async {
      await pumpApp(tester, {});
      infos.infos[post] = const VideoInfo(url: post, title: 'Clip', durationMs: 8000);
      await enterLink(tester, post);
      expect(find.byKey(const Key('grab-format')), findsOneWidget);
      expect(find.byKey(const Key('grab-image-format')), findsNothing);
      expect(find.text('720p'), findsOneWidget);
    });

    testWidgets('a post with several files: item count, Share sends them all', (tester) async {
      final d = await pumpApp(tester, {});
      infos.infos[post] = const VideoInfo(url: post, title: 'Lake day', imageCount: 2);
      await enterLink(tester, post);
      await tapGrab(tester);
      d.controller.add(const DownloadEvent(
        taskId: 't1',
        state: DownloadState.done,
        title: 'Lake day',
        filePath: '/d/Lake_day_1.jpg',
        mimeType: 'image/jpeg',
        filePaths: ['/d/Lake_day_1.jpg', '/d/Lake_day_2.jpg'],
        mimeTypes: ['image/jpeg', 'image/jpeg'],
      ));
      await tester.pumpAndSettle();
      final share = find.widgetWithText(FilledButton, 'Share');
      await showOnGrabPage(tester, share);
      expect(find.text('2 items'), findsOneWidget);
      expect(find.widgetWithText(OutlinedButton, 'Open'), findsNothing);
      await tester.tap(share);
      await tester.pump();
      expect(d.calls, contains('shareFiles:/d/Lake_day_1.jpg,/d/Lake_day_2.jpg:image/jpeg,image/jpeg'));
    });

    testWidgets('Instagram login errors say what Instagram wants', (tester) async {
      final d = await pumpApp(tester, {});
      await enterLink(tester, post);
      await tapGrab(tester);
      d.controller.add(const DownloadEvent(taskId: 't1', state: DownloadState.error, errorCode: 'login_required'));
      await tester.pumpAndSettle();
      await showOnGrabPage(tester, find.textContaining('Instagram wants a login'));
      expect(find.textContaining('Instagram wants a login'), findsOneWidget);
    });
  });

  group('History', () {
    testWidgets('a post is one entry with its item count; tapping shares all files', (tester) async {
      SharedPreferences.setMockInitialValues({});
      final d = FakeDownloader()
        ..history = HistoryEntry.encodeList([
          HistoryEntry(
            title: 'Lake day',
            url: post,
            path: '/d/Lake_day_1.jpg',
            mimeType: '*/*',
            format: 'jpg',
            date: DateTime(2026, 12, 13),
            files: const [HistoryFile('/d/Lake_day_1.jpg', 'image/jpeg'), HistoryFile('/d/Lake_day_2.mp4', 'video/mp4')],
            thumbnail: '/d/Lake_day_1.jpg',
          ),
        ]);
      final state = AppState(d, Store(await SharedPreferences.getInstance()), info: FakeInfoSource());
      await tester.pumpWidget(GrabbitApp(state: state, updates: const UpdateService.disabled()));
      await tester.pumpAndSettle();
      await tester.tap(find.text('History'));
      await tester.pumpAndSettle();
      expect(find.textContaining('JPG pictures · 2 items'), findsOneWidget);
      expect(find.descendant(of: find.byType(ListTile), matching: find.byType(Image)), findsOneWidget,
          reason: 'the first picture as thumbnail');
      await tester.tap(find.text('Lake day'));
      await tester.pump();
      expect(d.calls, contains('shareFiles:/d/Lake_day_1.jpg,/d/Lake_day_2.mp4:image/jpeg,video/mp4'));
      expect(d.calls, isNot(contains('open')));
    });
  });

  group('Settings', () {
    testWidgets('each kind has its own default; pictures have a format', (tester) async {
      await pumpApp(tester, {'flutter.format': 'webm', 'flutter.quality': '720'});
      await tester.tap(find.text('Settings'));
      await tester.pumpAndSettle();
      // Migration: every kind shows the old default.
      for (final k in VideoKind.values) {
        await showInSettings(tester, find.byKey(Key('default-${k.key}')));
        expect(find.text(k.label), findsOneWidget);
        final f = tester.widget<DropdownButton<VideoFormat>>(find.byKey(Key('default-format-${k.key}')));
        expect(f.value, VideoFormat.webm, reason: k.key);
      }
      await tester.drag(find.byType(Scrollable).last, const Offset(0, 2000));
      await tester.pumpAndSettle();

      // Change TikTok to M4A: only TikTok changes, and its quality is disabled (audio).
      await showInSettings(tester, find.byKey(const Key('default-format-tiktok')));
      await tester.tap(find.byKey(const Key('default-format-tiktok')));
      await tester.pumpAndSettle();
      await tester.tap(find.text('M4A audio').last);
      await tester.pumpAndSettle();
      final prefs = await SharedPreferences.getInstance();
      expect(prefs.getString('format.tiktok'), 'm4a');
      expect(prefs.getString('format.youtube'), 'webm');
      expect(prefs.getString('quality.youtube'), '720');
      expect(tester.widget<DropdownButton<Quality>>(find.byKey(const Key('default-quality-tiktok'))).onChanged, isNull);

      // Pictures of Instagram posts.
      await showInSettings(tester, find.byKey(const Key('default-image-format')));
      await tester.tap(find.byKey(const Key('default-image-format')));
      await tester.pumpAndSettle();
      await tester.tap(find.text(ImageFormat.png.label).last);
      await tester.pumpAndSettle();
      expect(prefs.getString('imageFormat'), 'png');
    });
  });

  group('share pop-up', () {
    Future<FakeDownloader> setup(WidgetTester tester, ShareTask task, AppSettings settings) async {
      final fake = FakeDownloader()..shareTask = task;
      await tester.pumpWidget(ShareApp(downloader: fake, loadSettings: () async => settings));
      await tester.pump();
      await tester.pump();
      return fake;
    }

    const settings = AppSettings(
      imageFormat: ImageFormat.webp,
      kinds: {
        VideoKind.youtube: KindDefault(VideoFormat.webm, Quality.max),
        VideoKind.tiktok: KindDefault(VideoFormat.m4a, Quality.best),
        VideoKind.instagram: KindDefault(VideoFormat.mp4, Quality.p720),
        VideoKind.other: KindDefault(VideoFormat.mp3, Quality.best),
      },
    );

    for (final c in [
      ('https://vm.tiktok.com/ZM1/', 'm4a', 'best'),
      ('https://youtu.be/abc', 'webm', 'max'),
      ('https://www.instagram.com/reel/abc/', 'mp4', '720'),
      ('https://vimeo.com/1', 'mp3', 'best'),
    ]) {
      testWidgets('Retry uses the default for ${c.$1}', (tester) async {
        final fake = await setup(
          tester,
          ShareTask(url: c.$1, taskId: 'n1', event: const DownloadEvent(taskId: 'n1', state: DownloadState.queued)),
          settings,
        );
        fake.controller.add(const DownloadEvent(taskId: 'n1', state: DownloadState.error, errorCode: 'network'));
        await tester.pump();
        await tester.tap(find.text('Retry'));
        await tester.pump(const Duration(milliseconds: 50));
        await tester.pump(const Duration(milliseconds: 50));
        expect(fake.lastStart?['format'], c.$2);
        expect(fake.lastStart?['quality'], c.$3);
        expect(fake.lastStart?['imageFormat'], 'webp');
      });
    }

    testWidgets('a post with several files is shared in one go', (tester) async {
      final fake = await setup(
        tester,
        const ShareTask(url: post, taskId: 'n1', event: DownloadEvent(taskId: 'n1', state: DownloadState.queued)),
        settings,
      );
      fake.controller.add(const DownloadEvent(
        taskId: 'n1',
        state: DownloadState.done,
        filePath: '/d/a_1.webp',
        mimeType: 'image/webp',
        filePaths: ['/d/a_1.webp', '/d/a_2.mp4'],
        mimeTypes: ['image/webp', 'video/mp4'],
      ));
      await tester.pump();
      await tester.pump();
      expect(fake.calls, containsAllInOrder(['shareFiles:/d/a_1.webp,/d/a_2.mp4:image/webp,video/mp4', 'finish']));
      expect(fake.calls.where((c) => c.startsWith('share:')), isEmpty);
    });

    testWidgets('an Instagram login error is explained', (tester) async {
      final fake = await setup(
        tester,
        const ShareTask(url: post, taskId: 'n1', event: DownloadEvent(taskId: 'n1', state: DownloadState.queued)),
        settings,
      );
      fake.controller.add(const DownloadEvent(taskId: 'n1', state: DownloadState.error, errorCode: 'login_required'));
      await tester.pump();
      expect(find.textContaining('Instagram wants a login'), findsOneWidget);
    });
  });

  group('info source', () {
    test('Instagram posts ask the post extractor first; a post without pictures goes to yt-dlp', () async {
      final posts = FakeInfoSource();
      final ytdlp = FakeInfoSource();
      final source = PreferWorkerInfoSource(worker: FakeInfoSource(), posts: posts, fallback: ytdlp);
      posts.infos[post] = const VideoInfo(url: post, imageCount: 2);
      expect((await source.getInfo(post)).imageCount, 2);
      expect(ytdlp.asked, isEmpty);

      const videoPost = 'https://www.instagram.com/p/VIDEO1/';
      posts.infos[videoPost] = const VideoInfo(url: videoPost, videoCount: 1);
      ytdlp.infos[videoPost] = const VideoInfo(url: videoPost, durationMs: 9000);
      expect((await source.getInfo(videoPost)).durationMs, 9000);

      // The extractor failed (e.g. login): yt-dlp answers.
      const other = 'https://www.instagram.com/p/OTHER1/';
      ytdlp.infos[other] = const VideoInfo(url: other, durationMs: 5000);
      expect((await source.getInfo(other)).durationMs, 5000);

      // Reels never ask the extractor.
      const reel = 'https://www.instagram.com/reel/R1/';
      ytdlp.infos[reel] = const VideoInfo(url: reel, durationMs: 5000);
      await source.getInfo(reel);
      expect(posts.asked, isNot(contains(reel)));
    });

    test('TikTok photo slideshows come from the Worker; yt-dlp is not asked', () async {
      final worker = FakeInfoSource();
      final ytdlp = FakeInfoSource();
      final source = PreferWorkerInfoSource(worker: worker, posts: FakeInfoSource(), fallback: ytdlp);
      const slideshow = 'https://vm.tiktok.com/ZGdhVW3cu/';
      worker.infos[slideshow] = VideoInfo.fromMap(slideshow, {
        'title': 'Photos by @someone', 'durationMs': null, 'previewUrl': null, 'imageCount': 3, 'videoCount': 0, 'sizes': {},
      });
      final info = await source.getInfo(slideshow);
      expect(info.isImagePost, isTrue);
      expect(info.canSection, isFalse);
      expect(ytdlp.asked, isEmpty);
    });

    test('getPostInfo map', () {
      final info = VideoInfo.fromMap(post, {'title': 'T', 'imageCount': 3, 'videoCount': 0, 'sizes': {}});
      expect(info.isImagePost, isTrue);
      expect(info.canSection, isFalse);
      expect(info.itemsLabel, '3 pictures');
    });
  });
}
