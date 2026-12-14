import 'dart:async';
import 'dart:io';

import 'logo.dart';
import 'package:flutter/material.dart';
import 'package:url_launcher/url_launcher.dart';

import 'app_state.dart';
import 'app_update.dart';
import 'build_channel.dart';
import 'clip.dart';
import 'clip_picker.dart';
import 'clipboard_offer.dart';
import 'download_flow.dart';
import 'downloader.dart';
import 'models.dart';
import 'size_hint.dart';
import 'theme.dart';
import 'update_check.dart';
import 'update_service.dart';
import 'video_info.dart';

/// Wait this long after the link field changes before asking for video info.
const infoDebounce = Duration(milliseconds: 600);

class GrabbitApp extends StatefulWidget {
  const GrabbitApp({super.key, required this.state, required this.updates});
  final AppState state;
  final UpdateService updates;

  @override
  State<GrabbitApp> createState() => _GrabbitAppState();
}

class _GrabbitAppState extends State<GrabbitApp> {
  final _navigatorKey = GlobalKey<NavigatorState>();

  @override
  Widget build(BuildContext context) => MaterialApp(
        title: 'Grabbit',
        debugShowCheckedModeBanner: false,
        theme: buildTheme(Brightness.light),
        darkTheme: buildTheme(Brightness.dark),
        navigatorKey: _navigatorKey,
        builder: (context, child) => UpdateChecker(
          service: widget.updates,
          navigatorKey: _navigatorKey,
          child: child!,
        ),
        home: HomeScreen(state: widget.state, updates: widget.updates),
      );
}

class HomeScreen extends StatefulWidget {
  const HomeScreen({super.key, required this.state, required this.updates});
  final AppState state;
  final UpdateService updates;

  @override
  State<HomeScreen> createState() => _HomeScreenState();
}

class _HomeScreenState extends State<HomeScreen> with WidgetsBindingObserver {
  int _index = 0;

  @override
  void didChangeAppLifecycleState(AppLifecycleState s) {
    // A download may have finished (and been added to the history) while we were away.
    if (s == AppLifecycleState.resumed) widget.state.reloadHistory();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    widget.state.autoUpdateYtDlp();
  }

  @override
  Widget build(BuildContext context) {
    final s = widget.state;
    final pages = [
      GrabPage(state: s, active: _index == 0),
      HistoryPage(state: s),
      SettingsPage(state: s),
      AboutPage(updates: widget.updates),
    ];
    return Scaffold(
      appBar: AppBar(
        title: const Row(mainAxisSize: MainAxisSize.min, children: [
          GrabbitLogo(),
          SizedBox(width: 8),
          Text('Grabbit'),
        ]),
      ),
      body: IndexedStack(index: _index, children: pages),
      bottomNavigationBar: NavigationBar(
        selectedIndex: _index,
        onDestinationSelected: (i) => setState(() => _index = i),
        destinations: const [
          NavigationDestination(icon: Icon(Icons.download_outlined), selectedIcon: Icon(Icons.download), label: 'Grab'),
          NavigationDestination(icon: Icon(Icons.history), label: 'History'),
          NavigationDestination(icon: Icon(Icons.settings_outlined), selectedIcon: Icon(Icons.settings), label: 'Settings'),
          NavigationDestination(icon: Icon(Icons.info_outline), selectedIcon: Icon(Icons.info), label: 'About'),
        ],
      ),
    );
  }
}

// ---------------------------------------------------------------- Grab

class GrabPage extends StatefulWidget {
  const GrabPage({super.key, required this.state, this.active = true});
  final AppState state;

  /// The Grab tab is the one on screen (a copied link is only offered then).
  final bool active;

  @override
  State<GrabPage> createState() => _GrabPageState();
}

class _GrabPageState extends State<GrabPage> with WidgetsBindingObserver {
  final _controller = TextEditingController();
  late final DownloadFlow _flow = DownloadFlow(widget.state.downloader);
  String? _hint;
  bool _expanded = false;
  // Per-grab choice; null = the default from Settings (for the link's kind).
  VideoFormat? _format;
  Quality? _quality;
  ImageFormat? _imageFormat;

  // Video info of the link in the field (for the section picker).
  String? _infoUrl;
  VideoInfo? _info;
  bool _infoLoading = false;
  bool _infoFailed = false;
  Timer? _infoTimer;

  // Full video (false) or a section (true), and the chosen section.
  bool _section = false;
  ClipRange? _range;

  // A copied link offered in a banner, and whether the clipboard is still to be
  // looked at since the app came to the foreground (once per return, see
  // [ClipboardReader]).
  String? _offer;
  bool _clipboardPending = true;

