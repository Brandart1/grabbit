import 'clip.dart';
import 'models.dart';
import 'video_info.dart';

/// A grab bigger than this (at the chosen quality) gets the hint: about 10 min at
/// ~20 Mbit/s, a typical mobile download speed. Decimal bytes, like the sizes shown.
const largeGrabBytes = 1500 * 1000 * 1000;

/// What the Grab page says about a large grab: its estimated size at the chosen
/// quality and at Best, which is offered instead.
class SizeHint {
  const SizeHint({required this.quality, required this.bytes, required this.bestBytes});

  final Quality quality;
  final int bytes;
  final int bestBytes;

  String get message =>
      "About ${formatBytes(bytes)} at ${shortQualityName(quality)} — this can take a long time. "
      "'Best' is about ${formatBytes(bestBytes)}.";
}

/// The hint for grabbing [info] as [choice] ([section] null = the full video), or
/// null. Only for video, once the info has size estimates, when the grab is larger
/// than [largeGrabBytes] and Best would be at most half of it (Best itself never
/// gets one: there is nothing smaller to suggest that keeps the quality).
SizeHint? sizeHintFor(VideoInfo? info, AppSettings choice, {ClipRange? section}) {
  if (info == null || choice.format.isAudio || choice.quality == Quality.best) return null;
  final full = info.sizeAt(choice.quality);
  final fullBest = info.sizeAt(Quality.best);
  if (full == null || fullBest == null) return null;
  var share = 1.0;
  if (section != null) {
    final d = info.durationMs;
    if (d == null || d <= 0) return null;
    share = (section.durationMs / d).clamp(0.0, 1.0);
  }
  final bytes = (full * share).round();
  final bestBytes = (fullBest * share).round();
  if (bytes <= largeGrabBytes || bestBytes * 2 > bytes) return null;
  return SizeHint(quality: choice.quality, bytes: bytes, bestBytes: bestBytes);
}

/// "9 GB", "1.4 GB", "850 MB" (decimal units).
String formatBytes(int bytes) {
  if (bytes >= 10e9) return '${(bytes / 1e9).round()} GB';
  if (bytes >= 1e9) return '${(bytes / 1e9).toStringAsFixed(1).replaceAll('.0', '')} GB';
  if (bytes >= 1e6) return '${(bytes / 1e6).round()} MB';
  return '${(bytes / 1e3).ceil()} KB';
}

/// The quality's name inside a sentence: "Max", "1080p", "720p", "Smallest".
String shortQualityName(Quality q) => switch (q) {
      Quality.max => 'Max',
      Quality.best => 'Best',
      Quality.p1080 => '1080p',
      Quality.p720 => '720p',
      Quality.smallest => 'Smallest',
    };
