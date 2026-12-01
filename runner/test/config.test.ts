import assert from 'node:assert/strict';
import { test } from 'node:test';

import { loadConfig } from '../src/config.ts';

const complete = { RUNNER_SHARED_SECRET: 's3cret', RUNNER_MODEL: 'claude-opus-5-5', RUNNER_EFFORT: 'high' };

test('model and effort come from the environment', () => {
  const config = loadConfig(complete);
  assert.equal(config.model, 'claude-opus-5-5');
  assert.equal(config.effort, 'high');
  assert.equal(config.port, 8787);
});

for (const name of ['RUNNER_MODEL', 'RUNNER_EFFORT', 'RUNNER_SHARED_SECRET'] as const) {
  test(`refuses to start without ${name}`, () => {
    assert.throws(() => loadConfig({ ...complete, [name]: undefined }), new RegExp(name));
    assert.throws(() => loadConfig({ ...complete, [name]: '' }), new RegExp(name));
    assert.throws(() => loadConfig({ ...complete, [name]: 'change-me' }), new RegExp(name));
  });
}

test('refuses an unknown effort', () => {
  assert.throws(() => loadConfig({ ...complete, RUNNER_EFFORT: 'extreme' }), /RUNNER_EFFORT/);
});
