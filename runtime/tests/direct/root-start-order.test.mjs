import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

// Source-order regression for DshProcess's Android-only orchestration.
// L2sMigrationTest separately exercises actual temporary-file conversion.
const source = readFileSync(new URL('../../../app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/DshProcess.kt', import.meta.url), 'utf8');
const start = source.slice(source.indexOf('    fun start('), source.indexOf('    private fun prepareBuilder('));
const at = (text) => {
  const position = start.indexOf(text);
  assert.notEqual(position, -1, `missing startup step: ${text}`);
  return position;
};

test('Root checks final Direct compatibility only after existing link preparation', () => {
  const initial = at('DirectLaunch.select(rootfs, directEngine, safe, directFailed)');
  const migrate = at('if (tidy && cleanup.complete) selection = tidyLinks(binds, personalRoot)');
  const requireDirect = at('check(!personalRoot || selection.direct)');
  const builder = at('val builder = prepareBuilder(');
  assert.ok(initial < migrate && migrate < requireDirect && requireDirect < builder);
  assert.doesNotMatch(start.slice(0, migrate), /check\(!personalRoot[^\n]*selection\.direct/);
});

test('Root confirms idle ownership and normal profile before converting PRoot links', () => {
  const normal = at('check(!personalRoot || !safe)');
  const idle = at('check(snapshot.observed && RuntimeProcessOwnership.owned(');
  const migrate = at('selection = tidyLinks(binds, personalRoot)');
  assert.ok(normal < idle && idle < migrate);
});

test('A failed preparation retains its reason and cannot reach the Root spawn', () => {
  const guard = at('check(!personalRoot || selection.direct)');
  const reason = at('personal root direct preparation failed: ${selection.fallbackReason');
  const spawn = at('PersonalRootSession.prepare(');
  assert.ok(guard < reason && reason < spawn);
  assert.match(source, /if \(personalRoot\) "Root launch stopped" else "compatible launch this time"/);
});
