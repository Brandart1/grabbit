import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:grabbit/models.dart';
import 'package:grabbit/video_info.dart';

import 'fakes.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  group('isTikTokUrl (same cases as TikTokTest.detectsTikTokLinks)', () {
    test('TikTok hosts', () {
      expect(isTikTokUrl('https://www.tiktok.com/@a/video/7000000000000000001'), isTrue);
      expect(isTikTokUrl('https://vm.tiktok.com/ZMabc123/'), isTrue);
      expect(isTikTokUrl('https://vt.tiktok.com/ZSabc123/'), isTrue);
      expect(isTikTokUrl('http://m.TikTok.com/v/7000000000000000001.html'), isTrue);
      expect(isTikTokUrl(' https://tiktok.com/t/ZTabc/ '), isTrue);
    });
    test('everything else', () {
      expect(isTikTokUrl('https://www.youtube.com/watch?v=dQw4w9WgXcQ'), isFalse);
      expect(isTikTokUrl('https://www.instagram.com/reel/Cxyz/'), isFalse);
      expect(isTikTokUrl('https://tiktok.com.evil.example/@a/video/1'), isFalse);
      expect(isTikTokUrl('https://nottiktok.com/@a/video/1'), isFalse);
      expect(isTikTokUrl('ftp://www.tiktok.com/x'), isFalse);
      expect(isTikTokUrl('not a url'), isFalse);
    });
  });

  group('PreferWorkerInfoSource', () {
    const tiktok = 'https://www.tiktok.com/@a/video/7000000000000000001';
    const youtube = 'https://www.youtube.com/watch?v=dQw4w9WgXcQ';
    late FakeInfoSource worker;
    late FakeInfoSource ytdlp;
    late PreferWorkerInfoSource source;

    setUp(() {
      worker = FakeInfoSource();
      ytdlp = FakeInfoSource();
      source = PreferWorkerInfoSource(worker: worker, fallback: ytdlp);
    });

    test('TikTok links use the Worker', () async {
      worker.infos[tiktok] = const VideoInfo(url: tiktok, title: 'from worker', durationMs: 10000);
      ytdlp.infos[tiktok] = const VideoInfo(url: tiktok, title: 'from yt-dlp');
      final info = await source.getInfo(tiktok);
      expect(info.title, 'from worker');
      expect(ytdlp.asked, isEmpty);
    });

    test('a failing Worker falls back to yt-dlp', () async {
      ytdlp.infos[tiktok] = const VideoInfo(url: tiktok, title: 'from yt-dlp');
      final info = await source.getInfo(tiktok);
      expect(info.title, 'from yt-dlp');
      expect(worker.asked, [tiktok]);
      expect(ytdlp.asked, [tiktok]);
    });

    test('other links never ask the Worker', () async {
      ytdlp.infos[youtube] = const VideoInfo(url: youtube, title: 'yt');
      expect((await source.getInfo(youtube)).title, 'yt');
      expect(worker.asked, isEmpty);
    });

    test("yt-dlp's error is reported when both fail", () async {
      await expectLater(source.getInfo(tiktok),
          throwsA(isA<VideoInfoException>().having((e) => e.code, 'code', 'unknown')));
    });
  });

  group('channel methods', () {
    const channel = MethodChannel('io.github.brandart1.grabbit/downloader');
    final calls = <MethodCall>[];

    setUp(() {
      calls.clear();
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(channel, (call) async {
        calls.add(call);
        if (call.method == 'getWorkerInfo') {
          return {
            'title': 'clip',
            'durationMs': 10000,
            'thumbnailUrl': 'https://p16-sign.tiktokcdn.com/x.jpeg',
            'previewUrl': 'https://v16.tiktok.com/b',
            'previewHeaders': {'Referer': 'https://www.tiktok.com/', 'Cookie': 'a=1'},
            'previewIsHls': false,
            'isLive': false,
          };
        }
        throw PlatformException(code: 'private', message: 'ERROR: private');
      });
    });
    tearDown(() => TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, null));

    test('WorkerVideoInfoSource calls getWorkerInfo', () async {
      const url = 'https://vm.tiktok.com/ZMabc123/';
      final info = await const WorkerVideoInfoSource().getInfo(url);
      expect(calls.single.method, 'getWorkerInfo');
      expect(calls.single.arguments, {'url': url});
      expect(info.durationMs, 10000);
      expect(info.previewHeaders['Cookie'], 'a=1');
      expect(info.canSection, isTrue);
    });

    test('ChannelVideoInfoSource still calls getInfo', () async {
      await expectLater(const ChannelVideoInfoSource().getInfo('https://youtu.be/x'),
          throwsA(isA<VideoInfoException>().having((e) => e.code, 'code', 'private')));
      expect(calls.single.method, 'getInfo');
    });
  });
}
