import 'dart:async';

import 'package:flutter/material.dart';

import 'download_flow.dart';
import 'downloader.dart';
import 'models.dart';
import 'logo.dart';
import 'theme.dart';

/// Root of the share-target activity: transparent, dimmed, small card.
class ShareApp extends StatelessWidget {
  const ShareApp({super.key, required this.downloader, required this.loadSettings});
  final Downloader downloader;

  /// The default settings; only needed when Dart starts a download itself
  /// (Retry), so the pop-up doesn't wait for them to show up.
  final Future<AppSettings> Function() loadSettings;

  @override
  Widget build(BuildContext context) => MaterialApp(
        title: 'Grabbit',
        debugShowCheckedModeBanner: false,
        theme: buildTheme(Brightness.light),
        darkTheme: buildTheme(Brightness.dark),
        home: ShareDialog(downloader: downloader, loadSettings: loadSettings),
      );
}

class ShareDialog extends StatefulWidget {
  const ShareDialog({super.key, required this.downloader, required this.loadSettings});
  final Downloader downloader;
  final Future<AppSettings> Function() loadSettings;

  @override
  State<ShareDialog> createState() => _ShareDialogState();
}

class _ShareDialogState extends State<ShareDialog> {
  late final DownloadFlow flow = DownloadFlow(widget.downloader);
  String? _url;
  bool _noUrl = false;
  bool _expanded = false;

  /// Counts shares; a newer one takes the pop-up over (the older download
  /// keeps running natively and ends in History and a notification).
  int _generation = 0;

  @override
  void initState() {
    super.initState();
    widget.downloader.onShareChanged = _begin;
    _begin();
  }

  /// The native side has already started the download of the shared link
  /// (see docs/channel-contract.md); find it and follow it.
  Future<void> _begin() async {
    final generation = ++_generation;
    if (_noUrl || _expanded) {
      setState(() {
        _noUrl = false;
        _expanded = false;
      });
    }
    // Listen before asking, so no event of the task is missed in between.
    flow.prepare();
    ShareTask? task;
    try {
      task = await widget.downloader.getShareTask();
    } catch (_) {}
    if (!mounted || generation != _generation) return;
    final url = task?.url;
    if (url == null) {
      setState(() => _noUrl = true);
      return;
    }
    _url = url;
    await _run(attach: task);
  }

  Future<void> _run({ShareTask? attach}) async {
    final url = _url;
    if (url == null) return;
    final generation = _generation;
    final HistoryEntry? result;
    final taskId = attach?.taskId;
    if (taskId != null) {
      result = await flow.attach(taskId: taskId, url: url, last: attach?.event);
    } else {
      flow.prepare(url);
      AppSettings settings;
      try {
        settings = await widget.loadSettings();
      } catch (_) {
        settings = const AppSettings();
      }
      if (generation != _generation) return;
      // The default for this link's kind (YouTube, TikTok, Instagram, other).
      result = await flow.start(url, settings.forLink(url));
    }
    if (generation != _generation) return;
    if (result != null) {
      // notified: the pop-up was not on screen when the download ended, so
      // the native side posted a notification instead; just close.
      if (!flow.notified) {
        if (flow.copyFailed) {
          // A toast stays visible over the share sheet and doesn't hold it up.
          unawaited(widget.downloader.showToast(copyFailedText).catchError((Object _) {}));
        }
        try {
          if (result.isMulti) {
            await widget.downloader.shareFiles(
              [for (final f in result.files) f.path],
              [for (final f in result.files) f.mimeType],
            );
          } else {
            await widget.downloader.shareFile(result.path, result.mimeType);
          }
        } catch (_) {}
      }
      await widget.downloader.finish();
    } else if (flow.phase == FlowPhase.cancelled) {
      await widget.downloader.finish();
    }
  }

  Future<void> _cancel() async {
    final generation = _generation;
    await flow.cancel();
    // The cancelled event will end _run; also close if it never arrives.
    await Future<void>.delayed(const Duration(seconds: 2));
    if (generation == _generation && flow.phase == FlowPhase.running) {
      await widget.downloader.finish();
    }
  }

  @override
  void dispose() {
    widget.downloader.onShareChanged = null;
    flow.dispose();
    super.dispose();
  }

