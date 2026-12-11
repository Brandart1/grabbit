import 'package:flutter/material.dart';

import 'download_flow.dart';
import 'downloader.dart';
import 'models.dart';
import 'store.dart';
import 'theme.dart';

/// Root of the share-target activity: transparent, dimmed, small card.
class ShareApp extends StatelessWidget {
  const ShareApp({super.key, required this.downloader, required this.store});
  final Downloader downloader;
  final Store store;

  @override
  Widget build(BuildContext context) => MaterialApp(
        title: 'Grabbit',
        debugShowCheckedModeBanner: false,
        theme: buildTheme(Brightness.light),
        darkTheme: buildTheme(Brightness.dark),
        home: ShareDialog(downloader: downloader, store: store),
      );
}

class ShareDialog extends StatefulWidget {
  const ShareDialog({super.key, required this.downloader, required this.store});
  final Downloader downloader;
  final Store store;

  @override
  State<ShareDialog> createState() => _ShareDialogState();
}

class _ShareDialogState extends State<ShareDialog> {
  late final DownloadFlow flow = DownloadFlow(widget.downloader, widget.store);
  String? _url;
  bool _noUrl = false;
  bool _expanded = false;

  @override
  void initState() {
    super.initState();
    _begin();
  }

  Future<void> _begin() async {
    String? text;
    try {
      text = await widget.downloader.getSharedText();
    } catch (_) {}
    final url = extractUrl(text);
    if (!mounted) return;
    if (url == null) {
      setState(() => _noUrl = true);
      return;
    }
    _url = url;
    await _run();
  }

  Future<void> _run() async {
    final url = _url;
    if (url == null) return;
    final result = await flow.start(url, widget.store.loadSettings());
    if (result != null) {
      try {
        await widget.downloader.shareFile(result.path, result.mimeType);
      } catch (_) {}
      await widget.downloader.finish();
    } else if (flow.phase == FlowPhase.cancelled) {
      await widget.downloader.finish();
    }
  }

  Future<void> _cancel() async {
    await flow.cancel();
    // The cancelled event will end _run; also close if it never arrives.
    await Future<void>.delayed(const Duration(seconds: 2));
    if (flow.phase == FlowPhase.running) await widget.downloader.finish();
  }

  @override
  void dispose() {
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
        const Icon(Icons.cruelty_free, color: carrot),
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
        Text(friendlyError(flow.errorCode)),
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

    final indeterminate = flow.progress < 0 || flow.state == DownloadState.processing;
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
      const SizedBox(height: 12),
      Align(
        alignment: Alignment.centerRight,
        child: TextButton(onPressed: _cancel, child: const Text('Cancel')),
      ),
    ]);
  }
}