  @override
  void initState() {
    super.initState();
    _controller.addListener(_onLinkChanged);
    WidgetsBinding.instance.addObserver(this);
    // Started in the foreground: look once the first frame is up (the window has focus).
    WidgetsBinding.instance.addPostFrameCallback((_) {
      final s = WidgetsBinding.instance.lifecycleState;
      if (s == null || s == AppLifecycleState.resumed) _checkClipboard();
    });
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState s) {
    // Flutter reports "resumed" on Android only once the window has focus, which
    // Android 10+ requires for reading the clipboard. "inactive" alone (notification
    // shade, a dialog of another app) is no new visit, so it doesn't read again.
    if (s == AppLifecycleState.hidden || s == AppLifecycleState.paused) _clipboardPending = true;
    if (s == AppLifecycleState.resumed) _checkClipboard();
  }

  @override
  void didUpdateWidget(GrabPage old) {
    super.didUpdateWidget(old);
    // Came back on another tab, then switched to Grab: look now (still once).
    if (widget.active && !old.active) _checkClipboard();
  }

  Future<void> _checkClipboard() async {
    if (!_clipboardPending || !widget.active || !mounted) return;
    final st = widget.state;
    if (!st.settings.clipboardCheck) return;
    _clipboardPending = false;
    if (!await st.clipboard.hasText()) return;
    final text = await st.clipboard.readText();
    if (!mounted) return;
    final url = clipboardOffer(text, last: st.store.lastClipboardLink, current: extractUrl(_controller.text));
    if (url == null) return;
    unawaited(st.store.setLastClipboardLink(url));
    setState(() => _offer = url);
  }

  void _grabOffer() {
    final url = _offer;
    if (url == null) return;
    _controller.text = url;
    setState(() => _offer = null);
    _grab();
  }

  bool get _canSection => _info?.canSection == true && _info!.url == _infoUrl;

  /// The link's kind; its defaults are preselected.
  LinkKind get _kind => linkKindOf(_infoUrl ?? '');

  /// A post with pictures (Instagram post or TikTok photo slideshow; known once its
  /// info has loaded): the format
  /// choice becomes JPG / PNG / WebP.
  bool get _imagePost => _info?.isImagePost == true && _info!.url == _infoUrl;

  void _onLinkChanged() {
    final url = extractUrl(_controller.text);
    if (url != null && url == _offer) setState(() => _offer = null);
    if (url == _infoUrl) return;
    _infoTimer?.cancel();
    setState(() {
      _infoUrl = url;
      _info = null;
      _infoFailed = false;
      _infoLoading = url != null;
      _section = false;
      _range = null;
    });
    if (url != null) _infoTimer = Timer(infoDebounce, () => _loadInfo(url));
  }

  Future<void> _loadInfo(String url) async {
    try {
      final info = await widget.state.info.getInfo(url);
      if (!mounted || url != _infoUrl) return;
      setState(() {
        _info = info;
        _infoLoading = false;
      });
    } on VideoInfoException catch (e) {
      // "cancelled": a newer link replaced this one; its own call reports.
      if (!mounted || url != _infoUrl || e.code == 'cancelled') return;
      setState(() {
        _infoLoading = false;
        _infoFailed = true;
      });
    } catch (_) {
      if (!mounted || url != _infoUrl) return;
      setState(() {
        _infoLoading = false;
        _infoFailed = true;
      });
    }
  }

  AppSettings get _choice {
    final base = widget.state.settings.forKind(_kind.videoKind);
    return base.copyWith(
      format: _format ?? base.format,
      quality: _quality ?? base.quality,
      imageFormat: _imageFormat ?? base.imageFormat,
    );
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _infoTimer?.cancel();
    _controller.dispose();
    _flow.dispose();
    super.dispose();
  }