  void _retry() {
    setState(() => _expanded = false);
    _run();
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: flow,
      builder: (context, _) {
        final busy = !_noUrl && flow.phase != FlowPhase.error;
        return PopScope(
          // Back button never silently kills a running download.
          canPop: !busy,
          child: Scaffold(
            backgroundColor: Colors.transparent,
            body: Stack(
              children: [
                Positioned.fill(
                  child: GestureDetector(
                    behavior: HitTestBehavior.opaque,
                    // Tap outside: close only when nothing is running.
                    onTap: busy ? null : widget.downloader.finish,
                    child: const ColoredBox(color: Colors.black54),
                  ),
                ),
                Center(
                  child: Padding(
                    padding: const EdgeInsets.all(24),
                    child: ConstrainedBox(
                      constraints: const BoxConstraints(maxWidth: 360),
                      child: Card(
                        elevation: 6,
                        child: Padding(
                          padding: const EdgeInsets.all(20),
                          child: _content(context),
                        ),
                      ),
                    ),
                  ),
                ),
              ],
            ),
          ),
        );
      },
    );
  }

  Widget _content(BuildContext context) {
    final t = Theme.of(context);
    final header = Row(
      children: [
        const GrabbitLogo(),
        const SizedBox(width: 8),
        Text('Grabbit', style: t.textTheme.titleMedium),
      ],
    );

    if (_noUrl) {
      return Column(mainAxisSize: MainAxisSize.min, crossAxisAlignment: CrossAxisAlignment.start, children: [
        header,
        const SizedBox(height: 16),
        const Text("I couldn't find a link in what you shared. Share a video link and try again."),
        const SizedBox(height: 16),
        Align(
          alignment: Alignment.centerRight,
          child: FilledButton(onPressed: widget.downloader.finish, child: const Text('Close')),
        ),
      ]);
    }

    if (flow.phase == FlowPhase.error) {
      return Column(mainAxisSize: MainAxisSize.min, crossAxisAlignment: CrossAxisAlignment.start, children: [
        header,
        const SizedBox(height: 16),
        Text(friendlyError(flow.errorCode, url: _url)),
        if ((flow.errorMessage ?? '').isNotEmpty) ...[
          const SizedBox(height: 8),
          InkWell(
            onTap: () => setState(() => _expanded = !_expanded),
            child: Padding(
              padding: const EdgeInsets.symmetric(vertical: 4),
              child: Row(mainAxisSize: MainAxisSize.min, children: [
                Text('Details', style: t.textTheme.labelLarge),
                Icon(_expanded ? Icons.expand_less : Icons.expand_more),
              ]),
            ),
          ),
          if (_expanded)
            ConstrainedBox(
              constraints: const BoxConstraints(maxHeight: 140),
              child: SingleChildScrollView(
                child: SelectableText(flow.errorMessage!, style: t.textTheme.bodySmall),
              ),
            ),
        ],
        const SizedBox(height: 16),
        Row(mainAxisAlignment: MainAxisAlignment.end, children: [
          TextButton(onPressed: widget.downloader.finish, child: const Text('Close')),
          const SizedBox(width: 8),
          FilledButton(onPressed: _retry, child: const Text('Retry')),
        ]),
      ]);
    }

    final indeterminate = flow.progress < 0 || flow.state != DownloadState.running;
    return Column(mainAxisSize: MainAxisSize.min, crossAxisAlignment: CrossAxisAlignment.start, children: [
      header,
      if (flow.title != null) ...[
        const SizedBox(height: 12),
        Text(flow.title!, maxLines: 2, overflow: TextOverflow.ellipsis, style: t.textTheme.bodyLarge),
      ],
      const SizedBox(height: 16),
      LinearProgressIndicator(value: indeterminate ? null : (flow.progress / 100).clamp(0, 1)),
      const SizedBox(height: 8),
      Text(flow.statusText, style: t.textTheme.bodySmall),
      if (flow.isQueued) ...[
        const SizedBox(height: 8),
        Text(
          "It's in the queue. You can close this: Grabbit downloads it in the background, "
          'saves it to History and lets you know when it\'s done.',
          key: const Key('share-queued'),
          style: t.textTheme.bodySmall,
        ),
      ],
      const SizedBox(height: 12),
      Row(mainAxisAlignment: MainAxisAlignment.end, children: [
        if (flow.isQueued) ...[
          TextButton(onPressed: widget.downloader.finish, child: const Text('Close')),
          const SizedBox(width: 8),
        ],
        TextButton(onPressed: _cancel, child: const Text('Cancel')),
      ]),
    ]);
  }
}
