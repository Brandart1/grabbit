import 'dart:async';

import 'package:flutter/material.dart';

import 'downloader.dart';

/// "Share a smaller copy": a dialog that has the native side make a copy of the
/// finished video at [path] for messaging (H.264/AAC MP4, about 100 MB at most, up to
/// 1080p; see `SmallCopy` in Kotlin) — fetched again from the site in a size that fits
/// when the video has a YouTube/TikTok/Instagram link, else re-encoded —, shows the
/// progress with Cancel, then opens the share sheet with the copy. The original stays as it is; the copy is kept next to it, so
/// a second share is instant.
Future<void> shareSmallerCopy(BuildContext context, Downloader downloader, {required String path, String? title}) =>
    showDialog<void>(
      context: context,
      barrierDismissible: false,
      builder: (_) => SmallCopyDialog(downloader: downloader, path: path, title: title),
    );

class SmallCopyDialog extends StatefulWidget {
  const SmallCopyDialog({super.key, required this.downloader, required this.path, this.title});
  final Downloader downloader;
  final String path;
  final String? title;

  @override
  State<SmallCopyDialog> createState() => _SmallCopyDialogState();
}

class _SmallCopyDialogState extends State<SmallCopyDialog> {
  StreamSubscription<DownloadEvent>? _sub;
  String? _taskId;
  final _early = <DownloadEvent>[];
  double _progress = -1;
  DownloadState _state = DownloadState.queued;
  bool _overTarget = false;
  int _expectedBytes = 0;
  String? _error;
  bool _cancelling = false;

  @override
  void initState() {
    super.initState();
    // Listen first, so no event is missed before the task id is known.
    _sub = widget.downloader.events.listen(_onEvent, onError: (Object _) {});
    _start();
  }

  Future<void> _start() async {
    try {
      final id = await widget.downloader.startSmallCopy(widget.path, title: widget.title);
      if (!mounted) return;
      _taskId = id;
      for (final e in List.of(_early)) {
        _onEvent(e);
      }
      _early.clear();
    } catch (_) {
      if (mounted) setState(() => _error = "This video isn't on the phone anymore.");
    }
  }

  void _onEvent(DownloadEvent e) {
    if (_taskId == null) {
      _early.add(e);
      return;
    }
    if (e.taskId != _taskId || !mounted) return;
    switch (e.state) {
      case DownloadState.done:
        final file = e.filePath;
        // notified: the app was left meanwhile and a notification offers the share.
        if (file != null && !e.notified) unawaited(widget.downloader.shareFile(file, e.mimeType ?? 'video/mp4'));
        if (e.overTarget || _overTarget) {
          ScaffoldMessenger.maybeOf(context)?.showSnackBar(SnackBar(content: Text(overTargetText(e.expectedBytes > 0 ? e.expectedBytes : _expectedBytes))));
        }
        Navigator.of(context).pop();
      case DownloadState.cancelled:
        Navigator.of(context).pop();
      case DownloadState.error:
        setState(() => _error = e.errorCode == 'file_missing'
            ? "This video isn't on the phone anymore."
            : "This phone couldn't make a smaller copy of this video.");
      default:
        setState(() {
          _progress = e.progress;
          _state = e.state;
          _overTarget = e.overTarget;
          if (e.expectedBytes > 0) _expectedBytes = e.expectedBytes;
        });
    }
  }

  Future<void> _cancel() async {
    final id = _taskId;
    if (id == null) return Navigator.of(context).pop();
    setState(() => _cancelling = true);
    try {
      await widget.downloader.cancelDownload(id);
    } catch (_) {
      if (mounted) Navigator.of(context).pop();
    }
  }

  String _stepText() => switch (_state) {
        DownloadState.fetching => 'Finding a smaller version',
        DownloadState.running => 'Downloading a smaller version',
        DownloadState.clipping => 'Cutting the section',
        DownloadState.processing => 'Finishing',
        _ => 'Making a copy for messaging',
      };

  @override
  void dispose() {
    _sub?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final t = Theme.of(context);
    return AlertDialog(
      key: const Key('small-copy-dialog'),
      title: const Text('Smaller copy'),
      content: Column(mainAxisSize: MainAxisSize.min, crossAxisAlignment: CrossAxisAlignment.start, children: [
        if (widget.title != null) ...[
          Text(widget.title!, maxLines: 2, overflow: TextOverflow.ellipsis),
          const SizedBox(height: 12),
        ],
        if (_error != null)
          Text(_error!, key: const Key('small-copy-error'))
        else ...[
          LinearProgressIndicator(value: _progress < 0 ? null : (_progress / 100).clamp(0, 1)),
          const SizedBox(height: 8),
          Text(
            _progress < 0 ? '${_stepText()}…' : '${_stepText()}… ${_progress.round()} %',
            key: const Key('small-copy-step'),
            style: t.textTheme.bodySmall,
          ),
          if (_overTarget) ...[
            const SizedBox(height: 8),
            Text(overTargetText(_expectedBytes), key: const Key('small-copy-over'), style: t.textTheme.bodySmall),
          ],
          const SizedBox(height: 8),
          Text(
            'Up to about 100 MB as MP4, so messengers send it quickly. The original stays as it is.',
            style: t.textTheme.bodySmall,
          ),
        ],
      ]),
      actions: [
        if (_error != null)
          TextButton(onPressed: () => Navigator.of(context).pop(), child: const Text('Close'))
        else
          TextButton(onPressed: _cancelling ? null : _cancel, child: const Text('Cancel')),
      ],
    );
  }
}

/// Shown when a video is too long for the target even at 360p.
String overTargetText(int bytes) {
  final size = bytes > 0 ? 'about ${(bytes / 1e6).round()} MB' : 'larger than 100 MB';
  return 'This video is too long for 100 MB: the copy will be $size (360p).';
}
