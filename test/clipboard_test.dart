import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:grabbit/app_state.dart';
import 'package:grabbit/clipboard_offer.dart';
import 'package:grabbit/downloader.dart';
import 'package:grabbit/home.dart';
import 'package:grabbit/store.dart';
import 'package:grabbit/update_service.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'fakes.dart';
import 'helpers.dart';

const tiktok = 'https://vm.tiktok.com/ZGdhVW3cu/';
const youtube = 'https://youtu.be/abc123';

void main() {
  group('clipboardOffer', () {
    test('only links of known sites, not the last one or the one in the field', () {
      expect(clipboardOffer('look at this $tiktok!'), tiktok);
      expect(clipboardOffer(youtube), youtube);
      expect(clipboardOffer('https://www.instagram.com/p/DExAmPlE01a/'), 'https://www.instagram.com/p/DExAmPlE01a/');
      expect(clipboardOffer('https://vimeo.com/1'), isNull, reason: 'other sites get no banner');
      expect(clipboardOffer('just some text'), isNull);
      expect(clipboardOffer(null), isNull);
      expect(clipboardOffer(tiktok, last: tiktok), isNull);
      expect(clipboardOffer(tiktok, current: tiktok), isNull);
      expect(clipboardOffer(tiktok, last: youtube, current: youtube), tiktok);
      expect(clipboardOffer('x' * 5000 + tiktok), isNull, reason: 'a huge clip is not a copied link');
    });

    test('shortLink', () {
      expect(shortLink('https://www.tiktok.com/@someone/video/7000000000000000001?is_from_webapp=1'),
          'tiktok.com/@someone/video/700000000…');
      expect(shortLink(youtube), 'youtu.be/abc123');
      expect(shortLink('https://www.youtube.com/'), 'youtube.com');
      expect(shortLink(tiktok).length, lessThanOrEqualTo(36));
    });
  });

  group('Grab page', () {
    late FakeClipboard clipboard;

    Future<FakeDownloader> pumpApp(WidgetTester tester, Map<String, Object> prefs, {String? copied}) async {
      SharedPreferences.setMockInitialValues(prefs);
      final d = FakeDownloader();
      clipboard = FakeClipboard()..text = copied;
      final state = AppState(
        d,
        Store(await SharedPreferences.getInstance()),
        info: FakeInfoSource(),
        previews: FakeFramePreview.new,
        clipboard: clipboard,
      );
      await tester.pumpWidget(GrabbitApp(state: state, updates: const UpdateService.disabled()));
      await tester.pumpAndSettle();
      return d;
    }

    Future<void> leaveAndComeBack(WidgetTester tester, {bool background = true}) async {
      final b = tester.binding;
      b.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
      if (background) {
        b.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
        b.handleAppLifecycleStateChanged(AppLifecycleState.paused);
        b.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
        b.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
      }
      b.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pumpAndSettle();
    }

    final offer = find.byKey(const Key('clipboard-offer'));

    testWidgets('offers a copied link once; Grab grabs it', (tester) async {
      final d = await pumpApp(tester, {}, copied: 'Watch this $tiktok');
      expect(offer, findsOneWidget);
      expect(find.text('Grab copied link?'), findsOneWidget);
      expect(find.text('vm.tiktok.com/ZGdhVW3cu/'), findsOneWidget);
      expect(clipboard.reads, 1);

      await tester.tap(find.byKey(const Key('clipboard-grab')));
      await tester.pump();
      expect(d.lastStart?['url'], tiktok);
      expect(offer, findsNothing);

      // Back later with the same clip: not offered again.
      d.controller.add(const DownloadEvent(taskId: 't1', state: DownloadState.cancelled));
      await tester.pumpAndSettle();
      await leaveAndComeBack(tester);
      expect(clipboard.reads, 2);
      expect(offer, findsNothing);
    });

    testWidgets('Dismiss hides it for good; a new link is offered on the next return', (tester) async {
      await pumpApp(tester, {}, copied: youtube);
      await tester.tap(find.byKey(const Key('clipboard-dismiss')));
      await tester.pumpAndSettle();
      expect(offer, findsNothing);
      await leaveAndComeBack(tester);
      expect(offer, findsNothing);

      clipboard.text = tiktok;
      await leaveAndComeBack(tester);
      expect(offer, findsOneWidget);
    });

    testWidgets('a link grabbed by pasting is not offered afterwards', (tester) async {
      final d = await pumpApp(tester, {});
      await tester.enterText(find.byType(TextField), youtube);
      await tapGrab(tester);
      expect(d.lastStart?['url'], youtube);
      d.controller.add(const DownloadEvent(taskId: 't1', state: DownloadState.cancelled));
      await tester.pumpAndSettle();
      clipboard.text = youtube;
      await leaveAndComeBack(tester);
      expect(offer, findsNothing);
    });

    testWidgets('reads once per return: not on a short inactive spell, not without text', (tester) async {
      await pumpApp(tester, {});
      expect(clipboard.hasTextCalls, 1);
      expect(clipboard.reads, 0, reason: 'no text, no read (no toast)');

      clipboard.text = 'https://vimeo.com/1';
      await leaveAndComeBack(tester, background: false);
      expect(clipboard.hasTextCalls, 1, reason: 'notification shade etc. is no new visit');

      await leaveAndComeBack(tester);
      expect(clipboard.reads, 1);
      expect(offer, findsNothing, reason: 'only YouTube, TikTok and Instagram links are offered');
    });

    testWidgets('only on the Grab tab: back on History, read when switching to Grab', (tester) async {
      await pumpApp(tester, {});
      await tester.tap(find.text('History'));
      await tester.pumpAndSettle();
      clipboard.text = tiktok;
      await leaveAndComeBack(tester);
      expect(clipboard.hasTextCalls, 1, reason: 'only the start-up look so far');
      await tester.tap(find.text('Grab'));
      await tester.pumpAndSettle();
      expect(clipboard.reads, 1);
      expect(offer, findsOneWidget);
    });

    testWidgets('the Settings switch turns it off (no clipboard access at all)', (tester) async {
      await pumpApp(tester, {'flutter.clipboardCheck': false}, copied: tiktok);
      expect(offer, findsNothing);
      expect(clipboard.hasTextCalls, 0);

      await tester.tap(find.text('Settings'));
      await tester.pumpAndSettle();
      final toggle = find.byKey(const Key('clipboard-check'));
      await showInSettings(tester, toggle);
      expect(tester.widget<SwitchListTile>(toggle).value, isFalse);
      await tester.tap(toggle);
      await tester.pumpAndSettle();
      expect(tester.widget<SwitchListTile>(toggle).value, isTrue);
      final prefs = await SharedPreferences.getInstance();
      expect(prefs.getBool('clipboardCheck'), isTrue);
    });

    testWidgets('on by default', (tester) async {
      await pumpApp(tester, {});
      await tester.tap(find.text('Settings'));
      await tester.pumpAndSettle();
      final toggle = find.byKey(const Key('clipboard-check'));
      await showInSettings(tester, toggle);
      expect(tester.widget<SwitchListTile>(toggle).value, isTrue);
    });
  });
}
