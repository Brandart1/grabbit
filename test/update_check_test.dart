import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:grabbit/apk_update.dart';
import 'package:grabbit/app_state.dart';
import 'package:grabbit/app_update.dart';
import 'package:grabbit/build_channel.dart';
import 'package:grabbit/home.dart';
import 'package:grabbit/store.dart';
import 'package:grabbit/update_check.dart';
import 'package:grabbit/update_service.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'fakes.dart';

/// Never touches the platform; the test drives the events.
class _FakeUpdater implements ApkUpdater {
  int cleanups = 0;
  int cancels = 0;
  final started = <ReleaseAsset>[];
  StreamController<ApkUpdateEvent>? events;

  @override
  Stream<ApkUpdateEvent> start(ReleaseAsset apk) {
    started.add(apk);
    return (events = StreamController<ApkUpdateEvent>()).stream;
  }

  @override
  Future<void> cancel() async {
    cancels++;
    events?.add(const ApkUpdateEvent(ApkUpdateStage.canceled));
  }

  @override
  Future<void> cleanup() async => cleanups++;
}

ReleaseAsset _asset(String abi, {String? sha}) => ReleaseAsset(
  name: 'grabbit-v0.4.5-beta-$abi.apk',
  url: Uri.parse('https://github.com/a-$abi.apk'),
  size: 100,
  sha256: sha ?? 'a' * 64,
);

