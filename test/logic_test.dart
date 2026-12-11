import 'package:flutter_test/flutter_test.dart';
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
      expect(Quality.values.map((e) => e.wire), ['best', '1080', '720', 'smallest']);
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
    test('garbage decodes to empty', () {
      expect(HistoryEntry.decodeList('not json'), isEmpty);
      expect(HistoryEntry.decodeList(null), isEmpty);
    });
  });

  test('friendlyError covers codes', () {
    for (final c in ['private', 'unsupported', 'network', 'login_required', 'unknown', null]) {
      expect(friendlyError(c), isNotEmpty);
    }
    expect(friendlyError('network'), isNot(friendlyError('private')));
  });
}