  Future<void> _grab() async {
    final url = extractUrl(_controller.text);
    if (url == null) {
      setState(() => _hint = "That doesn't look like a link. Paste one that starts with https://");
      return;
    }
    setState(() {
      _hint = null;
      _expanded = false;
    });
    FocusManager.instance.primaryFocus?.unfocus();
    // A grabbed link is not offered from the clipboard afterwards.
    unawaited(widget.state.store.setLastClipboardLink(url));
    final clip = _section && _canSection && url == _info!.url ? _range : null;
    await _flow.start(url, _choice, clip: clip);
    widget.state.reloadHistory();
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: _flow,
      builder: (context, _) => ListView(
        padding: const EdgeInsets.all(16),
        children: [
          if (_offer != null) ...[
            _offerBanner(context, _offer!),
            const SizedBox(height: 12),
          ],
          TextField(
            controller: _controller,
            keyboardType: TextInputType.url,
            decoration: InputDecoration(
              labelText: 'Paste a video link',
              hintText: 'https://…',
              border: const OutlineInputBorder(),
              errorText: _hint,
              suffixIcon: IconButton(
                tooltip: 'Clear',
                icon: const Icon(Icons.clear),
                onPressed: _controller.clear,
              ),
            ),
            onSubmitted: (_) => _grab(),
          ),
          if (_infoUrl != null) ...[
            const SizedBox(height: 12),
            _infoCard(context),
          ],
          const SizedBox(height: 16),
          _formatPicker(context),
          const SizedBox(height: 16),
          _partPicker(context),
          ..._sizeHint(context),
          const SizedBox(height: 16),
          FilledButton.icon(
            // Also while a grab runs: the next one waits in the queue.
            onPressed: _grab,
            icon: const Icon(Icons.download),
            label: const Text('Grab'),
          ),
          const SizedBox(height: 24),
          _status(context),
          ListenableBuilder(listenable: widget.state, builder: (context, _) => _queue(context)),
        ],
      ),
    );
  }

  /// The other waiting and running downloads (the one above is not repeated), each
  /// with its progress and Cancel. Empty when there are none.
  Widget _queue(BuildContext context) {
    final t = Theme.of(context);
    final others = widget.state.activeDownloads.where((e) => e.taskId != _flow.taskId).toList();
    if (others.isEmpty) return const SizedBox.shrink();
    final waiting = others.where((e) => e.state == DownloadState.queued && e.waiting).length;
    return Padding(
      padding: const EdgeInsets.only(top: 16),
      child: Card(
        key: const Key('queue-list'),
        child: Padding(
          padding: const EdgeInsets.symmetric(vertical: 8),
          child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 4, 16, 0),
              child: Text(others.length == 1 ? 'Also in progress' : 'Also in progress (${others.length})',
                  style: t.textTheme.titleSmall),
            ),
            if (waiting > 0)
              Padding(
                padding: const EdgeInsets.fromLTRB(16, 2, 16, 4),
                child: Text('Grabbit downloads $maxParallelDownloads at a time; the others wait their turn.',
                    style: t.textTheme.bodySmall),
              ),
            for (final e in others)
              ListTile(
                key: Key('queue-${e.taskId}'),
                title: Text(e.title ?? hostOf(e.url ?? ''), maxLines: 1, overflow: TextOverflow.ellipsis),
                subtitle: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                  const SizedBox(height: 4),
                  LinearProgressIndicator(
                    value: e.state == DownloadState.queued
                        ? 0
                        : e.progress < 0
                            ? null
                            : (e.progress / 100).clamp(0, 1),
                  ),
                  const SizedBox(height: 4),
                  Text(queueStatusText(e)),
                ]),
                trailing: IconButton(
                  tooltip: 'Cancel',
                  icon: const Icon(Icons.close),
                  onPressed: () => widget.state.downloader.cancelDownload(e.taskId),
                ),
              ),
          ]),
        ),
      ),
    );
  }

  /// "Grab copied link?" with Grab and Dismiss, above the field (like a suggestion
  /// chip: nothing is filled in or started until the user taps Grab).
  Widget _offerBanner(BuildContext context, String url) {
    final t = Theme.of(context);
    return Card(
      key: const Key('clipboard-offer'),
      margin: EdgeInsets.zero,
      color: t.colorScheme.secondaryContainer,
      child: Padding(
        padding: const EdgeInsets.fromLTRB(16, 12, 8, 4),
        child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
          Row(children: [
            Icon(Icons.content_paste, color: t.colorScheme.onSecondaryContainer),
            const SizedBox(width: 12),
            Expanded(
              child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
                Text('Grab copied link?', style: t.textTheme.titleSmall),
                Text(shortLink(url), style: t.textTheme.bodySmall, maxLines: 1, overflow: TextOverflow.ellipsis),
              ]),
            ),
          ]),
          Row(mainAxisAlignment: MainAxisAlignment.end, children: [
            TextButton(
              key: const Key('clipboard-dismiss'),
              onPressed: () => setState(() => _offer = null),
              child: const Text('Dismiss'),
            ),
            const SizedBox(width: 8),
            FilledButton.tonal(
              key: const Key('clipboard-grab'),
              onPressed: _grabOffer,
              child: const Text('Grab'),
            ),
          ]),
        ]),
      ),
    );
  }

  Widget _formatPicker(BuildContext context) {
    final t = Theme.of(context);
    final c = _choice;
    if (_imagePost) {
      return Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
        Text('Picture format', style: t.textTheme.labelLarge),
        const SizedBox(height: 8),
        SegmentedButton<ImageFormat>(
          key: const Key('grab-image-format'),
          showSelectedIcon: false,
          segments: [
            for (final f in ImageFormat.values)
              ButtonSegment(value: f, icon: const Icon(Icons.image_outlined), label: Text(f.short)),
          ],
          selected: {c.imageFormat},
          onSelectionChanged: (s) => setState(() => _imageFormat = s.first),
        ),
        const SizedBox(height: 4),
        Text(
          '${_info!.videoCount > 0 ? 'Videos in the post are saved as MP4. ' : ''}'
          'Your default for picture posts is set in Settings.',
          key: const Key('grab-image-hint'),
          style: t.textTheme.bodySmall,
        ),
      ]);
    }
    final where = _infoUrl == null ? '' : ' for ${_kind.videoKind.label}';
    return Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
      Text('Format', style: t.textTheme.labelLarge),
      const SizedBox(height: 8),
      SegmentedButton<VideoFormat>(
        key: const Key('grab-format'),
        showSelectedIcon: false,
        segments: [
          for (final f in VideoFormat.values)
            ButtonSegment(
              value: f,
              icon: Icon(f.isAudio ? Icons.music_note : Icons.movie),
              label: Text(f.wire.toUpperCase().replaceAll('WEBM', 'WebM')),
            ),
        ],
        selected: {c.format},
        onSelectionChanged: (s) => setState(() => _format = s.first),
      ),
      if (!c.format.isAudio) ...[
        const SizedBox(height: 12),
        Text('Quality', style: t.textTheme.labelLarge),
        const SizedBox(height: 8),
        Wrap(spacing: 8, children: [
          for (final q in Quality.values)
            ChoiceChip(
              label: Text(q.label),
              selected: c.quality == q,
              onSelected: (_) => setState(() => _quality = q),
            ),
        ]),
      ],
      const SizedBox(height: 4),
      Text(
        c.format.isAudio
            ? 'Your default$where is set in Settings.'
            : '$qualityHint Your default$where is set in Settings.',
        key: const Key('grab-format-hint'),
        style: t.textTheme.bodySmall,
      ),
    ]);
  }

  /// "This will be big, Best is much smaller" with a one-tap switch to Best (non-blocking).
  List<Widget> _sizeHint(BuildContext context) {
    if (_infoUrl == null || _info == null || _info!.url != _infoUrl) return const [];
    final hint = sizeHintFor(_info, _choice, section: _section && _canSection ? _range : null);
    if (hint == null) return const [];
    final t = Theme.of(context);
    return [
      const SizedBox(height: 12),
      Container(
        key: const Key('grab-size-hint'),
        padding: const EdgeInsets.fromLTRB(12, 8, 4, 8),
        decoration: BoxDecoration(
          color: t.colorScheme.secondaryContainer,
          borderRadius: BorderRadius.circular(8),
        ),
        child: Row(children: [
          Icon(Icons.schedule, size: 20, color: t.colorScheme.onSecondaryContainer),
          const SizedBox(width: 8),
          Expanded(
            child: Text(hint.message,
                style: t.textTheme.bodySmall?.copyWith(color: t.colorScheme.onSecondaryContainer)),
          ),
          TextButton(
            key: const Key('grab-use-best'),
            onPressed: () => setState(() => _quality = Quality.best),
            child: const Text('Use Best'),
          ),
        ]),
      ),
    ];
  }

  Widget _infoCard(BuildContext context) {
    final t = Theme.of(context);
    if (_infoLoading) {
      return const Row(key: Key('grab-info-loading'), children: [
        SizedBox(width: 16, height: 16, child: CircularProgressIndicator(strokeWidth: 2)),
        SizedBox(width: 12),
        Text('Loading video details…'),
      ]);
    }
    if (_infoFailed || _info == null) {
      return Text(
        "Couldn't load the video details. You can still grab the full video.",
        key: const Key('grab-info-failed'),
        style: t.textTheme.bodySmall,
      );
    }
    final info = _info!;
    final thumb = info.thumbnailUrl;
    final length = info.isImagePost
        ? info.itemsLabel
        : info.isLive
            ? 'Live'
            : info.durationMs == null
                ? 'Length unknown'
                : formatClock(info.durationMs!);
    return Row(key: const Key('grab-info'), children: [
      ClipRRect(
        borderRadius: BorderRadius.circular(6),
        child: SizedBox(
          width: 96,
          height: 54,
          child: ColoredBox(
            color: t.colorScheme.surfaceContainerHighest,
            child: thumb == null
                ? const Icon(Icons.movie)
                : Image.network(thumb, fit: BoxFit.cover, errorBuilder: (_, _, _) => const Icon(Icons.movie)),
          ),
        ),
      ),
      const SizedBox(width: 12),
      Expanded(
        child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
          Text(info.title ?? hostOf(info.url), maxLines: 2, overflow: TextOverflow.ellipsis),
          Text(length, style: t.textTheme.bodySmall),
        ]),
      ),
    ]);
  }

  Widget _partPicker(BuildContext context) {
    final t = Theme.of(context);
    final can = _canSection;
    final section = _section && can;
    String? note;
    if (_infoUrl == null) {
      note = 'Paste a link to cut a section.';
    } else if (_infoLoading) {
      note = 'Section is available once the video details are loaded.';
    } else if (_infoFailed) {
      note = 'Section needs the video details.';
    } else if (!can) {
      note = _info?.noSectionReason;
    } else if (section && _choice.format == VideoFormat.webm) {
      note = "WebM sections are saved as MP4: the phone can't write WebM when cutting.";
    }
    return Column(crossAxisAlignment: CrossAxisAlignment.stretch, children: [
      Text('What to grab', style: t.textTheme.labelLarge),
      const SizedBox(height: 8),
      SegmentedButton<bool>(
        key: const Key('grab-part'),
        showSelectedIcon: false,
        segments: [
          const ButtonSegment(value: false, icon: Icon(Icons.movie_outlined), label: Text('Full video')),
          ButtonSegment(
            value: true,
            icon: const Icon(Icons.content_cut),
            label: const Text('Section'),
            enabled: can,
          ),
        ],
        selected: {section},
        onSelectionChanged: (s) => setState(() {
                  _section = s.first;
                  if (_section) _range ??= ClipRange(0, _info!.durationMs!);
                }),
      ),
      if (note != null) ...[
        const SizedBox(height: 4),
        Text(note, key: const Key('grab-part-note'), style: t.textTheme.bodySmall),
      ],
      if (section) ...[
        const SizedBox(height: 12),
        ClipPicker(
          info: _info!,
          value: _range!,
          previews: widget.state.previews,
          enabled: true,
          onChanged: (r) => setState(() => _range = r),
        ),
      ],
    ]);
  }

  Widget _status(BuildContext context) {
    final t = Theme.of(context);
    switch (_flow.phase) {
      case FlowPhase.idle:
        return Text(
          'Tip: you can also share a link straight from TikTok, Instagram or YouTube to Grabbit.',
          style: t.textTheme.bodyMedium,
        );
      case FlowPhase.running:
        final determinate = _flow.state == DownloadState.running || _flow.state == DownloadState.clipping;
        final indeterminate = _flow.progress < 0 || !determinate;
        return Card(
          child: Padding(
            padding: const EdgeInsets.all(16),
            child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
              if (_flow.title != null) Text(_flow.title!, maxLines: 2, overflow: TextOverflow.ellipsis),
              const SizedBox(height: 12),
              LinearProgressIndicator(value: indeterminate ? null : (_flow.progress / 100).clamp(0, 1)),
              const SizedBox(height: 8),
              Text(_flow.statusText, style: t.textTheme.bodySmall),
              Align(
                alignment: Alignment.centerRight,
                child: TextButton(onPressed: _flow.cancel, child: const Text('Cancel')),
              ),
            ]),
          ),
        );
      case FlowPhase.done:
        final r = _flow.result!;
        return Card(
          child: Padding(
            padding: const EdgeInsets.all(16),
            child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
              Row(children: [
                const Icon(Icons.check_circle, color: Colors.green),
                const SizedBox(width: 8),
                Expanded(child: Text('Done', style: t.textTheme.titleMedium)),
              ]),
              const SizedBox(height: 8),
              Text(r.title, maxLines: 2, overflow: TextOverflow.ellipsis),
              if (r.isMulti) Text('${r.files.length} items', style: t.textTheme.bodySmall),
              if (r.clip != null)
                Text('Section ${r.clip!.label}', style: t.textTheme.bodySmall),
              if (_flow.copyFailed) ...[
                const SizedBox(height: 8),
                Row(crossAxisAlignment: CrossAxisAlignment.start, children: [
                  Icon(Icons.info_outline, size: 18, color: t.colorScheme.error),
                  const SizedBox(width: 6),
                  Expanded(child: Text(copyFailedText, style: t.textTheme.bodySmall)),
                ]),
              ],
              const SizedBox(height: 12),
              Wrap(spacing: 8, children: [
                FilledButton.icon(
                  onPressed: () => shareEntry(widget.state.downloader, r),
                  icon: const Icon(Icons.share),
                  label: const Text('Share'),
                ),
                if (!r.isMulti)
                  OutlinedButton.icon(
                    onPressed: () => widget.state.downloader.openFile(r.path, r.mimeType),
                    icon: const Icon(Icons.play_arrow),
                    label: const Text('Open'),
                  ),
              ]),
            ]),
          ),
        );
      case FlowPhase.cancelled:
        return const Text('Cancelled.');
      case FlowPhase.error:
        return Card(
          child: Padding(
            padding: const EdgeInsets.all(16),
            child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
              Text(friendlyError(_flow.errorCode, url: _flow.url)),
              if ((_flow.errorMessage ?? '').isNotEmpty) ...[
                TextButton(
                  onPressed: () => setState(() => _expanded = !_expanded),
                  child: Text(_expanded ? 'Hide details' : 'Details'),
                ),
                if (_expanded) SelectableText(_flow.errorMessage!, style: t.textTheme.bodySmall),
              ],
              Align(
                alignment: Alignment.centerRight,
                child: FilledButton(onPressed: _grab, child: const Text('Retry')),
              ),
            ]),
          ),
        );
    }
  }
}

