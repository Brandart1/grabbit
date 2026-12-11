/// Everything the update UI needs, injected through the constructor so tests
/// never touch the network or the platform.
library;

import 'package:dio/dio.dart';
import 'package:flutter/foundation.dart';

import 'apk_update.dart';
import 'app_update.dart';
import 'build_channel.dart';
import 'downloader.dart';
import 'url_opener.dart';

enum UpdateCheckStatus {
  /// Update checks are off (dev builds).
  disabled,
  upToDate,
  available,

  /// GitHub could not be reached or answered something unexpected.
  failed,
}

class UpdateCheckResult {
  const UpdateCheckResult(this.status, {this.current, this.release, this.apk});
  final UpdateCheckStatus status;
  final AppVersion? current;

  /// The newer release; set when [status] is [UpdateCheckStatus.available].
  final ReleaseInfo? release;

  /// The APK for this device the app may install itself; null when the
  /// platform can't, no asset matches the device's ABIs, or none is attached
  /// (the dialog then only links to GitHub).
  final ReleaseAsset? apk;
}

class UpdateService {
  const UpdateService({
    required this.enabled,
    required this.inAppSupported,
    required this.appVersion,
    required this.fetchLatest,
    required this.supportedAbis,
    required this.updater,
    required this.openUrl,
    this.currentTag = '',
  });

  /// The real thing: GitHub over [Dio], `ota_update`, native ABI list.
  factory UpdateService.production(Downloader downloader) => UpdateService(
    // Not in local dev builds: no release to compare against.
    enabled: buildChannel != 'dev',
    inAppSupported: defaultTargetPlatform == TargetPlatform.android,
    appVersion: readAppVersion,
    // Alpha builds (with their tag baked in) also get newer alphas of their
    // line; everything else only betas and stables.
    fetchLatest: () {
      final dio = Dio(BaseOptions(connectTimeout: const Duration(seconds: 10)));
      return buildChannel == 'alpha' && buildTag.isNotEmpty
          ? fetchAlphaUpdate(dio, buildTag)
          : fetchLatestRelease(dio);
    },
    supportedAbis: downloader.getSupportedAbis,
    updater: const OtaApkUpdater(),
    openUrl: openExternal,
    currentTag: buildChannel == 'alpha' ? buildTag : '',
  );

  /// Never checks or installs anything.
  const UpdateService.disabled()
    : enabled = false,
      inAppSupported = false,
      appVersion = readAppVersion,
      fetchLatest = _none,
      supportedAbis = _noAbis,
      updater = const OtaApkUpdater(),
      openUrl = _noOpen,
      currentTag = '';

  final bool enabled;
  final bool inAppSupported;
  final Future<AppVersion?> Function() appVersion;

  /// Newest release offered to this build; throws when GitHub fails.
  final Future<ReleaseInfo?> Function() fetchLatest;

  /// The device's ABIs, most preferred first.
  final Future<List<String>> Function() supportedAbis;
  final ApkUpdater updater;
  final Future<bool> Function(Uri) openUrl;

  /// Tag of an alpha build, empty for beta and stable builds.
  final String currentTag;

  /// Looks for a newer release. Never throws.
  Future<UpdateCheckResult> check() async {
    if (!enabled) return const UpdateCheckResult(UpdateCheckStatus.disabled);
    final current = await appVersion();
    if (current == null) {
      return const UpdateCheckResult(UpdateCheckStatus.failed);
    }
    final ReleaseInfo? latest;
    try {
      latest = await fetchLatest();
    } catch (_) {
      return UpdateCheckResult(UpdateCheckStatus.failed, current: current);
    }
    if (latest == null ||
        !isUpdate(latest.tag, current.version, currentTag: currentTag)) {
      return UpdateCheckResult(UpdateCheckStatus.upToDate, current: current);
    }
    ReleaseAsset? apk;
    if (inAppSupported) {
      try {
        apk = latest.apkFor(await supportedAbis());
      } catch (_) {}
    }
    return UpdateCheckResult(
      UpdateCheckStatus.available,
      current: current,
      release: latest,
      apk: apk,
    );
  }
}

Future<ReleaseInfo?> _none() async => null;
Future<List<String>> _noAbis() async => const [];
Future<bool> _noOpen(Uri _) async => false;
