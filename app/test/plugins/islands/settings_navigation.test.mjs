// From the repository root: node --test app/test/plugins/islands/settings_navigation.test.mjs
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import test from 'node:test';

const app = new URL('../../../', import.meta.url);
function run(harness, asset, scenario) {
  const path = (relative) => fileURLToPath(new URL(relative, app));
  const args = [path(harness), path(asset), JSON.stringify(scenario)];
  return JSON.parse(execFileSync(process.execPath, args, { encoding: 'utf8' }));
}

const sections = [{ id: 'general', label: 'General' }, { id: 'example', label: 'Overview' }];
const selected = { settings: 'example', settingsLabels: ['Overview'] };

test('a settings island ignores a same-name button mounted inside the selected plugin', () => {
  const out = run('test/plugins/islands/support/island_page_harness.mjs', 'assets/islands/island.js', {
    target: 'settings', sections, cell: 'example', names: ['Overview'], pluginNav: 'Overview',
  });
  assert.equal(out.shown, 'example');
  assert.deepEqual(out.clicks, ['open settings:true', 'section:example']);
  assert.equal(out.messages.at(-1)?.t, 'ready');
});

test('the full Web settings opener confirms the host row after the plugin mounts a same-name tab', () => {
  const out = run('test/web/support/settings_page_harness.mjs', 'assets/web/dsh_web_open.js', {
    sections, open: selected, pluginNav: 'Overview',
  });
  assert.deepEqual(out.presses.map(({ name }) => name), ['direct', 'section:example']);
  assert.deepEqual(out.reports.map(({ ok, step }) => ({ ok, step })), [{ ok: true, step: null }]);
});

const island = (scenario) => run('test/plugins/islands/support/island_page_harness.mjs', 'assets/islands/island.js', scenario);

test('an attributed settings outlet from a different plugin cannot satisfy the requested section', () => {
  const out = island({ target: 'settings', sections, cell: 'example', names: ['Overview'],
    package: 'example-plugin', drawnPackage: 'other-plugin' });
  assert.equal(out.messages.at(-1)?.t, 'empty');
});

for (const row of [undefined, 'options']) {
  const name = row ? 'row' : 'bundle';
  const pkg = 'example-plugin';
  const config = { target: 'plugin-config', package: pkg, cell: row ? pkg + '#' + row : pkg, row };
  test(name + ' uses the selected detail form even when a summary appears first', () => {
    const out = island(config);
    assert.equal(out.messages.at(-1)?.t, 'ready');
    assert.equal(out.island, 'form');
    assert.equal(out.clicks.includes('toggle'), false);
  });
  test(name + ' rejects a summary with an empty form and a form owned by another package', () => {
    for (const extra of [{ summaryOnly: true }, { drawnPackage: 'other-plugin' }]) {
      const out = island({ ...config, ...extra });
      assert.equal(out.messages.at(-1)?.t, 'empty');
    }
  });
  test(name + ' remains available in renderers without detail form markers', () => {
    const out = island({ ...config, legacy: true });
    assert.equal(out.messages.at(-1)?.t, 'ready');
    assert.equal(out.island, 'form');
  });
}
