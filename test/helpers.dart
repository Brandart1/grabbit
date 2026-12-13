import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:grabbit/home.dart';

/// The Grab page's list (not the text field's own scrollable).
Finder grabList() => find.descendant(of: find.byType(GrabPage), matching: find.byType(Scrollable)).first;

/// Scrolls the Grab page until [finder] is built and visible.
Future<void> showOnGrabPage(WidgetTester tester, Finder finder) async {
  await tester.scrollUntilVisible(finder, 120, scrollable: grabList());
  await tester.pump();
}

/// Taps the Grab button (it may be below the fold).
Future<void> tapGrab(WidgetTester tester) async {
  final button = find.widgetWithText(FilledButton, 'Grab');
  await showOnGrabPage(tester, button);
  await tester.tap(button);
  await tester.pump();
}

/// Scrolls the Settings page until [finder] is built and visible.
Future<void> showInSettings(WidgetTester tester, Finder finder) async {
  final list = find.descendant(of: find.byType(SettingsPage), matching: find.byType(Scrollable)).first;
  await tester.scrollUntilVisible(finder, 120, scrollable: list);
  await tester.pump();
}