// ---------------------------------------------------------------- History

class HistoryPage extends StatefulWidget {
  const HistoryPage({super.key, required this.state});
  final AppState state;

  @override
  State<HistoryPage> createState() => _HistoryPageState();
}

class _HistoryPageState extends State<HistoryPage> {
  final Map<String, bool> _exists = {};
  int? _bytes;
  List<HistoryEntry>? _sizedFor;

  /// Re-reads the storage in use whenever the history changed.
  void _measure(List<HistoryEntry> list) {
    if (identical(list, _sizedFor)) return;
    _sizedFor = list;
    widget.state.downloader.getStorageBytes().then((b) {
      if (mounted && b != _bytes) setState(() => _bytes = b);
    }).catchError((_) {});
  }

  Future<bool> _confirm(String title, String text) async =>
      await showDialog<bool>(
        context: context,
        builder: (context) => AlertDialog(
          title: Text(title),
          content: Text(text),
          actions: [
            TextButton(onPressed: () => Navigator.pop(context, false), child: const Text('Cancel')),
            FilledButton(onPressed: () => Navigator.pop(context, true), child: const Text('Delete')),
          ],
        ),
      ) ??
      false;

  Future<void> _deleteAll() async {
    final ok = await _confirm(
      'Delete all downloads?',
      "This empties History and deletes every file Grabbit saved. "
          "Copies in your gallery or Music folder stay.",
    );
    if (ok) await widget.state.clearHistory();
  }

