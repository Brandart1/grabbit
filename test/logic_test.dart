import 'package:flutter_test/flutter_test.dart';
import 'package:grabbit/downloader.dart';
import 'package:grabbit/models.dart';

void main() {
  group('extractUrl', () {
    test('TikTok share text', () {
      expect(
        extractUrl('Check out this video! https://vm.tiktok.com/ZMabc123/ #fyp'),
        'https://vm.tiktok.com/ZMabc123/',
      );
    });
    test('Instagram share text', () {
      expect(
        extractUrl('Look at this reel https://www.instagram.com/reel/Cxyz/?igsh=abc=.'),
        'https://www.instagram.com/reel/Cxyz/?igsh=abc=',
      );
    });
    test('YouTube share text', () {
      expect(
        extractUrl('Cool video - YouTube\nhttps://www.youtube.com/watch?v=dQw4w9WgXcQ'),
        'https://www.youtube.com/watch?v=dQw4w9WgXcQ',
      );
    });
    test('youtu.be with trailing punctuation', () {
      expect(extractUrl('(see https://youtu.be/dQw4w9WgXcQ?si=x), ok'), 'https://youtu.be/dQw4w9WgXcQ?si=x');
      expect(extractUrl('wow https://youtu.be/abc!'), 'https://youtu.be/abc');
    });
    test('takes the first link', () {
      expect(extractUrl('http://a.com/x https://b.com/y'), 'http://a.com/x');
    });
    // The cases below mirror UrlsTest.kt (the native extractor); keep them in step.
    test('more trailing punctuation', () {
      expect(extractUrl('"https://youtu.be/abc"'), 'https://youtu.be/abc');
      expect(extractUrl('<https://youtu.be/abc>'), 'https://youtu.be/abc');
      expect(extractUrl('https://youtu.be/abc…'), 'https://youtu.be/abc');
      expect(extractUrl("[link: https://youtu.be/abc]}'"), 'https://youtu.be/abc');
    });
    test('scheme is case-insensitive', () {
      expect(extractUrl('see HTTPS://YouTu.be/Abc'), 'HTTPS://YouTu.be/Abc');
    });
    test('unicode spaces end the link', () {
      expect(extractUrl('https://youtu.be/abc\u00A0more'), 'https://youtu.be/abc');
      expect(extractUrl('https://youtu.be/abc\u2028more'), 'https://youtu.be/abc');
      expect(extractUrl('https://youtu.be/abc\u3000more'), 'https://youtu.be/abc');
      expect(extractUrl('https://youtu.be/abc\tmore'), 'https://youtu.be/abc');
    });
    test('too short or not http', () {
      expect(extractUrl('https://...'), isNull);
      expect(extractUrl('ftp://a.com/x'), isNull);
      expect(extractUrl('http://a'), isNull);
      expect(extractUrl('http://ab'), 'http://ab');
    });
    test('no URL', () {
      expect(extractUrl('just words'), isNull);
      expect(extractUrl(''), isNull);
      expect(extractUrl(null), isNull);
      expect(extractUrl('https://'), isNull);
    });
  });

  test('hostOf strips www', () {
    expect(hostOf('https://www.youtube.com/watch?v=1'), 'youtube.com');
    expect(hostOf('https://vm.tiktok.com/x'), 'vm.tiktok.com');
  });

  group('settings mapping', () {
    test('video keeps quality', () {
      const s = AppSettings(format: VideoFormat.webm, quality: Quality.p720, keepCopy: true);
      expect(s.wireFormat, 'webm');
      expect(s.wireQuality, '720');
    });
    test('audio forces best quality', () {
      const s = AppSettings(format: VideoFormat.mp3, quality: Quality.smallest);
      expect(s.wireFormat, 'mp3');
      expect(s.wireQuality, 'best');
    });
    test('wire values match the contract', () {
      expect(VideoFormat.values.map((e) => e.wire), ['mp4', 'webm', 'm4a', 'mp3']);
      expect(Quality.values.map((e) => e.wire), ['max', 'best', '1080', '720', 'smallest']);
    });
    test('max quality', () {
      expect(Quality.parse('max'), Quality.max);
      expect(Quality.max.label, 'Max (any codec)');
      expect(Quality.best.label, 'Best (most compatible)');
      expect(const AppSettings(quality: Quality.max).wireQuality, 'max');
      expect(const AppSettings(format: VideoFormat.webm, quality: Quality.max).wireQuality, 'max');
      // Audio has no video quality.
      expect(const AppSettings(format: VideoFormat.m4a, quality: Quality.max).wireQuality, 'best');
      expect(const AppSettings().quality, Quality.best, reason: 'the default stays "best"');
    });
    test('unknown values fall back', () {
      expect(VideoFormat.parse('x'), VideoFormat.mp4);
      expect(Quality.parse(null), Quality.best);
    });
  });

  group('history', () {
    final e = HistoryEntry(
      title: 'Hi',
      url: 'https://www.tiktok.com/@a/video/1',
      path: '/data/x.mp4',
      mimeType: 'video/mp4',
      format: 'mp4',
      date: DateTime.utc(2026, 12, 11, 10),
    );
    test('round trip', () {
      final back = HistoryEntry.decodeList(HistoryEntry.encodeList([e]));
      expect(back, hasLength(1));
      expect(back.first.title, 'Hi');
      expect(back.first.host, 'tiktok.com');
      expect(back.first.date, e.date);
      expect(back.first.path, '/data/x.mp4');
    });
    test('reads an entry written by the native side', () {
      final back = HistoryEntry.decodeList(
        '[{"title":"Clip","url":"https://www.youtube.com/watch?v=1","path":"/data/d/a.mp4",'
        '"mimeType":"video/mp4","format":"mp4","date":"2026-12-11T10:00:00.123"}]',
      );
      expect(back.single.title, 'Clip');
      expect(back.single.host, 'youtube.com');
      expect(back.single.date, DateTime(2026, 12, 11, 10, 0, 0, 123));
    });
    test('quality details: recorded ones are shown, old entries keep the format label', () {
      final back = HistoryEntry.decodeList(
        '[{"title":"4K","url":"u","path":"/d/a.mp4","mimeType":"video/mp4","format":"mp4",'
        '"date":"2026-12-11T10:00:00.000","width":3840,"height":2160,"videoCodec":"VP9","quality":"max"},'
        '{"title":"Tok","url":"u","path":"/d/b.mp4","mimeType":"video/mp4","format":"mp4",'
        '"date":"2026-12-11T10:00:00.000","width":1080,"height":1920,"videoCodec":"H.264","quality":"best"},'
        '{"title":"Song","url":"u","path":"/d/c.m4a","mimeType":"audio/mp4","format":"m4a",'
        '"date":"2026-12-11T10:00:00.000","audioKbps":128}]',
      );
      expect(back[0].detailLabel, 'MP4 · 2160p VP9 · Max');
      expect(back[1].detailLabel, 'MP4 · 1080p H.264 · Best');
      expect(back[2].detailLabel, 'M4A · 128 kbps');
      expect(e.detailLabel, 'MP4 video');
      // Round trip keeps the details.
      final again = HistoryEntry.decodeList(HistoryEntry.encodeList(back));
      expect(again[0].detailLabel, 'MP4 · 2160p VP9 · Max');
      expect(qualityShortLabel('720'), '≤720p');
    });
    test('garbage decodes to empty', () {
      expect(HistoryEntry.decodeList('not json'), isEmpty);
      expect(HistoryEntry.decodeList(null), isEmpty);
    });
  });

  test('friendlyError covers codes', () {
    final codes = ['private', 'unavailable', 'storage', 'unsupported', 'network', 'login_required', 'unknown'];
    for (final c in [...codes, null]) {
      expect(friendlyError(c), isNotEmpty);
    }
    expect(codes.map(friendlyError).toSet(), hasLength(codes.length), reason: 'every code has its own text');
    expect(friendlyError(null), friendlyError('unknown'));
  });

  test('the new error codes have their texts', () {
    expect(
      friendlyError('unavailable'),
      "This video isn't available anymore. It may have been deleted or made private.",
    );
    expect(friendlyError('storage'), 'Your phone is out of storage space.');
  });

  group('channel maps', () {
    test('done event with copyError and notified', () {
      final e = DownloadEvent.fromMap({
        'taskId': 'a',
        'state': 'done',
        'progress': 100.0,
        'etaSeconds': 0,
        'filePath': '/d/f.mp4',
        'mimeType': 'video/mp4',
        'savedUri': null,
        'copyError': 'failed',
        'notified': true,
      });
      expect(e.state, DownloadState.done);
      expect(e.copyError, 'failed');
      expect(e.notified, isTrue);
    });
    test('older shape: no copyError, not notified', () {
      final e = DownloadEvent.fromMap({'taskId': 'a', 'state': 'running'});
      expect(e.copyError, isNull);
      expect(e.notified, isFalse);
    });
    test('share task', () {
      expect(ShareTask.fromMap(null), isNull);
      final t = ShareTask.fromMap({
        'url': 'https://youtu.be/a',
        'taskId': 'n1',
        'event': {'taskId': 'n1', 'state': 'fetching'},
      })!;
      expect(t.url, 'https://youtu.be/a');
      expect(t.taskId, 'n1');
      expect(t.event!.state, DownloadState.fetching);
      final none = ShareTask.fromMap({'url': null, 'taskId': null, 'event': null})!;
      expect(none.url, isNull);
      expect(none.event, isNull);
    });
  });
}
