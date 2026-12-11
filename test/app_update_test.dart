import 'package:flutter_test/flutter_test.dart';
import 'package:grabbit/app_update.dart';

const _hex = 'ab12cd34ef56ab12cd34ef56ab12cd34ef56ab12cd34ef56ab12cd34ef56ab12';

Map<String, Object?> asset(
  String tag,
  String abi, {
  Object? digest,
  String? url,
  int? size = 1234,
  String? name,
}) => {
  'name': name ?? 'grabbit-$tag-$abi.apk',
  'browser_download_url':
      url ??
      'https://github.com/Brandart1/grabbit/releases/download/$tag/grabbit-$tag-$abi.apk',
  'size': ?size,
  'digest': digest,
};

Map<String, dynamic> release({
  String tag = 'v0.5.1-beta',
  bool prerelease = false,
  bool draft = false,
  List<Object?>? assets,
}) => {
  'tag_name': tag,
  'prerelease': prerelease,
  'draft': draft,
  'html_url': 'https://github.com/Brandart1/grabbit/releases/tag/$tag',
  'assets':
      assets ??
      [
        asset(tag, 'arm64-v8a', digest: 'sha256:${_hex.toUpperCase()}'),
        asset(tag, 'armeabi-v7a', digest: 'sha256:${'b' * 64}'),
        asset(tag, 'x86_64', digest: 'sha256:${'c' * 64}'),
      ],
};

