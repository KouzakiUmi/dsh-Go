import 'package:dsh_app/ui/engine/log_view.dart';
import 'package:flutter/gestures.dart';
import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import '../chat/support/harness.dart';

void main() {
  setUpAll(loadTestFonts);

  testWidgets('standalone LogView supports mouse selection and keyboard copy', (tester) async {
    usePhoneView(tester);
    String? copied;
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
      if (call.method == 'Clipboard.setData') copied = (call.arguments as Map)['text'] as String?;
      return null;
    });
    addTearDown(() => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(SystemChannels.platform, null));
    await tester.pumpWidget(
      testApp(
        const Scaffold(
          body: SizedBox(height: 300, child: LogView(lines: ['older entry', 'line mouse selection'])),
        ),
      ),
    );
    await tester.pumpAndSettle();
    final text = find.descendant(of: find.text('line mouse selection'), matching: find.byType(RichText));
    final paragraph = tester.renderObject<RenderParagraph>(text);
    final box = paragraph.getBoxesForSelection(const TextSelection(baseOffset: 0, extentOffset: 4)).first.toRect();
    final start = paragraph.localToGlobal(box.centerLeft + const Offset(0.1, 0));
    final end = paragraph.localToGlobal(box.centerRight);
    final gesture = await tester.startGesture(start, kind: PointerDeviceKind.mouse);
    await gesture.moveTo(end);
    await tester.pump();
    await gesture.up();
    await tester.pumpAndSettle();
    await tester.sendKeyDownEvent(LogicalKeyboardKey.controlLeft);
    await tester.sendKeyEvent(LogicalKeyboardKey.keyC);
    await tester.sendKeyUpEvent(LogicalKeyboardKey.controlLeft);
    await tester.pumpAndSettle();
    expect(copied, 'line');
    expect(tester.takeException(), isNull);
  }, variant: TargetPlatformVariant.only(TargetPlatform.linux));

  testWidgets('right-click menu follows the mouse and retains the SDK copy action', (tester) async {
    usePhoneView(tester);
    String? copied;
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
      if (call.method == 'Clipboard.setData') copied = (call.arguments as Map)['text'] as String?;
      return null;
    });
    addTearDown(() => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(SystemChannels.platform, null));
    await tester.pumpWidget(
      testApp(
        const Scaffold(
          body: SizedBox(height: 300, child: LogView(lines: ['line mouse selection'])),
        ),
      ),
    );
    await tester.pumpAndSettle();
    final paragraph = tester.renderObject<RenderParagraph>(
      find.descendant(of: find.text('line mouse selection'), matching: find.byType(RichText)),
    );
    final word = paragraph.getBoxesForSelection(const TextSelection(baseOffset: 0, extentOffset: 4)).first.toRect();
    final start = paragraph.localToGlobal(word.centerLeft + const Offset(0.1, 0));
    final end = paragraph.localToGlobal(word.centerRight);
    final select = await tester.startGesture(start, kind: PointerDeviceKind.mouse);
    await select.moveTo(end);
    await tester.pump();
    await select.up();
    await tester.pumpAndSettle();
    final pointer = paragraph.localToGlobal(word.center);
    final menu = await tester.startGesture(pointer, kind: PointerDeviceKind.mouse, buttons: kSecondaryMouseButton);
    await menu.up();
    await tester.pumpAndSettle();
    final toolbar = tester.widget<AdaptiveTextSelectionToolbar>(find.byType(AdaptiveTextSelectionToolbar));
    expect(toolbar.anchors.primaryAnchor, pointer - const Offset(0, 12));
    expect(toolbar.buttonItems!.any((item) => item.type == ContextMenuButtonType.copy), isTrue);
    final label = MaterialLocalizations.of(tester.element(find.byType(LogView))).copyButtonLabel;
    await tester.tap(find.text(label));
    await tester.pumpAndSettle();
    expect(copied, 'line');
    expect(tester.takeException(), isNull);
  }, variant: TargetPlatformVariant({TargetPlatform.android, TargetPlatform.linux}));

  testWidgets('keyboard-only select-all and copy need no previous pointer or toolbar', (tester) async {
    usePhoneView(tester);
    String? copied;
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
      if (call.method == 'Clipboard.setData') copied = (call.arguments as Map)['text'] as String?;
      return null;
    });
    addTearDown(() => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(SystemChannels.platform, null));
    await tester.pumpWidget(
      testApp(
        const Scaffold(
          body: SizedBox(height: 300, child: LogView(lines: ['line keyboard only'])),
        ),
      ),
    );
    await tester.pumpAndSettle();
    Focus.of(tester.element(find.text('line keyboard only'))).requestFocus();
    await tester.pump();
    await tester.sendKeyDownEvent(LogicalKeyboardKey.controlLeft);
    await tester.sendKeyEvent(LogicalKeyboardKey.keyA);
    await tester.sendKeyUpEvent(LogicalKeyboardKey.controlLeft);
    // First layout, then the next FakeAsync event turn for the SDK action.
    await tester.pump();
    await tester.pumpAndSettle();
    await tester.sendKeyDownEvent(LogicalKeyboardKey.controlLeft);
    await tester.sendKeyEvent(LogicalKeyboardKey.keyC);
    await tester.sendKeyUpEvent(LogicalKeyboardKey.controlLeft);
    await tester.pumpAndSettle();
    expect(copied, 'line keyboard only');
    expect(find.byType(AdaptiveTextSelectionToolbar), findsNothing);
    expect(tester.takeException(), isNull);
  }, variant: TargetPlatformVariant.only(TargetPlatform.android));

  testWidgets('menu uses viewport fallback without a pointer and after keyboard selection', (tester) async {
    usePhoneView(tester);
    await tester.pumpWidget(
      testApp(
        const Scaffold(
          body: SizedBox(height: 300, child: LogView(lines: ['line keyboard selection'])),
        ),
      ),
    );
    await tester.pumpAndSettle();
    final region = tester.state<SelectableRegionState>(find.byType(SelectableRegion));
    final viewport = tester.getRect(find.byType(LogView));
    final media = MediaQuery.of(tester.element(find.byType(Overlay).first));
    final visible = viewport.intersect(
      Rect.fromLTRB(0, media.padding.top, media.size.width, media.size.height - media.padding.bottom),
    );
    final expected = visible.center - const Offset(0, 12);
    region.selectAll(SelectionChangedCause.toolbar);
    await tester.pumpAndSettle();
    expect(
      tester.widget<AdaptiveTextSelectionToolbar>(find.byType(AdaptiveTextSelectionToolbar)).anchors.primaryAnchor,
      expected,
    );
    region.hideToolbar();
    await tester.pumpAndSettle();
    final paragraph = tester.renderObject<RenderParagraph>(
      find.descendant(of: find.text('line keyboard selection'), matching: find.byType(RichText)),
    );
    final word = paragraph.getBoxesForSelection(const TextSelection(baseOffset: 0, extentOffset: 4)).first.toRect();
    final pointer = paragraph.localToGlobal(word.center);
    await tester.longPressAt(pointer);
    await tester.pumpAndSettle();
    expect(
      tester.widget<AdaptiveTextSelectionToolbar>(find.byType(AdaptiveTextSelectionToolbar)).anchors.primaryAnchor,
      pointer - const Offset(0, 12),
    );
    await tester.sendKeyDownEvent(LogicalKeyboardKey.controlLeft);
    await tester.sendKeyEvent(LogicalKeyboardKey.keyA);
    await tester.sendKeyUpEvent(LogicalKeyboardKey.controlLeft);
    await tester.pumpAndSettle();
    region.selectAll(SelectionChangedCause.toolbar);
    await tester.pumpAndSettle();
    expect(
      tester.widget<AdaptiveTextSelectionToolbar>(find.byType(AdaptiveTextSelectionToolbar)).anchors.primaryAnchor,
      expected,
    );
    expect(tester.takeException(), isNull);
  }, variant: TargetPlatformVariant.only(TargetPlatform.android));
}
