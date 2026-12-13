import 'dart:async';

import 'package:flutter/material.dart';

import 'clip.dart';
import 'frame_preview.dart';
import 'video_info.dart';

/// How long the preview waits for the slider to rest before seeking.
const previewDebounce = Duration(milliseconds: 150);

/// RangeSlider for a section plus a still frame of the handle being dragged.
class ClipPicker extends StatefulWidget {
  const ClipPicker({
    super.key,
    required this.info,
    required this.value,
    required this.onChanged,
    required this.previews,
    this.enabled = true,
  });

  /// Must have a known duration ([VideoInfo.canSection]).
  final VideoInfo info;
  final ClipRange value;
  final ValueChanged<ClipRange> onChanged;
  final FramePreviewFactory previews;
  final bool enabled;

  @override
  State<ClipPicker> createState() => _ClipPickerState();
}

class _ClipPickerState extends State<ClipPicker> {
  late FramePreview _preview;
  ClipHandle _handle = ClipHandle.start;
  Timer? _debounce;

  int get _duration => widget.info.durationMs!;

  @override
  void initState() {
    super.initState();
    _open();
  }

  void _open() {
    _preview = widget.previews(widget.info)..addListener(_onPreview);
    _schedule(Duration(milliseconds: widget.value.startMs));
  }

  @override
  void didUpdateWidget(ClipPicker old) {
    super.didUpdateWidget(old);
    if (old.info.url != widget.info.url || old.info.previewUrl != widget.info.previewUrl) {
      _preview
        ..removeListener(_onPreview)
        ..dispose();
      _handle = ClipHandle.start;
      _open();
    }
  }

  void _onPreview() {
    if (mounted) setState(() {});
  }

  void _schedule(Duration position) {
    _debounce?.cancel();
    _debounce = Timer(previewDebounce, () => _preview.seek(position));
  }

  void _changed(RangeValues v) {
    final old = widget.value;
    final next = adjustClip(old: old, startMs: v.start, endMs: v.end, durationMs: _duration);
    final handle = movedHandle(old, v.start, v.end);
    if (handle != _handle) setState(() => _handle = handle);
    if (next != old) widget.onChanged(next);
    _schedule(Duration(milliseconds: handle == ClipHandle.start ? next.startMs : next.endMs));
  }

  @override
  void dispose() {
    _debounce?.cancel();
    _preview
      ..removeListener(_onPreview)
      ..dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final t = Theme.of(context);
    final v = widget.value;
    final atMs = _handle == ClipHandle.start ? v.startMs : v.endMs;
    final thumb = widget.info.thumbnailUrl;
    return Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
      ClipRRect(
        borderRadius: BorderRadius.circular(12),
        child: AspectRatio(
          aspectRatio: 16 / 9,
          child: ColoredBox(
            color: Colors.black,
            child: Stack(fit: StackFit.expand, children: [
              // The thumbnail stays underneath: it shows while the preview loads
              // and when it can't load at all.
              if (thumb != null && !_preview.ready)
                Image.network(
                  thumb,
                  key: const Key('clip-thumbnail'),
                  fit: BoxFit.contain,
                  errorBuilder: (_, _, _) => const Icon(Icons.movie, color: Colors.white54, size: 48),
                ),
              if (thumb == null && !_preview.ready) const Icon(Icons.movie, color: Colors.white54, size: 48),
              if (_preview.ready) KeyedSubtree(key: const Key('clip-preview'), child: _preview.build(context)),
              if (!_preview.ready && !_preview.failed)
                const Align(
                  alignment: Alignment.topRight,
                  child: Padding(
                    padding: EdgeInsets.all(8),
                    child: SizedBox(width: 16, height: 16, child: CircularProgressIndicator(strokeWidth: 2)),
                  ),
                ),
              Positioned(
                left: 8,
                bottom: 8,
                child: DecoratedBox(
                  decoration: BoxDecoration(color: Colors.black54, borderRadius: BorderRadius.circular(6)),
                  child: Padding(
                    padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
                    child: Text(
                      '${_handle == ClipHandle.start ? 'Start' : 'End'} ${formatClock(atMs)}',
                      key: const Key('clip-preview-label'),
                      style: const TextStyle(color: Colors.white),
                    ),
                  ),
                ),
              ),
            ]),
          ),
        ),
      ),
      if (_preview.failed)
        Padding(
          padding: const EdgeInsets.only(top: 4),
          child: Text("Preview isn't available for this video.", style: t.textTheme.bodySmall),
        ),
      RangeSlider(
        key: const Key('clip-slider'),
        min: 0,
        max: _duration.toDouble(),
        values: RangeValues(v.startMs.toDouble(), v.endMs.toDouble()),
        labels: RangeLabels(formatClock(v.startMs), formatClock(v.endMs)),
        onChanged: widget.enabled ? _changed : null,
      ),
      Padding(
        padding: const EdgeInsets.symmetric(horizontal: 16),
        child: Row(children: [
          Text(formatClock(v.startMs), key: const Key('clip-start')),
          Expanded(
            child: Text(
              '${formatClock(v.durationMs)} selected',
              textAlign: TextAlign.center,
              style: t.textTheme.bodySmall,
            ),
          ),
          Text(formatClock(v.endMs), key: const Key('clip-end')),
        ]),
      ),
    ]);
  }
}