void main() {
  final releaseUrl = latestReleasePage;
  final arm = _asset('arm64-v8a');
  final x86 = _asset('x86_64');
  final withApks = ReleaseInfo(
    tag: 'v0.4.5-beta',
    url: releaseUrl,
    apks: {'arm64-v8a': arm, 'x86_64': x86},
  );

  late int fetches;
  late List<Uri> opened;
  late _FakeUpdater updater;
  late Object? fetchError;
  late List<String> abis;

  setUp(() {
    fetches = 0;
    opened = [];
    updater = _FakeUpdater();
    fetchError = null;
    abis = ['arm64-v8a', 'armeabi-v7a'];
  });

  UpdateService service({
    bool enabled = true,
    bool inApp = true,
    AppVersion? current = const AppVersion('0.4.4', '19'),
    ReleaseInfo? latest,
    String currentTag = '',
  }) => UpdateService(
    enabled: enabled,
    inAppSupported: inApp,
    appVersion: () async => current,
    fetchLatest: () async {
      fetches++;
      if (fetchError != null) throw fetchError!;
      return latest;
    },
    supportedAbis: () async => abis,
    updater: updater,
    openUrl: (uri) async {
      opened.add(uri);
      return true;
    },
    currentTag: currentTag,
  );

  Future<void> pump(WidgetTester tester, UpdateService s) async {
    final key = GlobalKey<NavigatorState>();
    await tester.pumpWidget(
      MaterialApp(
        navigatorKey: key,
        builder: (context, child) =>
            UpdateChecker(service: s, navigatorKey: key, child: child!),
        home: const Scaffold(body: Text('home')),
      ),
    );
    await tester.pumpAndSettle();
  }

  group('UpdateService.check', () {
    test('picks the first supported ABI with an asset', () async {
      abis = ['x86', 'x86_64', 'arm64-v8a'];
      final r = await service(latest: withApks).check();
      expect(r.status, UpdateCheckStatus.available);
      expect(r.apk, x86);
    });

    test('no ABI matches: update offered, but no APK', () async {
      abis = ['mips'];
      final r = await service(latest: withApks).check();
      expect(r.status, UpdateCheckStatus.available);
      expect(r.apk, isNull);
    });

    test('the platform cannot install: no APK', () async {
      final r = await service(latest: withApks, inApp: false).check();
      expect(r.status, UpdateCheckStatus.available);
      expect(r.apk, isNull);
    });

    test('statuses', () async {
      expect(
        (await service(enabled: false, latest: withApks).check()).status,
        UpdateCheckStatus.disabled,
      );
      expect(fetches, 0);
      expect(
        (await service(
          latest: ReleaseInfo(tag: 'v0.4.4-beta', url: releaseUrl),
        ).check()).status,
        UpdateCheckStatus.upToDate,
      );
      expect((await service().check()).status, UpdateCheckStatus.upToDate);
      fetchError = StateError('offline');
      expect((await service().check()).status, UpdateCheckStatus.failed);
      fetchError = null;
      expect(
        (await service(current: null).check()).status,
        UpdateCheckStatus.failed,
      );
    });

    test('alpha builds compare tags', () async {
      final next = ReleaseInfo(tag: 'v0.4.4-alpha.2', url: releaseUrl);
      expect(
        (await service(
          latest: next,
          currentTag: 'v0.4.4-alpha.1',
        ).check()).status,
        UpdateCheckStatus.available,
      );
      expect(
        (await service(latest: next).check()).status,
        UpdateCheckStatus.upToDate,
      );
    });
  });

  testWidgets('newer release: dialog with versions, link and Open GitHub', (
    tester,
  ) async {
    await pump(
      tester,
      service(
        latest: ReleaseInfo(tag: 'v0.4.5-beta', url: releaseUrl),
      ),
    );
    expect(find.byKey(const ValueKey('update-dialog')), findsOneWidget);
    expect(
      find.text('Version 0.4.5 is available. You have 0.4.4.'),
      findsOneWidget,
    );
    expect(find.text(releaseUrl.toString()), findsOneWidget);
    expect(find.byKey(const ValueKey('update-now')), findsNothing);

    await tester.tap(find.byKey(const ValueKey('update-open')));
    await tester.pumpAndSettle();
    expect(opened, [releaseUrl]);
    expect(find.byKey(const ValueKey('update-dialog')), findsNothing);
  });

  testWidgets('Later closes the dialog without opening anything', (
    tester,
  ) async {
    await pump(tester, service(latest: withApks));
    await tester.tap(find.text('Later'));
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey('update-dialog')), findsNothing);
    expect(opened, isEmpty);
  });

  testWidgets('same or older release: no dialog', (tester) async {
    await pump(
      tester,
      service(
        latest: ReleaseInfo(tag: 'v0.4.4-beta', url: releaseUrl),
      ),
    );
    expect(fetches, 1);
    expect(find.byKey(const ValueKey('update-dialog')), findsNothing);
  });

  testWidgets('lookup failed: no dialog', (tester) async {
    fetchError = StateError('offline');
    await pump(tester, service());
    expect(fetches, 1);
    expect(find.byKey(const ValueKey('update-dialog')), findsNothing);
  });

  testWidgets('disabled (dev builds): GitHub is not asked', (tester) async {
    await pump(tester, service(enabled: false, latest: withApks));
    expect(fetches, 0);
    expect(updater.cleanups, 0);
    expect(find.byKey(const ValueKey('update-dialog')), findsNothing);
  });

  group('in-app update (Android)', () {
    final now = find.byKey(const ValueKey('update-now'));

    testWidgets('Update now installs the APK for the device ABI', (
      tester,
    ) async {
      await pump(tester, service(latest: withApks));
      expect(updater.cleanups, 1, reason: 'old APKs removed at start');
      expect(find.byKey(const ValueKey('update-open')), findsOneWidget);
      await tester.tap(now);
      await tester.pump();
      expect(updater.started, [arm]);
      expect(find.byKey(const ValueKey('update-progress')), findsOneWidget);
      updater.events!.add(
        const ApkUpdateEvent(ApkUpdateStage.downloading, progress: 0.4),
      );
      await tester.pump();
      expect(find.text('Downloading… 40 %'), findsOneWidget);

      updater.events!.add(const ApkUpdateEvent(ApkUpdateStage.installing));
      await tester.pump();
      expect(find.byKey(const ValueKey('update-installing')), findsOneWidget);
      await updater.events!.close();
      await tester.pump();
      expect(
        find.byKey(const ValueKey('update-installing')),
        findsOneWidget,
        reason: 'the stream ending after installing is not an error',
      );
    });

    testWidgets('another ABI picks another asset', (tester) async {
      abis = ['x86_64'];
      await pump(tester, service(latest: withApks));
      await tester.tap(now);
      await tester.pump();
      expect(updater.started, [x86]);
    });

    testWidgets('no ABI match: plain GitHub dialog', (tester) async {
      abis = ['mips'];
      await pump(tester, service(latest: withApks));
      expect(now, findsNothing);
      expect(find.text('Open GitHub'), findsOneWidget);
    });

    testWidgets('installed: dialog closes', (tester) async {
      await pump(tester, service(latest: withApks));
      await tester.tap(now);
      await tester.pump();
      updater.events!.add(const ApkUpdateEvent(ApkUpdateStage.done));
      await tester.pumpAndSettle();
      expect(find.byKey(const ValueKey('update-dialog')), findsNothing);
    });

    testWidgets('Cancel stops the download and returns to the start', (
      tester,
    ) async {
      await pump(tester, service(latest: withApks));
      await tester.tap(now);
      await tester.pump();
      await tester.tap(find.byKey(const ValueKey('update-cancel')));
      await tester.pumpAndSettle();
      expect(updater.cancels, 1);
      expect(find.byKey(const ValueKey('update-progress')), findsNothing);
      expect(find.text('Update now'), findsOneWidget);
    });

    testWidgets('not allowed to install: explains, Try again restarts', (
      tester,
    ) async {
      await pump(tester, service(latest: withApks));
      await tester.tap(now);
      await tester.pump();
      updater.events!.add(const ApkUpdateEvent(ApkUpdateStage.needsPermission));
      await tester.pumpAndSettle();
      expect(
        find.byKey(const ValueKey('update-needs-permission')),
        findsOneWidget,
      );
      await tester.tap(find.text('Try again'));
      await tester.pump();
      expect(updater.started, [arm, arm]);
    });

    testWidgets('checksum error: message and GitHub fallback', (tester) async {
      await pump(tester, service(latest: withApks));
      await tester.tap(now);
      await tester.pump();
      updater.events!.add(
        const ApkUpdateEvent(
          ApkUpdateStage.failed,
          message: 'The download is damaged (checksum mismatch).',
        ),
      );
      await tester.pumpAndSettle();
      expect(find.textContaining('checksum mismatch'), findsOneWidget);
      await tester.tap(find.byKey(const ValueKey('update-open')));
      await tester.pumpAndSettle();
      expect(opened, [latestReleasePage]);
    });

    testWidgets('a stream that ends while downloading is a failure', (
      tester,
    ) async {
      await pump(tester, service(latest: withApks));
      await tester.tap(now);
      await tester.pump();
      await updater.events!.close();
      await tester.pumpAndSettle();
      expect(find.byKey(const ValueKey('update-error')), findsOneWidget);
    });

    testWidgets('other platforms keep the plain dialog', (tester) async {
      await pump(tester, service(latest: withApks, inApp: false));
      expect(now, findsNothing);
      expect(updater.cleanups, 0);
      expect(find.text('Open GitHub'), findsOneWidget);
    });
  });

  group('About page', () {
    Future<void> pumpAbout(WidgetTester tester, UpdateService s) async {
      SharedPreferences.setMockInitialValues({});
      final state = AppState(
        FakeDownloader(),
        Store(await SharedPreferences.getInstance()),
      );
      await tester.pumpWidget(GrabbitApp(state: state, updates: s));
      await tester.pumpAndSettle();
      // The start-up check may have opened the dialog; dismiss it.
      if (find.byKey(const ValueKey('update-dialog')).evaluate().isNotEmpty) {
        await tester.tap(find.text('Later'));
        await tester.pumpAndSettle();
      }
      await tester.tap(find.text('About'));
      await tester.pumpAndSettle();
    }

    testWidgets('shows version and channel', (tester) async {
      await pumpAbout(tester, service(enabled: false));
      expect(find.text('0.4.4 · ${channelLabel()}'), findsOneWidget);
    });

    test('channelLabel', () {
      expect(channelLabel('alpha', 'v0.1.0-alpha.1'), 'alpha.1');
      expect(channelLabel('alpha', 'v0.1.0-alpha'), 'alpha.1');
      expect(channelLabel('beta', 'v0.1.0-beta'), 'beta');
      expect(channelLabel('dev', ''), 'dev');
    });

    testWidgets('Check for updates: up to date', (tester) async {
      await pumpAbout(tester, service());
      await tester.tap(find.text('Check for updates'));
      await tester.pumpAndSettle();
      expect(find.text("You're up to date."), findsOneWidget);
    });

    testWidgets('Check for updates: failure', (tester) async {
      fetchError = StateError('offline');
      await pumpAbout(tester, service());
      await tester.tap(find.text('Check for updates'));
      await tester.pumpAndSettle();
      expect(find.textContaining("Couldn't check"), findsOneWidget);
    });

    testWidgets('Check for updates: available opens the dialog', (
      tester,
    ) async {
      await pumpAbout(tester, service(latest: withApks));
      expect(find.byKey(const ValueKey('update-dialog')), findsNothing);
      await tester.tap(find.text('Check for updates'));
      await tester.pumpAndSettle();
      expect(find.byKey(const ValueKey('update-dialog')), findsOneWidget);
      expect(find.byKey(const ValueKey('update-now')), findsOneWidget);
    });

    testWidgets('Check for updates: dev builds say so', (tester) async {
      await pumpAbout(tester, service(enabled: false));
      await tester.tap(find.text('Check for updates'));
      await tester.pumpAndSettle();
      expect(find.textContaining('off in dev builds'), findsOneWidget);
      expect(fetches, 0);
    });
  });
}
