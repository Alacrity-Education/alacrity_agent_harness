import assert from 'node:assert/strict';
import { test } from 'node:test';

import { InvalidRequestError, parseRunRequest } from '../src/contract.ts';
import { validRequest } from './fixtures.ts';


test('a valid request is accepted', () => {
  const request = parseRunRequest(validRequest());
  assert.equal(request.requestId, 'req-1');
  assert.equal(request.mcpServers[0]?.name, 'kina');
  assert.equal(request.limits.maxTurns, 10);
});

test('an empty server list is fine (the agent answers without tools)', () => {
  assert.doesNotThrow(() => parseRunRequest({ ...validRequest(), mcpServers: [] }));
});

for (const [label, change] of [
  ['missing message', { message: '' }],
  ['history is not an array', { history: 'x' }],
  ['bad history role', { history: [{ role: 'system', text: 'x' }] }],
  ['server name with the separator', { mcpServers: [{ name: 'ki__na', url: 'http://a/mcp', handle: 'h' }] }],
  ['duplicate server names', { mcpServers: [{ name: 'kina', url: 'http://a/mcp', handle: 'h' }, { name: 'kina', url: 'http://b/mcp', handle: 'h' }] }],
  ['server url not http', { mcpServers: [{ name: 'kina', url: 'file:///etc/passwd', handle: 'h' }] }],
  ['missing handle', { mcpServers: [{ name: 'kina', url: 'http://a/mcp', handle: '' }] }],
  ['zero turns', { limits: { maxTurns: 0, maxBudgetUsd: 0.5, timeoutMs: 1000 } }],
] as const) {
  test(`rejected: ${label}`, () => {
    assert.throws(() => parseRunRequest({ ...validRequest(), ...change }), InvalidRequestError);
  });
}

test('rejected: not an object', () => {
  assert.throws(() => parseRunRequest(null), InvalidRequestError);
  assert.throws(() => parseRunRequest([]), InvalidRequestError);
});
