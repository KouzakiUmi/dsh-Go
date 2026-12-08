import assert from 'node:assert/strict';
import { once } from 'node:events';
import { mkdtemp, mkdir, readFile, writeFile, rm } from 'node:fs/promises';
import { createServer } from 'node:net';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { spawn } from 'node:child_process';
import test from 'node:test';

const source = await readFile(new URL('../../../app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/phone/PhoneGuest.kt', import.meta.url), 'utf8');
const relay = source.match(/const val RELAY_JS = """([\s\S]*?)"""/)?.[1];
assert.ok(relay, 'test must execute the actual App-generated relay');
const pathsModule = new URL('../../direct/paths.mjs', import.meta.url).href;
const guestConfig = '/var/lib/dsh-app/phone/bridge.json';

async function runRelay(mode, invalid = false) {
  const directory = await mkdtemp(join(tmpdir(), 'dsh-phone-relay-'));
  const root = join(directory, 'rootfs');
  const physicalConfig = join(root, guestConfig.slice(1));
  const fixtureSecret = 'synthetic-bridge-secret-not-for-logs';
  const sockets = new Set();
  let hello = 0;
  const peer = createServer(socket => {
    sockets.add(socket);
    socket.on('close', () => sockets.delete(socket));
    let input = '';
    socket.on('data', chunk => {
      input += chunk;
      const end = input.indexOf('\n');
      if (end < 0) return;
      assert.deepEqual(JSON.parse(input.slice(0, end)), { dshPhone: 1, token: fixtureSecret });
      hello++;
      input = '';
      socket.end('relay-connected\n');
    });
  });
  let child;
  try {
    await mkdir(join(root, 'var/lib/dsh-app/phone'), { recursive: true });
    peer.listen(0, '127.0.0.1');
    await once(peer, 'listening');
    const config = { v: 1, abstract: null, tcpPort: peer.address().port, token: fixtureSecret };
    await writeFile(physicalConfig, invalid ? JSON.stringify(config) + ' invalid-json' : JSON.stringify(config), { mode: 0o600 });
    const relayFile = join(directory, 'relay.cjs');
    await writeFile(relayFile, relay);
    const argv = [];
    if (mode !== 'compatible') {
      const preload = join(directory, 'direct-fixture.mjs');
      await writeFile(preload, `import { createPaths } from ${JSON.stringify(pathsModule)};\nglobalThis[Symbol.for('dsh.go.direct')] = createPaths(${JSON.stringify(root)});\n`);
      argv.push('--import=' + pathToFileURL(preload).href);
    }
    argv.push(relayFile, mode === 'guest-direct' ? guestConfig : physicalConfig);
    child = spawn(process.execPath, argv, { stdio: ['pipe', 'pipe', 'pipe'] });
    const stdout = [], stderr = [];
    child.stdout.on('data', chunk => stdout.push(chunk));
    child.stderr.on('data', chunk => stderr.push(chunk));
    const timeout = setTimeout(() => child.kill('SIGKILL'), 5000);
    const [code, signal] = await once(child, 'close');
    clearTimeout(timeout);
    return { code, signal, stdout: Buffer.concat(stdout).toString(), stderr: Buffer.concat(stderr).toString(), hello, fixtureSecret };
  } finally {
    if (child && child.exitCode === null && child.signalCode === null) child.kill('SIGKILL');
    for (const socket of sockets) socket.destroy();
    await new Promise(resolve => peer.close(resolve));
    assert.equal(directory.startsWith(join(tmpdir(), 'dsh-phone-relay-')), true);
    await rm(directory, { recursive: true, force: true });
  }
}

for (const mode of ['compatible', 'guest-direct', 'physical-direct']) {
  test(`phone relay authenticates using ${mode} configuration path`, async () => {
    const result = await runRelay(mode);
    assert.equal(result.signal, null, result.stderr);
    assert.equal(result.code, 0, result.stderr);
    assert.equal(result.hello, 1);
    assert.equal(result.stdout, 'relay-connected\n');
    assert.equal(result.stderr, '');
  });
}

test('malformed private bridge configuration never exposes its contents', async () => {
  const result = await runRelay('physical-direct', true);
  assert.equal(result.code, 1);
  assert.equal(result.hello, 0);
  assert.match(result.stderr, /phone control is not available \(.+: invalidConfig\)/);
  assert.doesNotMatch(result.stderr, new RegExp(result.fixtureSecret));
  assert.doesNotMatch(result.stderr, /tcpPort|invalid-json/);
});