  Future<void> _check(List<HistoryEntry> list) async {
    for (final e in list) {
      if (_exists.containsKey(e.path)) continue;
      _exists[e.path] = true; // optimistic until checked
      widget.state.downloader.fileExists(e.path).then((ok) {
        if (mounted && ok != _exists[e.path]) setState(() => _exists[e.path] = ok);
      }).catchError((_) {});
    }
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: widget.state,
      builder: (context, _) {
        final list = widget.state.history;
        // Recheck on every history change (e.g. a new download).
        _exists.removeWhere((p, _) => !list.any((e) => e.path == p));
        _check(list);
        _measure(list);
        if (list.isEmpty) {
          return const Center(
            child: Padding(
              padding: EdgeInsets.all(24),
              child: Text('Nothing here yet. Grab a video and it will show up here.', textAlign: TextAlign.center),
            ),
          );
        }
        final t = Theme.of(context);
        return ListView.builder(
          itemCount: list.length + 1,
          itemBuilder: (context, row) {
            if (row == 0) {
              return Padding(
                padding: const EdgeInsets.fromLTRB(16, 4, 8, 0),
                child: Row(children: [
                  Expanded(
                    child: Text(
                      _bytes == null ? '' : 'Downloads use ${formatBytes(_bytes!)}. Swipe one left to delete it.',
                      style: t.textTheme.bodySmall,
                    ),
                  ),
                  TextButton(
                    key: const Key('delete-all'),
                    onPressed: _deleteAll,
                    child: const Text('Delete all'),
                  ),
                ]),
              );
            }
            final e = list[row - 1];
            final ok = _exists[e.path] ?? true;
            final fmt = e.detailLabel;
            final d = widget.state.downloader;
            return Dismissible(
              key: ValueKey('${e.path}|${e.date.toIso8601String()}'),
              direction: DismissDirection.endToStart,
              background: Container(
                color: t.colorScheme.errorContainer,
                alignment: Alignment.centerRight,
                padding: const EdgeInsets.only(right: 20),
                child: const Icon(Icons.delete_outline),
              ),
              confirmDismiss: (_) => _confirm(
                e.isMulti ? 'Delete these ${e.files.length} files?' : 'Delete this file?',
                "It's removed from History and from Grabbit's storage. "
                    "A copy in your gallery or Music folder stays.",
              ),
              onDismissed: (_) => widget.state.remove(e),
              child: ListTile(
                enabled: ok,
                leading: e.thumbnail == null ? null : _Thumbnail(path: e.thumbnail!),
                title: Text(e.title, maxLines: 2, overflow: TextOverflow.ellipsis),
                subtitle: Text(
                  '${e.host} · ${MaterialLocalizations.of(context).formatMediumDate(e.date)} · $fmt'
                  '${e.isMulti ? ' · ${e.files.length} items' : ''}'
                  '${e.clip == null ? '' : ' · Section ${e.clip!.label}'}'
                  '${ok ? '' : '\nFile no longer on this device'}',
                ),
                isThreeLine: !ok,
                // A post with several files: opening it shares them all.
                onTap: ok ? () => e.isMulti ? shareEntry(d, e) : d.openFile(e.path, e.mimeType) : null,
                trailing: IconButton(
                  tooltip: 'Share',
                  icon: const Icon(Icons.share),
                  onPressed: ok ? () => shareEntry(d, e) : null,
                ),
              ),
            );
          },
        );
      },
    );
  }
}