void main() {
  test('parseVersion accepts tags, pubspec versions and plain versions', () {
    expect(parseVersion('v0.4.5-beta'), [0, 4, 5]);
    expect(parseVersion('0.4.5+20'), [0, 4, 5]);
    expect(parseVersion('1.10.0'), [1, 10, 0]);
    expect(parseVersion('v0.1.0-alpha.1'), [0, 1, 0]);
    expect(parseVersion('latest'), isNull);
    expect(parseVersion('0.4'), isNull);
  });

  test('isNewerVersion compares X.Y.Z numerically and ignores suffixes', () {
    expect(isNewerVersion('v0.4.5-beta', '0.4.4'), isTrue);
    expect(isNewerVersion('v0.10.0-beta', '0.9.9'), isTrue);
    expect(isNewerVersion('v1.0.0', '0.99.99'), isTrue);
    expect(isNewerVersion('v0.4.4-beta', '0.4.4'), isFalse, reason: 'same');
    expect(isNewerVersion('v0.4.3-beta', '0.4.4'), isFalse, reason: 'older');
    expect(isNewerVersion('garbage', '0.4.4'), isFalse);
    expect(isNewerVersion('v0.4.5', 'garbage'), isFalse);
  });

  test('ReleaseInfo.version strips the v prefix and channel suffix', () {
    final r = ReleaseInfo(tag: 'v0.4.5-beta', url: Uri.parse('https://x'));
    expect(r.version, '0.4.5');
  });

  test('the update link always points to the latest release page', () {
    expect(
      latestReleasePage.toString(),
      'https://github.com/Brandart1/grabbit/releases/latest',
    );
  });

  test('AppVersion shows the build number when known', () {
    expect('${const AppVersion('0.4.4', '19')}', '0.4.4 (19)');
    expect('${const AppVersion('0.4.4', '')}', '0.4.4');
  });

  group('parseRelease', () {
    test('reads one APK per ABI with size and SHA-256 digest', () {
      final r = parseRelease(release())!;
      expect(r.tag, 'v0.5.1-beta');
      expect(r.url, latestReleasePage);
      expect(r.apks.keys, ['arm64-v8a', 'armeabi-v7a', 'x86_64']);
      final a = r.apks['arm64-v8a']!;
      expect(a.name, 'grabbit-v0.5.1-beta-arm64-v8a.apk');
      expect(a.size, 1234);
      expect(a.sha256, _hex);
      expect(a.url.host, 'github.com');
      expect(r.apks['x86_64']!.sha256, 'c' * 64);
    });

    test('no digest means no sha256', () {
      final r = parseRelease(
        release(
          tag: 'v1.0.0',
          assets: [asset('v1.0.0', 'arm64-v8a', digest: null)],
        ),
      )!;
      expect(r.apks['arm64-v8a']!.sha256, isNull);
    });

    test('alphas, pre-releases and drafts are ignored', () {
      expect(parseRelease(release(tag: 'v0.6.0-alpha.3')), isNull);
      expect(parseRelease(release(tag: 'v0.6.0-ALPHA')), isNull);
      expect(parseRelease(release(prerelease: true)), isNull);
      expect(parseRelease(release(draft: true)), isNull);
      expect(parseRelease({'name': 'no tag'}), isNull);
    });

    test('only grabbit-<tag>-<abi>.apk from https github.com counts', () {
      const tag = 'v0.5.1-beta';
      expect(parseRelease(release(assets: []))!.apks, isEmpty);
      for (final a in [
        asset(tag, 'arm64-v8a', url: 'https://evil.example/x.apk'),
        asset(tag, 'arm64-v8a', url: 'http://github.com/x.apk'),
        asset(tag, 'arm64-v8a', size: null),
        asset(tag, 'arm64-v8a', size: 0),
        asset(tag, 'mips', name: 'grabbit-$tag-mips.apk'),
        asset(tag, 'arm64-v8a', name: 'grabbit-v9.9.9-arm64-v8a.apk'),
        asset(tag, 'arm64-v8a', name: 'grabbit-$tag.apk'),
        asset(tag, 'arm64-v8a', name: 'grabbit-$tag-arm64-v8a.aab'),
        asset(tag, 'arm64-v8a', name: 'other-$tag-arm64-v8a.apk'),
      ]) {
        expect(parseRelease(release(assets: [a]))!.apks, isEmpty);
      }
    });

    test('parseSha256Digest accepts only sha256 with 64 hex digits', () {
      expect(parseSha256Digest('sha256:$_hex'), _hex);
      expect(parseSha256Digest('sha512:$_hex'), isNull);
      expect(parseSha256Digest('sha256:abc'), isNull);
      expect(parseSha256Digest(null), isNull);
    });
  });

  group('apkFor (per-ABI choice)', () {
    final r = parseRelease(release())!;

    test('first supported ABI that has an asset wins', () {
      expect(
        r.apkFor(['arm64-v8a', 'armeabi-v7a', 'armeabi'])!.name,
        endsWith('-arm64-v8a.apk'),
      );
      expect(
        r.apkFor(['armeabi-v7a', 'armeabi'])!.name,
        endsWith('-armeabi-v7a.apk'),
      );
      expect(
        r.apkFor(['x86', 'x86_64'])!.name,
        endsWith('-x86_64.apk'),
        reason: 'skips ABIs without an asset',
      );
    });

    test('preference order is the device order, not ours', () {
      expect(r.apkFor(['x86_64', 'arm64-v8a'])!.name, endsWith('-x86_64.apk'));
    });

    test('no match or no ABIs: null', () {
      expect(r.apkFor(['mips', 'x86']), isNull);
      expect(r.apkFor(const []), isNull);
    });

    test('a release with only some ABIs', () {
      final partial = parseRelease(
        release(assets: [asset('v0.5.1-beta', 'armeabi-v7a')]),
      )!;
      expect(partial.apkFor(['arm64-v8a']), isNull);
      expect(partial.apkFor(['arm64-v8a', 'armeabi-v7a']), isNotNull);
    });
  });

  group('alpha updates', () {
    Map<String, dynamic> rel(String tag, {bool prerelease = false}) => release(
      tag: tag,
      prerelease: prerelease,
      assets: [asset(tag, 'arm64-v8a', digest: 'sha256:${'a' * 64}')],
    );

    test('releaseKey orders alpha < beta < stable, then the alpha number', () {
      expect(releaseKey('v0.5.6-alpha'), [0, 5, 6, 0, 1]);
      expect(releaseKey('v0.5.6-alpha.2'), [0, 5, 6, 0, 2]);
      expect(releaseKey('v0.5.6-beta'), [0, 5, 6, 1, 0]);
      expect(releaseKey('v0.5.6'), [0, 5, 6, 2, 0]);
      expect(releaseKey('nonsense'), isNull);
    });

    test('isUpdate: tags for alpha builds, X.Y.Z otherwise', () {
      expect(
        isUpdate('v0.5.6-alpha.2', '0.5.6', currentTag: 'v0.5.6-alpha.1'),
        isTrue,
      );
      expect(
        isUpdate('v0.5.6-alpha.1', '0.5.6', currentTag: 'v0.5.6-alpha.1'),
        isFalse,
      );
      expect(
        isUpdate('v0.5.6-beta', '0.5.6', currentTag: 'v0.5.6-alpha.3'),
        isTrue,
      );
      expect(
        isUpdate('v0.5.5-beta', '0.5.6', currentTag: 'v0.5.6-alpha.1'),
        isFalse,
      );
      // Without a tag (betas, stables) nothing changes.
      expect(isUpdate('v0.5.6-alpha.2', '0.5.6'), isFalse);
      expect(isUpdate('v0.5.7-beta', '0.5.6'), isTrue);
    });

    test('pickAlphaUpdate: newest of the same line, betas of any line', () {
      final list = [
        rel('v0.6.0-alpha.9', prerelease: true), // other line: skipped
        rel('v0.5.6-alpha.3', prerelease: true),
        rel('v0.5.6-alpha.2', prerelease: true),
        rel('v0.5.5-beta'),
        {'tag_name': 'v0.5.6-alpha.4', 'draft': true},
      ];
      final r = pickAlphaUpdate(list, 'v0.5.6-alpha.2')!;
      expect(r.tag, 'v0.5.6-alpha.3');
      expect(r.url.toString(), endsWith('/releases/tag/v0.5.6-alpha.3'));
      expect(r.apks['arm64-v8a']!.sha256, 'a' * 64);
      expect(pickAlphaUpdate(list, 'v0.5.6-alpha.3'), isNull);
      expect(
        pickAlphaUpdate([...list, rel('v0.6.0-beta')], 'v0.5.6-alpha.3')!.tag,
        'v0.6.0-beta',
      );
    });

    test('beta builds still never see alphas', () {
      expect(parseRelease(rel('v0.5.6-alpha.3', prerelease: true)), isNull);
    });
  });
}
