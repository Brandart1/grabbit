import 'package:flutter_test/flutter_test.dart';
import 'package:grabbit/models.dart';
import 'package:grabbit/store.dart';
import 'package:shared_preferences/shared_preferences.dart';

void main() {
  group('linkKindOf (same cases as LinkKindTest.kinds)', () {
    const cases = {
      'https://www.youtube.com/watch?v=abc': 'youtube',
      'https://youtu.be/abc': 'youtube',
      'https://m.youtube.com/shorts/abc': 'youtube',
      'https://music.youtube.com/watch?v=x': 'youtube',
      'https://www.youtube-nocookie.com/embed/x': 'youtube',
      'https://notyoutube.com/watch': 'other',
      'https://youtube.com.example.org/x': 'other',
      'https://www.tiktok.com/@a/video/1': 'tiktok',
      'https://vm.tiktok.com/ZMabc/': 'tiktok',
      'https://www.instagram.com/p/AbC123_-x/': 'instagram_post',
      'https://instagram.com/p/AbC123/?igsh=xyz': 'instagram_post',
      'https://www.instagram.com/someone/p/AbC123/': 'instagram_post',
      'HTTPS://WWW.INSTAGRAM.COM/P/AbC123/': 'instagram_post',
      'https://user@www.instagram.com:443/p/AbC123/': 'instagram_post',
      'https://www.instagram.com./p/AbC123': 'instagram_post',
      'https://www.instagram.com/reel/AbC123/': 'instagram_reel',
      'https://www.instagram.com/reels/AbC123/': 'instagram_reel',
      'https://www.instagram.com/tv/AbC123': 'instagram_reel',
      'https://www.instagram.com/stories/someone/123/': 'instagram_reel',
      'https://www.instagram.com/share/p/AbC123/': 'instagram_reel',
      'https://www.instagram.com/p/': 'instagram_reel',
      'https://example.com/p/AbC123/': 'other',
      'https://instagram.com.example.org/p/AbC123/': 'other',
      'ftp://youtube.com/x': 'other',
      'not a link': 'other',
      '': 'other',
    };
    for (final e in cases.entries) {
      test(e.key.isEmpty ? '(empty)' : e.key, () => expect(linkKindOf(e.key).wire, e.value));
    }

    test('posts and reels share the Instagram video default', () {
      expect(LinkKind.instagramPost.videoKind, VideoKind.instagram);
      expect(LinkKind.instagramReel.videoKind, VideoKind.instagram);
    });
  });

  group('per-kind defaults', () {
    test('a kind without its own value uses the old single default', () {
      const s = AppSettings(format: VideoFormat.webm, quality: Quality.p720);
      for (final k in VideoKind.values) {
        expect(s.defaultFor(k), const KindDefault(VideoFormat.webm, Quality.p720));
      }
      final changed = s.withKind(VideoKind.youtube, const KindDefault(VideoFormat.mp4, Quality.max));
      expect(changed.defaultFor(VideoKind.youtube), const KindDefault(VideoFormat.mp4, Quality.max));
      expect(changed.defaultFor(VideoKind.tiktok), const KindDefault(VideoFormat.webm, Quality.p720));
    });

    test('forLink picks the kind and keeps image format and keepCopy', () {
      const s = AppSettings(
        keepCopy: true,
        imageFormat: ImageFormat.png,
        kinds: {
          VideoKind.youtube: KindDefault(VideoFormat.webm, Quality.max),
          VideoKind.tiktok: KindDefault(VideoFormat.m4a, Quality.best),
          VideoKind.instagram: KindDefault(VideoFormat.mp4, Quality.smallest),
          VideoKind.other: KindDefault(VideoFormat.mp3, Quality.best),
        },
      );
      final yt = s.forLink('https://youtu.be/a');
      expect([yt.wireFormat, yt.wireQuality, yt.keepCopy, yt.imageFormat], ['webm', 'max', true, ImageFormat.png]);
      expect(s.forLink('https://vm.tiktok.com/x/').wireFormat, 'm4a');
      expect(s.forLink('https://www.instagram.com/p/x/').wireQuality, 'smallest');
      expect(s.forLink('https://www.instagram.com/reel/x/').wireQuality, 'smallest');
      expect(s.forLink('https://vimeo.com/1').wireFormat, 'mp3');
    });

    test('image formats', () {
      expect(ImageFormat.parse(null), ImageFormat.jpg);
      expect(ImageFormat.parse('gif'), ImageFormat.jpg);
      expect(ImageFormat.parse('webp'), ImageFormat.webp);
      expect(formatLabel('png'), 'PNG pictures');
      expect(formatLabel('mp4'), 'MP4 video');
    });
  });

  group('Store', () {
    Future<Store> store(Map<String, Object> values) async {
      SharedPreferences.setMockInitialValues(values);
      return Store(await SharedPreferences.getInstance());
    }

    test('migration: the old default becomes every kind\'s; pictures start as JPG', () async {
      final s = (await store({'flutter.format': 'webm', 'flutter.quality': '1080', 'flutter.keepCopy': true}))
          .loadSettings();
      for (final k in VideoKind.values) {
        expect(s.defaultFor(k), const KindDefault(VideoFormat.webm, Quality.p1080), reason: k.key);
      }
      expect(s.imageFormat, ImageFormat.jpg);
      expect(s.keepCopy, isTrue);
    });

    test('saving writes every kind; the native side reads these keys', () async {
      final st = await store({'flutter.format': 'webm', 'flutter.quality': '720'});
      final s = st.loadSettings().withKind(VideoKind.tiktok, const KindDefault(VideoFormat.m4a, Quality.best));
      await st.saveSettings(s.copyWith(imageFormat: ImageFormat.webp));
      final prefs = await SharedPreferences.getInstance();
      expect(prefs.getString('format.youtube'), 'webm');
      expect(prefs.getString('quality.youtube'), '720');
      expect(prefs.getString('format.tiktok'), 'm4a');
      expect(prefs.getString('format.instagram'), 'webm');
      expect(prefs.getString('format.other'), 'webm');
      expect(prefs.getString('imageFormat'), 'webp');
      // The old keys are left alone (only read).
      expect(prefs.getString('format'), 'webm');

      final again = st.loadSettings();
      expect(again.defaultFor(VideoKind.tiktok), const KindDefault(VideoFormat.m4a, Quality.best));
      expect(again.imageFormat, ImageFormat.webp);
    });

    test('a kind with only one of its keys takes the other from the old default', () async {
      final s = (await store({'flutter.format': 'webm', 'flutter.quality': '720', 'flutter.format.youtube': 'mp4'}))
          .loadSettings();
      expect(s.defaultFor(VideoKind.youtube), const KindDefault(VideoFormat.mp4, Quality.p720));
    });

    test('nothing stored: mp4 / best / jpg', () async {
      final s = (await store({})).loadSettings();
      expect(s.defaultFor(VideoKind.other), const KindDefault(VideoFormat.mp4, Quality.best));
      expect(s.imageFormat, ImageFormat.jpg);
      expect(s.keepCopy, isFalse);
    });
  });

  group('history entries with several files', () {
    test('round trip', () {
      final e = HistoryEntry(
        title: 'Post',
        url: 'https://www.instagram.com/p/x/',
        path: '/d/Post_1.jpg',
        mimeType: '*/*',
        format: 'jpg',
        date: DateTime(2026, 12, 13),
        files: const [HistoryFile('/d/Post_1.jpg', 'image/jpeg'), HistoryFile('/d/Post_2.mp4', 'video/mp4')],
        thumbnail: '/d/Post_1.jpg',
      );
      final back = HistoryEntry.decodeList(HistoryEntry.encodeList([e])).single;
      expect(back.isMulti, isTrue);
      expect(back.files.map((f) => f.path), ['/d/Post_1.jpg', '/d/Post_2.mp4']);
      expect(back.files.last.mimeType, 'video/mp4');
      expect(back.thumbnail, '/d/Post_1.jpg');
    });

    test('a plain entry is one file', () {
      final back = HistoryEntry.decodeList(
        '[{"title":"V","url":"u","path":"/d/v.mp4","mimeType":"video/mp4","format":"mp4","date":"2026-12-13T10:00:00.000"}]',
      ).single;
      expect(back.isMulti, isFalse);
      expect(back.files.single.path, '/d/v.mp4');
      expect(back.thumbnail, isNull);
    });
  });

  test('Instagram error texts', () {
    expect(friendlyError('login_required', url: 'https://www.instagram.com/p/x/'), contains('Instagram wants a login'));
    expect(friendlyError('private', url: 'https://www.instagram.com/p/x/'), 'This post is private, so Grabbit cannot get it.');
    expect(friendlyError('login_required', url: 'https://youtu.be/x'), contains('This video needs you to be logged in'));
    expect(friendlyError('network', url: 'https://www.instagram.com/p/x/'), contains('No connection'));
  });
}