/// Shares all files of [e] (one share sheet, several for a post).
Future<void> shareEntry(Downloader d, HistoryEntry e) => e.isMulti
    ? d.shareFiles([for (final f in e.files) f.path], [for (final f in e.files) f.mimeType])
    : d.shareFile(e.path, e.mimeType);

/// A post's first picture in the History list.
class _Thumbnail extends StatelessWidget {
  const _Thumbnail({required this.path});
  final String path;

  @override
  Widget build(BuildContext context) => ClipRRect(
        borderRadius: BorderRadius.circular(4),
        child: SizedBox(
          width: 48,
          height: 48,
          child: Image.file(
            File(path),
            fit: BoxFit.cover,
            cacheWidth: 144,
            errorBuilder: (_, _, _) => const Icon(Icons.image_outlined),
          ),
        ),
      );
}

// ---------------------------------------------------------------- Settings

class SettingsPage extends StatefulWidget {
  const SettingsPage({super.key, required this.state});
  final AppState state;

  @override
  State<SettingsPage> createState() => _SettingsPageState();
}

class _SettingsPageState extends State<SettingsPage> {
  String? _version;
  String? _result;
  bool _updating = false;

  @override
  void initState() {
    super.initState();
    _loadVersion();
  }

  Future<void> _loadVersion() async {
    try {
      final v = await widget.state.downloader.getYtDlpVersion();
      if (mounted) setState(() => _version = v);
    } catch (_) {}
  }

