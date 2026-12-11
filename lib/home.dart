import 'logo.dart';
import 'package:flutter/material.dart';
import 'package:url_launcher/url_launcher.dart';

import 'app_state.dart';
import 'app_update.dart';
import 'build_channel.dart';
import 'download_flow.dart';
import 'downloader.dart';
import 'models.dart';
import 'theme.dart';
import 'update_check.dart';
import 'update_service.dart';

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
      GrabPage(state: s),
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
  const GrabPage({super.key, required this.state});
  final AppState state;

  @override
  State<GrabPage> createState() => _GrabPageState();
}

class _GrabPageState extends State<GrabPage> {
  final _controller = TextEditingController();
  late final DownloadFlow _flow = DownloadFlow(widget.state.downloader);
  String? _hint;
  bool _expanded = false;
  // Per-grab choice; null = the default from Settings.
  VideoFormat? _format;
  Quality? _quality;

  AppSettings get _choice => widget.state.settings.copyWith(
        format: _format ?? widget.state.settings.format,
        quality: _quality ?? widget.state.settings.quality,
      );

  @override
  void dispose() {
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
    await _flow.start(url, _choice);
    widget.state.reloadHistory();
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: _flow,
      builder: (context, _) => ListView(
        padding: const EdgeInsets.all(16),
        children: [
          TextField(
            controller: _controller,
            enabled: !_flow.isRunning,
            keyboardType: TextInputType.url,
            decoration: InputDecoration(
              labelText: 'Paste a video link',
              hintText: 'https://…',
              border: const OutlineInputBorder(),
              errorText: _hint,
              suffixIcon: IconButton(
                tooltip: 'Clear',
                icon: const Icon(Icons.clear),
                onPressed: _flow.isRunning ? null : _controller.clear,
              ),
            ),
            onSubmitted: (_) => _grab(),
          ),
          const SizedBox(height: 16),
          _formatPicker(context),
          const SizedBox(height: 16),
          FilledButton.icon(
            onPressed: _flow.isRunning ? null : _grab,
            icon: const Icon(Icons.download),
            label: const Text('Grab'),
          ),
          const SizedBox(height: 24),
          _status(context),
        ],
      ),
    );
  }

  Widget _formatPicker(BuildContext context) {
    final t = Theme.of(context);
    final c = _choice;
    final busy = _flow.isRunning;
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
        onSelectionChanged: busy ? null : (s) => setState(() => _format = s.first),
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
              onSelected: busy ? null : (_) => setState(() => _quality = q),
            ),
        ]),
      ],
      const SizedBox(height: 4),
      Text(
        c.format.isAudio ? 'Your default is set in Settings.' : '$qualityHint Your default is set in Settings.',
        style: t.textTheme.bodySmall,
      ),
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
        final indeterminate = _flow.progress < 0 || _flow.state != DownloadState.running;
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
                  onPressed: () => widget.state.downloader.shareFile(r.path, r.mimeType),
                  icon: const Icon(Icons.share),
                  label: const Text('Share'),
                ),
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
              Text(friendlyError(_flow.errorCode)),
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
          itemCount: list.length,
          itemBuilder: (context, i) {
            final e = list[i];
            final ok = _exists[e.path] ?? true;
            final fmt = VideoFormat.parse(e.format).label;
            return Dismissible(
              key: ValueKey('${e.path}|${e.date.toIso8601String()}'),
              direction: DismissDirection.endToStart,
              background: Container(
                color: t.colorScheme.errorContainer,
                alignment: Alignment.centerRight,
                padding: const EdgeInsets.only(right: 20),
                child: const Icon(Icons.delete_outline),
              ),
              onDismissed: (_) => widget.state.remove(e),
              child: ListTile(
                enabled: ok,
                title: Text(e.title, maxLines: 2, overflow: TextOverflow.ellipsis),
                subtitle: Text(
                  '${e.host} · ${MaterialLocalizations.of(context).formatMediumDate(e.date)} · $fmt'
                  '${ok ? '' : '\nFile no longer on this device'}',
                ),
                isThreeLine: !ok,
                onTap: ok ? () => widget.state.downloader.openFile(e.path, e.mimeType) : null,
                trailing: IconButton(
                  tooltip: 'Share',
                  icon: const Icon(Icons.share),
                  onPressed: ok ? () => widget.state.downloader.shareFile(e.path, e.mimeType) : null,
                ),
              ),
            );
          },
        );
      },
    );
  }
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
            ListTile(
              title: const Text('Default format'),
              subtitle: DropdownButton<VideoFormat>(
                isExpanded: true,
                value: s.format,
                items: [
                  for (final f in VideoFormat.values) DropdownMenuItem(value: f, child: Text(f.label)),
                ],
                onChanged: (f) => f == null ? null : st.updateSettings(s.copyWith(format: f)),
              ),
            ),
            ListTile(
              title: const Text('Quality'),
              subtitle: DropdownButton<Quality>(
                isExpanded: true,
                value: s.quality,
                items: [
                  for (final q in Quality.values) DropdownMenuItem(value: q, child: Text(q.label)),
                ],
                onChanged: s.format.isAudio ? null : (q) => q == null ? null : st.updateSettings(s.copyWith(quality: q)),
              ),
            ),
            if (!s.format.isAudio)
              Padding(
                padding: const EdgeInsets.symmetric(horizontal: 16),
                child: Text(qualityHint, style: Theme.of(context).textTheme.bodySmall),
              ),
            SwitchListTile(
              title: const Text('Also save a copy to gallery / Music'),
              subtitle: const Text('Keeps the file in your phone\'s gallery or Music folder too.'),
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
