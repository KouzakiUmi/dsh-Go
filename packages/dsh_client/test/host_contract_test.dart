import 'dart:async';

import 'package:dsh_client/dsh_client.dart';
import 'package:test/test.dart';

import 'support/fake_dsh.dart';

String index(String version) => 'globalThis["__DSH_BOOT__"] = {"release":{"version":"$version"},"entries":[]}';

void main() {
  late FakeDsh host;
  setUp(() async => host = await FakeDsh.start());
  tearDown(() => host.close());

  Future<DshClient> connect({bool background = false}) async {
    final client = await DshClient.connect(baseUri: host.baseUri, token: FakeDsh.token, backgroundLists: background);
    addTearDown(client.close);
    return client;
  }

  for (final alpha4 in [false, true]) {
    for (final background in [false, true]) {
      test('authenticated ${alpha4 ? "alpha4" : "rc1"} routes; background=$background', () async {
        final version = alpha4 ? '0.2.3-alpha.4' : '0.2.2-rc.1';
        host.indexHtml = index(version);
        final catalog = alpha4 ? 'models/catalog' : 'session/modelCatalog';
        final init = alpha4 ? 'models/initializeDefaultModel' : 'session/initializeDefaultModel';
        final office = alpha4 ? 'officeKit/render' : 'officeToPdf/render';
        host.handlers[catalog] = (args) {
          expect(args, isEmpty);
          return {
            'ok': true,
            'value': {
              'default': {'provider': 'example', 'model': 'm'},
            },
          };
        };
        host.handlers[office] = (args) {
          expect(args, {'workspaceFileScopeId': 's', 'path': 'deck.pptx', 'priority': 'foreground'});
          return {
            'ok': true,
            'value': {
              'data': [37, 80],
              'missingFonts': ['Calibri'],
            },
          };
        };
        final client = await connect(background: background);
        expect((await client.listModels()).defaultSelection?.model, 'm');
        final preview = await client.renderOfficePdf('s', 'deck.pptx');
        expect(preview.pdf, [37, 80]);
        expect(preview.missingFonts, ['Calibri']);
        // Missing write route is a failure, not license to send another write.
        await expectLater(
          client.initializeDefaultModel(),
          throwsA(isA<DshHttpException>().having((e) => e.statusCode, 'status', 404)),
        );
        expect(host.rpcCalls.map((call) => call['method']), [catalog, office, init]);
        expect((host.rpcCalls.last['payload'] as Map)['args'], isEmpty);
        expect(host.requests.where((r) => r['path'] == '/' && r['cookie'] != null), hasLength(1));
      });
    }
  }

  test('a replaced generation cannot dispatch a write using an outstanding release read', () async {
    host.indexHtml = index('0.2.3-alpha.4');
    final started = Completer<void>();
    final release = Completer<void>();
    host.beforeIndex = () {
      started.complete();
      return release.future;
    };
    final client = await connect();
    final refused = expectLater(client.initializeDefaultModel(), throwsA(isA<DshCarrierLostException>()));
    await started.future;
    host.indexHtml = index('0.2.2-rc.1');
    host.beforeIndex = null;
    client.mux.reconnect();
    await client.mux.ready();
    release.complete();
    await refused;
    expect(host.rpcCalls, isEmpty);
    host.handlers['session/initializeDefaultModel'] = (_) => {'ok': true};
    await client.initializeDefaultModel();
    expect(host.rpcCalls.single['method'], 'session/initializeDefaultModel');
  });

  test('an unauthorized index does not select a route or replay login', () async {
    host.indexHtml = index('0.2.3-alpha.4');
    final client = await connect();
    host.acceptedAuthority = 'different-host';
    await expectLater(
      client.initializeDefaultModel(),
      throwsA(isA<DshHttpException>().having((e) => e.statusCode, 'status', 401)),
    );
    expect(host.rpcCalls, isEmpty);
    expect(host.requests.where((r) => r['path'] == '/'), hasLength(2)); // login + authenticated GET
  });
}
