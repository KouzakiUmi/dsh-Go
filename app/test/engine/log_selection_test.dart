import 'package:dsh_app/ui/engine/log_view.dart';
import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import '../chat/support/harness.dart';

class _LiveLog extends StatefulWidget {
  const _LiveLog({super.key, required this.initialLines});

  final List<String> initialLines;

  @override
  State<_LiveLog> createState() => _LiveLogState();
}

class _LiveLogState extends State<_LiveLog> {
  late final List<String> lines = List.of(widget.initialLines);

  void append(List<String> added, {int? limit}) => setState(() {
    lines.addAll(added);
    if (limit != null && lines.length > limit) lines.removeRange(0, lines.length - limit);
  });

  @override
  Widget build(BuildContext context) => CustomScrollView(
    slivers: [
      SliverToBoxAdapter(
        child: TerminalCard(title: 'Runtime log', lines: List.of(lines), height: 320),
      ),
    ],
  );
}

// A list row fills the viewport width: its box centre can be far beyond the
// last glyph. Touch real glyph geometry, not the centre of the stretched Text.
Offset _wordPosition(WidgetTester tester, String line) {
  final finder = find.descendant(of: find.byType(LogView), matching: find.text(line));
  expect(finder, findsOneWidget);
  final paragraph = tester.renderObject<RenderParagraph>(find.descendant(of: finder, matching: find.byType(RichText)));
  final box = paragraph.getBoxesForSelection(const TextSelection(baseOffset: 0, extentOffset: 4)).first;
  return paragraph.localToGlobal(box.toRect().center);
}

Future<void> _selectWord(WidgetTester tester, String line) async {
  // Nested scrollable selection registrars settle after the first layout.
  await tester.pumpAndSettle();
  await tester.longPressAt(_wordPosition(tester, line));
  await tester.pumpAndSettle();
  expect(find.byType(AdaptiveTextSelectionToolbar), findsOneWidget);
}

Future<void> _settleSelectAll(WidgetTester tester) async {
  // Layout releases old keep-alives; its post-frame callbacks register new rows.
  // FakeAsync needs a subsequent event turn for the deferred SDK action:
  // pumpAndSettle alone only checks scheduled frames, not newly queued timers.
  await tester.pump();
  await tester.pumpAndSettle();
}

Future<void> _copySelection(WidgetTester tester) async {
  final label = MaterialLocalizations.of(tester.element(find.byType(LogView))).copyButtonLabel;
  await tester.tap(find.text(label));
  await tester.pumpAndSettle();
}

