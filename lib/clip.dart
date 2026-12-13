/// A section of a video, in milliseconds (end exclusive).
///
/// Same rules as the native `ClipRange` (Clips.kt): start ≥ 0 and at least
/// [minClipMs] long.
class ClipRange {
  const ClipRange(this.startMs, this.endMs);

  final int startMs;
  final int endMs;

  int get durationMs => endMs - startMs;

  bool get isValid => startMs >= 0 && durationMs >= minClipMs;

  /// "0:42–1:10".
  String get label => '${formatClock(startMs)}–${formatClock(endMs)}';

  @override
  bool operator ==(Object other) =>
      other is ClipRange && other.startMs == startMs && other.endMs == endMs;

  @override
  int get hashCode => Object.hash(startMs, endMs);

  @override
  String toString() => 'ClipRange($label)';
}

/// Shortest section (1 s).
const minClipMs = 1000;

/// A video needs to be at least this long to cut a section from it.
const minSectionVideoMs = 2 * minClipMs;

/// "0:05", "1:10", "1:02:03" (seconds rounded down).
String formatClock(int ms) {
  final total = (ms < 0 ? 0 : ms) ~/ 1000;
  final h = total ~/ 3600;
  final m = (total % 3600) ~/ 60;
  final s = total % 60;
  String two(int v) => v.toString().padLeft(2, '0');
  return h > 0 ? '$h:${two(m)}:${two(s)}' : '$m:${two(s)}';
}

/// Which slider handle was moved.
enum ClipHandle { start, end }

/// Applies a slider move to [old]: rounds to whole seconds, keeps the range
/// inside [durationMs] and at least [minClipMs] long. The handle that was
/// dragged ([moved]) wins; the other one is pushed if needed.
ClipRange adjustClip({
  required ClipRange old,
  required double startMs,
  required double endMs,
  required int durationMs,
}) {
  int round(double v) => ((v / 1000).round() * 1000).clamp(0, durationMs);
  var s = startMs <= 0 ? 0 : round(startMs);
  var e = endMs >= durationMs ? durationMs : round(endMs);
  final moved = movedHandle(old, startMs, endMs);
  if (e - s < minClipMs) {
    if (moved == ClipHandle.start) {
      s = e - minClipMs;
      if (s < 0) {
        s = 0;
        e = minClipMs;
      }
    } else {
      e = s + minClipMs;
      if (e > durationMs) {
        e = durationMs;
        s = durationMs - minClipMs;
      }
    }
  }
  return ClipRange(s, e);
}

/// The handle whose value changed more between [old] and the new values.
ClipHandle movedHandle(ClipRange old, double startMs, double endMs) =>
    (startMs - old.startMs).abs() >= (endMs - old.endMs).abs() ? ClipHandle.start : ClipHandle.end;