  Future<void> _update() async {
    setState(() {
      _updating = true;
      _result = null;
    });
    String msg;
    try {
      final r = await widget.state.updateYtDlpNow();
      msg = r == 'updated' ? 'Updated to the latest version.' : 'Already up to date.';
    } on YtDlpBusyException {
      msg = "A download is running. Try again when it's finished.";
    } catch (_) {
      msg = "Couldn't update. Check your connection and try again.";
    }
    await _loadVersion();
    if (mounted) {
      setState(() {
        _updating = false;
        _result = msg;
      });
    }
  }

  /// Format and quality for one kind of link.
  Widget _kindDefault(BuildContext context, VideoKind kind) {
    final st = widget.state;
    final s = st.settings;
    final d = s.defaultFor(kind);
    return ListTile(
      key: Key('default-${kind.key}'),
      title: Text(kind.label),
      subtitle: Row(children: [
        Expanded(
          child: DropdownButton<VideoFormat>(
            key: Key('default-format-${kind.key}'),
            isExpanded: true,
            value: d.format,
            items: [
              for (final f in VideoFormat.values) DropdownMenuItem(value: f, child: Text(f.label)),
            ],
            onChanged: (f) => f == null ? null : st.updateSettings(s.withKind(kind, KindDefault(f, d.quality))),
          ),
        ),
        const SizedBox(width: 12),
        Expanded(
          child: DropdownButton<Quality>(
            key: Key('default-quality-${kind.key}'),
            isExpanded: true,
            value: d.quality,
            items: [
              for (final q in Quality.values)
                DropdownMenuItem(value: q, child: Text(q.label, overflow: TextOverflow.ellipsis)),
            ],
            // Audio has no quality choice.
            onChanged: d.format.isAudio
                ? null
                : (q) => q == null ? null : st.updateSettings(s.withKind(kind, KindDefault(d.format, q))),
          ),
        ),
      ]),
    );
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: widget.state,
      builder: (context, _) {
        final s = widget.state.settings;
        final st = widget.state;
        return ListView(
          padding: const EdgeInsets.symmetric(vertical: 8),
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 8, 16, 0),
              child: Text('Defaults', style: Theme.of(context).textTheme.titleSmall),
            ),
            const Padding(
              padding: EdgeInsets.fromLTRB(16, 4, 16, 0),
              child: Text('Used when you share a link to Grabbit, and preselected on the Grab page.'),
            ),
            for (final kind in VideoKind.values) _kindDefault(context, kind),
            ListTile(
              title: const Text('Picture posts'),
              subtitle: DropdownButton<ImageFormat>(
                key: const Key('default-image-format'),
                isExpanded: true,
                value: s.imageFormat,
                items: [
                  for (final f in ImageFormat.values) DropdownMenuItem(value: f, child: Text(f.label)),
                ],
                onChanged: (f) => f == null ? null : st.updateSettings(s.copyWith(imageFormat: f)),
              ),
            ),
            Padding(
              padding: const EdgeInsets.symmetric(horizontal: 16),
              child: Text(
                '$qualityHint Picture posts are Instagram posts with pictures and TikTok photo slideshows; '
                'videos inside Instagram posts are saved as MP4.',
                style: Theme.of(context).textTheme.bodySmall,
              ),
            ),
            SwitchListTile(
              key: const Key('clipboard-check'),
              title: const Text('Offer copied links'),
              subtitle: const Text(
                'When you open Grabbit with a YouTube, TikTok or Instagram link copied, the Grab page offers it. '
                'Android shows a short note when an app reads the clipboard.',
              ),
              value: s.clipboardCheck,
              onChanged: (v) => st.updateSettings(s.copyWith(clipboardCheck: v)),
            ),
            SwitchListTile(
              title: const Text('Also save a copy to gallery / Music'),
              subtitle: const Text('Keeps the file in your phone\'s gallery (pictures, videos) or Music folder too.'),
              value: s.keepCopy,
              onChanged: (v) => st.updateSettings(s.copyWith(keepCopy: v)),
            ),
            const Divider(),
            ListTile(
              title: const Text('yt-dlp'),
              subtitle: Text(
                'Version: ${_version ?? 'unknown'}'
                '${_result == null ? '' : '\n$_result'}',
              ),
              isThreeLine: _result != null,
              trailing: FilledButton.tonal(
                onPressed: _updating ? null : _update,
                child: _updating
                    ? const SizedBox(width: 18, height: 18, child: CircularProgressIndicator(strokeWidth: 2))
                    : const Text('Update yt-dlp'),
              ),
            ),
            const Padding(
              padding: EdgeInsets.symmetric(horizontal: 16),
              child: Text(
                'Sites change often. Grabbit checks for a new yt-dlp about once a day on its own, '
                'also when you only share links to it.',
              ),
            ),
          ],
        );
      },
    );
  }
}