void main() {
  setUpAll(loadTestFonts);

  String? copied;
  setUp(() {
    copied = null;
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(
      SystemChannels.platform,
      (call) async {
        if (call.method == 'Clipboard.setData') copied = (call.arguments as Map)['text'] as String?;
        if (call.method == 'Clipboard.getData') return {'text': copied};
        return null;
      },
    );
  });
  tearDown(() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(
      SystemChannels.platform,
      null,
    );
  });

  testWidgets('TerminalCard selects a real word and copies only the selection', (tester) async {
    usePhoneView(tester);
    await tester.pumpWidget(
      testApp(const Scaffold(body: _LiveLog(initialLines: ['older entry', 'line 19 terminal text']))),
    );
    await _selectWord(tester, 'line 19 terminal text');
    await _copySelection(tester);
    expect(copied, 'line');
    expect(tester.takeException(), isNull);
  }, variant: TargetPlatformVariant.only(TargetPlatform.android));

  testWidgets('selected log word remains copyable after live append', (tester) async {
    usePhoneView(tester);
    final key = GlobalKey<_LiveLogState>();
    await tester.pumpWidget(
      testApp(
        Scaffold(
          body: _LiveLog(key: key, initialLines: [for (var i = 0; i < 20; i++) 'line $i terminal text']),
        ),
      ),
    );
    await _selectWord(tester, 'line 19 terminal text');
    key.currentState!.append(['newest terminal text']);
    await tester.pumpAndSettle();
    expect(find.text('newest terminal text'), findsNothing);
    await _copySelection(tester);
    expect(copied, 'line');
    expect(find.text('newest terminal text'), findsOneWidget);
    expect(tester.takeException(), isNull);
  }, variant: TargetPlatformVariant.only(TargetPlatform.android));

  testWidgets('clearing a selection resumes live updates and permits another copy', (tester) async {
    usePhoneView(tester);
    final key = GlobalKey<_LiveLogState>();
    await tester.pumpWidget(
      testApp(
        Scaffold(
          body: _LiveLog(key: key, initialLines: const ['line original']),
        ),
      ),
    );
    await _selectWord(tester, 'line original');
    key.currentState!.append(['fresh next line']);
    await tester.pumpAndSettle();
    expect(find.text('fresh next line'), findsNothing);
    await tester.tapAt(_wordPosition(tester, 'line original'));
    await tester.pumpAndSettle();
    expect(find.text('fresh next line'), findsOneWidget);
    await _selectWord(tester, 'fresh next line');
    await _copySelection(tester);
    expect(copied, 'fresh');
    expect(tester.takeException(), isNull);
  }, variant: TargetPlatformVariant.only(TargetPlatform.android));

  testWidgets('copy-all keeps the latest log data while selection pins the view', (tester) async {
    usePhoneView(tester);
    final key = GlobalKey<_LiveLogState>();
    await tester.pumpWidget(
      testApp(
        Scaffold(
          body: _LiveLog(key: key, initialLines: const ['older entry', 'line selected']),
        ),
      ),
    );
    await _selectWord(tester, 'line selected');
    key.currentState!.append(['\x1b[31mnewest error\x1b[0m']);
    await tester.pumpAndSettle();
    expect(find.text('newest error'), findsNothing);
    final actions = find.descendant(of: find.byType(TerminalCard), matching: find.byType(IconButton));
    expect(actions, findsNWidgets(2));
    expect(tester.widget<IconButton>(actions.last).onPressed, isNotNull); // Share stays enabled.
    await tester.tap(actions.first);
    await tester.pumpAndSettle();
    expect(copied, 'older entry\nline selected\nnewest error');
    expect(tester.takeException(), isNull);
  }, variant: TargetPlatformVariant.only(TargetPlatform.android));

  testWidgets('menu still copies real selected content when scrolling removes end geometry', (tester) async {
    usePhoneView(tester);
    await tester.pumpWidget(
      testApp(Scaffold(body: _LiveLog(initialLines: [for (var i = 0; i < 1000; i++) 'line $i terminal text']))),
    );
    await tester.pumpAndSettle();
    final region = tester.state<SelectableRegionState>(find.byType(SelectableRegion));
    final scrollable = find.descendant(of: find.byType(LogView), matching: find.byType(Scrollable));
    final position = tester.state<ScrollableState>(scrollable).position;
    // No synthetic Selectable/geometry: real lazy rows become offstage while
    // keeping their selected text. With the default menu this throws at
    // SelectableRegionState.endGlyphHeight (Flutter 3.47.7, line 1788).
    region.selectAll(SelectionChangedCause.toolbar);
    await tester.pumpAndSettle();
    expect(find.byType(AdaptiveTextSelectionToolbar), findsOneWidget);
    position.jumpTo(300);
    await tester.pumpAndSettle();
    final container = tester.widget<SelectionContainer>(
      find.descendant(of: find.byType(SelectableRegion), matching: find.byType(SelectionContainer)).first,
    );
    expect(container.delegate!.value.startSelectionPoint, isNotNull);
    expect(container.delegate!.value.endSelectionPoint, isNull);
    final selected = container.delegate!.getSelectedContent()!.plainText;
    expect(selected, contains('line 999 terminal text'));
    expect(tester.takeException(), isNull);
    expect(find.byType(AdaptiveTextSelectionToolbar), findsOneWidget);
    await _copySelection(tester);
    expect(copied, selected);
    expect(find.byType(AdaptiveTextSelectionToolbar), findsNothing);
    expect(tester.takeException(), isNull);
  }, variant: TargetPlatformVariant.only(TargetPlatform.android));

  for (final keyboard in [false, true]) {
    testWidgets('reselects all after scrolling via ${keyboard ? 'Ctrl-A' : 'menu action'}', (tester) async {
      usePhoneView(tester);
      await tester.pumpWidget(
        testApp(Scaffold(body: _LiveLog(initialLines: [for (var i = 0; i < 1000; i++) 'line $i terminal text']))),
      );
      await _selectWord(tester, 'line 999 terminal text');
      final selectAllLabel = MaterialLocalizations.of(tester.element(find.byType(LogView))).selectAllButtonLabel;
      await tester.tap(find.text(selectAllLabel));
      await _settleSelectAll(tester);
      final scrollable = find.descendant(of: find.byType(LogView), matching: find.byType(Scrollable));
      tester.state<ScrollableState>(scrollable).position.jumpTo(300);
      await tester.pumpAndSettle();
      final container = tester.widget<SelectionContainer>(
        find.descendant(of: find.byType(SelectableRegion), matching: find.byType(SelectionContainer)).first,
      );
      expect(container.delegate!.value.endSelectionPoint, isNull);
      expect(container.delegate!.getSelectedContent(), isNotNull);
      if (keyboard) {
        await tester.sendKeyDownEvent(LogicalKeyboardKey.controlLeft);
        await tester.sendKeyEvent(LogicalKeyboardKey.keyA);
        await tester.sendKeyUpEvent(LogicalKeyboardKey.controlLeft);
      } else {
        await tester.tap(find.text(selectAllLabel));
      }
      await _settleSelectAll(tester);
      expect(tester.takeException(), isNull);
      final selected = container.delegate!.getSelectedContent()!.plainText;
      expect(selected, isNotEmpty);
      if (keyboard) {
        await tester.sendKeyDownEvent(LogicalKeyboardKey.controlLeft);
        await tester.sendKeyEvent(LogicalKeyboardKey.keyC);
        await tester.sendKeyUpEvent(LogicalKeyboardKey.controlLeft);
        await tester.pumpAndSettle();
      } else {
        await _copySelection(tester);
      }
      expect(copied, selected);
      expect(tester.takeException(), isNull);
    }, variant: TargetPlatformVariant.only(TargetPlatform.android));
  }

  for (final cancellation in ['dispose', 'pointer', 'focus']) {
    testWidgets('pending menu select-all is cancelled by $cancellation', (tester) async {
      usePhoneView(tester);
      await tester.pumpWidget(testApp(const Scaffold(body: _LiveLog(initialLines: ['line pending selection']))));
      await _selectWord(tester, 'line pending selection');
      final pointer = _wordPosition(tester, 'line pending selection');
      final label = MaterialLocalizations.of(tester.element(find.byType(LogView))).selectAllButtonLabel;
      await tester.tap(find.text(label));
      // Do not pump the frame that the pending action is waiting for yet.
      switch (cancellation) {
        case 'dispose':
          await tester.pumpWidget(const SizedBox.shrink());
        case 'pointer':
          await tester.tapAt(pointer);
        case 'focus':
          FocusManager.instance.primaryFocus!.unfocus();
      }
      await _settleSelectAll(tester);
      expect(find.byType(AdaptiveTextSelectionToolbar), findsNothing);
      if (cancellation != 'dispose') {
        final container = tester.widget<SelectionContainer>(
          find.descendant(of: find.byType(SelectableRegion), matching: find.byType(SelectionContainer)).first,
        );
        expect(container.delegate!.getSelectedContent()?.plainText ?? '', isEmpty);
      }
      expect(tester.takeException(), isNull);
    }, variant: TargetPlatformVariant.only(TargetPlatform.android));
  }

  testWidgets('new keyboard request replaces pending menu select-all using the latest snapshot', (tester) async {
    usePhoneView(tester);
    final key = GlobalKey<_LiveLogState>();
    await tester.pumpWidget(
      testApp(
        Scaffold(
          body: _LiveLog(key: key, initialLines: const ['line original']),
        ),
      ),
    );
    await _selectWord(tester, 'line original');
    key.currentState!.append(['fresh appended']);
    await tester.pumpAndSettle();
    expect(find.text('fresh appended'), findsNothing);
    final label = MaterialLocalizations.of(tester.element(find.byType(LogView))).selectAllButtonLabel;
    await tester.tap(find.text(label));
    await tester.sendKeyDownEvent(LogicalKeyboardKey.controlLeft);
    await tester.sendKeyEvent(LogicalKeyboardKey.keyA);
    await tester.sendKeyUpEvent(LogicalKeyboardKey.controlLeft);
    await _settleSelectAll(tester);
    // Only the newer keyboard action completes; it must not resurrect a menu.
    expect(find.byType(AdaptiveTextSelectionToolbar), findsNothing);
    expect(find.text('fresh appended'), findsOneWidget);
    key.currentState!.append(['later frozen']);
    await tester.pumpAndSettle();
    expect(find.text('later frozen'), findsNothing);
    await tester.sendKeyDownEvent(LogicalKeyboardKey.controlLeft);
    await tester.sendKeyEvent(LogicalKeyboardKey.keyC);
    await tester.sendKeyUpEvent(LogicalKeyboardKey.controlLeft);
    await tester.pumpAndSettle();
    expect(copied, contains('line original'));
    expect(copied, contains('fresh appended'));
    expect(copied, isNot(contains('later frozen')));
    await tester.tapAt(_wordPosition(tester, 'fresh appended'));
    await tester.pumpAndSettle();
    expect(find.text('later frozen'), findsOneWidget);
    expect(tester.takeException(), isNull);
  }, variant: TargetPlatformVariant.only(TargetPlatform.android));

  testWidgets('selection menu remains usable while the outer viewport scrolls', (tester) async {
    usePhoneView(tester);
    await tester.pumpWidget(
      testApp(
        Scaffold(
          body: CustomScrollView(
            slivers: const [
              SliverToBoxAdapter(child: SizedBox(height: 100)),
              SliverToBoxAdapter(
                child: TerminalCard(title: 'Runtime log', lines: ['line outer scroll'], height: 320),
              ),
              SliverToBoxAdapter(child: SizedBox(height: 1000)),
            ],
          ),
        ),
      ),
    );
    await _selectWord(tester, 'line outer scroll');
    final label = MaterialLocalizations.of(tester.element(find.byType(LogView))).copyButtonLabel;
    final before = tester.getCenter(find.text(label));
    final outer = tester.state<ScrollableState>(find.byType(Scrollable).first).position;
    outer.jumpTo(200);
    await tester.pumpAndSettle();
    final after = tester.getCenter(find.text(label));
    expect(after.dy, closeTo(before.dy - 200, 0.01));
    expect(after.dy, greaterThan(0));
    await _copySelection(tester);
    expect(copied, 'line');
    expect(tester.takeException(), isNull);
  }, variant: TargetPlatformVariant.only(TargetPlatform.android));

  testWidgets('an active selection can be disposed without a late state update', (tester) async {
    usePhoneView(tester);
    await tester.pumpWidget(testApp(const Scaffold(body: _LiveLog(initialLines: ['line selected']))));
    await _selectWord(tester, 'line selected');
    await tester.pumpWidget(const SizedBox.shrink());
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
  }, variant: TargetPlatformVariant.only(TargetPlatform.android));

  testWidgets('selection survives scrolling and trimming a 1000-line ring with duplicate lines', (tester) async {
    usePhoneView(tester);
    final key = GlobalKey<_LiveLogState>();
    await tester.pumpWidget(
      testApp(
        Scaffold(
          body: _LiveLog(
            key: key,
            initialLines: ['entry0 selected oldest', for (var i = 1; i < 1000; i++) 'repeated log line'],
          ),
        ),
      ),
    );
    await tester.pumpAndSettle();
    final scrollable = find.descendant(of: find.byType(LogView), matching: find.byType(Scrollable));
    final position = tester.state<ScrollableState>(scrollable).position;
    position.jumpTo(position.maxScrollExtent);
    await tester.pumpAndSettle();
    expect(position.pixels, greaterThan(0));
    expect(find.text('repeated log line'), findsWidgets);
    await _selectWord(tester, 'entry0 selected oldest');
    key.currentState!.append(['entry1000 newest'], limit: 1000);
    await tester.pumpAndSettle();
    expect(key.currentState!.lines, hasLength(1000));
    expect(key.currentState!.lines, isNot(contains('entry0 selected oldest')));
    expect(find.text('entry0 selected oldest'), findsOneWidget);
    await _copySelection(tester);
    expect(copied, 'entry0');
    expect(find.text('entry0 selected oldest'), findsNothing);
    position.jumpTo(0);
    await tester.pumpAndSettle();
    expect(find.text('entry1000 newest'), findsOneWidget);
    expect(tester.takeException(), isNull);
  }, variant: TargetPlatformVariant.only(TargetPlatform.android));
}
