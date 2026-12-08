import 'package:dsh_app/runtime/runtime_bridge.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('test/personal-root-plan');
  tearDown(
    () => TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(channel, null),
  );

  test('exports through the private native method without issuing start or stop', () async {
    final calls = <MethodCall>[];
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      return {'path': '/app/runtime/root-session/host-plan.json', 'uid': 10461, 'port': 3087, 'runtimeVersion': 'test'};
    });
    final result = await RuntimeBridge(methods: channel).exportPersonalRootPlan(port: 3087);
    expect(calls, hasLength(1));
    expect(calls.single.method, 'exportPersonalRootPlan');
    expect(calls.single.arguments, {'port': 3087});
    expect(result['uid'], 10461);
  });
  test('invalid port is rejected before a channel call', () async {
    final calls = <MethodCall>[];
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      return null;
    });
    final bridge = RuntimeBridge(methods: channel);
    await expectLater(bridge.exportPersonalRootPlan(port: 0), throwsArgumentError);
    await expectLater(bridge.exportPersonalRootPlan(port: 65536), throwsArgumentError);
    expect(calls, isEmpty);
  });
  test('native idle refusal stays a stable error; no fallback start', () async {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(channel, (call) async {
      throw PlatformException(code: 'runtime_not_stopped');
    });
    await expectLater(
      RuntimeBridge(methods: channel).exportPersonalRootPlan(),
      throwsA(isA<PlatformException>().having((error) => error.code, 'code', 'runtime_not_stopped')),
    );
  });
  test('explicit root start uses one native entry and existing stop, without exporting secrets', () async {
    final calls = <MethodCall>[];
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      return null;
    });
    final bridge = RuntimeBridge(methods: channel);
    await bridge.startPersonalRoot(phoneStorage: true);
    await bridge.stop();
    expect(calls.map((call) => call.method), ['startPersonalRoot', 'stop']);
    expect(calls.first.arguments, {'phoneStorage': true, 'mode': 'normal', 'visualReplies': true});
  });
  test('ordinary start leaves owner selection native and passes no secret environment by default', () async {
    final calls = <MethodCall>[];
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      return null;
    });
    final bridge = RuntimeBridge(methods: channel);
    await bridge.start();
    await bridge.setPersonalRoot(false);
    await bridge.start(mode: EngineMode.safe);
    expect(calls.map((call) => call.method), ['start', 'setPersonalRoot', 'start']);
    expect(calls.first.arguments, {
      'env': <String, String>{},
      'phoneStorage': false,
      'mode': null,
      'visualReplies': true,
    });
    expect(calls[1].arguments, {'enabled': false});
    expect((calls.last.arguments as Map)['mode'], 'safe');
    expect((calls.last.arguments as Map).containsKey('personalRoot'), isFalse);
  });
  test('a failed default start propagates without another start method', () async {
    final calls = <MethodCall>[];
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      throw PlatformException(code: 'runtime_start_blocked');
    });
    await expectLater(RuntimeBridge(methods: channel).start(), throwsA(isA<PlatformException>()));
    expect(calls.map((call) => call.method), ['start']);
  });
  test('Root preference survives native status updates and defaults on when unset', () {
    expect(RuntimeStatus.fromMap({'phase': 'installed'}).personalRootEnabled, isTrue);
    final status = RuntimeStatus.fromMap({'phase': 'installed', 'personalRootEnabled': false});
    expect(status.personalRootEnabled, isFalse);
    expect(status.launchDiagnostics['personalRootEnabled'], isFalse);
  });
  test('missing or mismatched native output is not accepted as a plan', () async {
    final bridge = RuntimeBridge(methods: channel);
    for (final value in [
      null,
      {'path': '/app/plan', 'uid': 10461, 'port': 3087},
    ]) {
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(
        channel,
        (call) async => value,
      );
      await expectLater(
        bridge.exportPersonalRootPlan(),
        throwsA(isA<PlatformException>().having((error) => error.code, 'code', 'root_plan_invalid_response')),
      );
    }
  });
}