// ---------------------------------------------------------------- About

class AboutPage extends StatefulWidget {
  const AboutPage({super.key, required this.updates});
  final UpdateService updates;

  @override
  State<AboutPage> createState() => _AboutPageState();
}

class _AboutPageState extends State<AboutPage> {
  late final Future<AppVersion?> _version = widget.updates.appVersion();
  bool _checking = false;
  String? _result;

  Future<void> _checkForUpdates() async {
    setState(() {
      _checking = true;
      _result = null;
    });
    final r = await widget.updates.check();
    if (!mounted) return;
    setState(() {
      _checking = false;
      _result = switch (r.status) {
        UpdateCheckStatus.disabled => 'Update checks are off in dev builds.',
        UpdateCheckStatus.upToDate => "You're up to date.",
        UpdateCheckStatus.failed =>
          "Couldn't check for updates. Check your connection and try again.",
        UpdateCheckStatus.available => null,
      };
    });
    if (r.status == UpdateCheckStatus.available) {
      await showUpdateDialog(context, widget.updates, r);
    }
  }

  @override
  Widget build(BuildContext context) {
    final t = Theme.of(context);
    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        Text('Grabbit', style: t.textTheme.headlineSmall),
        const SizedBox(height: 4),
        FutureBuilder<AppVersion?>(
          future: _version,
          builder: (context, snap) {
            final v = snap.data;
            return Text(
              v == null ? channelLabel() : '${v.version} · ${channelLabel()}',
              key: const ValueKey('about-version'),
              style: t.textTheme.bodyMedium,
            );
          },
        ),
        const SizedBox(height: 8),
        const Text('Share a video link, get the video file back.'),
        const SizedBox(height: 16),
        const Text(
          'Free software under the GNU GPL v3. No ads, no tracking, no account. '
          'Downloads go straight from your phone to the site.',
        ),
        const SizedBox(height: 16),
        Align(
          alignment: Alignment.centerLeft,
          child: FilledButton.tonalIcon(
            onPressed: _checking ? null : _checkForUpdates,
            icon: _checking
                ? const SizedBox(width: 18, height: 18, child: CircularProgressIndicator(strokeWidth: 2))
                : const Icon(Icons.system_update_outlined),
            label: const Text('Check for updates'),
          ),
        ),
        if (_result != null) ...[
          const SizedBox(height: 8),
          Text(_result!),
        ],
        const SizedBox(height: 8),
        ListTile(
          contentPadding: EdgeInsets.zero,
          leading: const Icon(Icons.code),
          title: const Text('Source code'),
          subtitle: const Text(repoUrl),
          onTap: () => launchUrl(Uri.parse(repoUrl), mode: LaunchMode.externalApplication),
        ),
        const SizedBox(height: 8),
        const Text('Built with yt-dlp and youtubedl-android. Thank you to their authors.'),
      ],
    );
  }
}
