import assert from 'node:assert/strict';
import type http from 'node:http';
import type { AddressInfo } from 'node:net';
import { after, before, test } from 'node:test';

import type { RunResult } from '../src/contract.ts';
import { createServer, secretMatches, type RunHandler } from '../src/server.ts';
import { validRequest } from './fixtures.ts';

const SECRET = 'test-secret';
let handler: RunHandler;
let server: http.Server;
let base: string;

before(async () => {
  server = createServer(
    { port: 0, sharedSecret: SECRET, model: 'claude-opus-5-5', effort: 'medium', maxTokens: 16000 },
    (request, signal) => handler(request, signal),
  );
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
  base = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
});
after(() => server.close());

const okResult = (requestId: string): RunResult => ({
  requestId,
  text: 'done',
  mcpStatus: {},
  toolsCalled: [],
  numTurns: 1,
  usage: { inputTokens: 1, outputTokens: 1, cacheReadInputTokens: 0, cacheCreationInputTokens: 0 },
  costUsd: 0,
  error: null,
});

const post = (body: unknown, secret: string | null = SECRET, signal?: AbortSignal) =>
  fetch(`${base}/run`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', ...(secret === null ? {} : { 'X-Runner-Secret': secret }) },
    body: typeof body === 'string' ? body : JSON.stringify(body),
    signal,
  });

test('health answers without the secret', async () => {
  const res = await fetch(`${base}/health`);
  assert.equal(res.status, 200);
  assert.deepEqual(await res.json(), { status: 'UP' });
});

test('a run needs the shared secret', async () => {
  handler = async () => assert.fail('must not run');
  assert.equal((await post(validRequest(), null)).status, 401);
  assert.equal((await post(validRequest(), 'wrong')).status, 401);
});

test('a bad body is rejected before running anything', async () => {
  handler = async () => assert.fail('must not run');
  assert.equal((await post('{not json')).status, 400);
  const res = await post({ ...validRequest(), message: '' });
  assert.equal(res.status, 400);
  assert.equal((await res.json()).reason, 'message must be a non-empty string');
});

test('a valid run returns the handler result', async () => {
  handler = async (request) => okResult(request.requestId);
  const res = await post(validRequest());
  assert.equal(res.status, 200);
  assert.deepEqual(await res.json(), okResult('req-1'));
});

test('other paths and methods are refused', async () => {
  assert.equal((await fetch(`${base}/nope`)).status, 404);
  assert.equal((await fetch(`${base}/run`)).status, 405);
});

test('closing the connection aborts the run', async () => {
  let aborted!: () => void;
  const wasAborted = new Promise<void>((resolve) => (aborted = resolve));
  handler = (request, signal) =>
    new Promise((resolve) => {
      signal.addEventListener('abort', () => {
        aborted();
        resolve(okResult(request.requestId));
      });
    });

  const client = new AbortController();
  const pending = post(validRequest(), SECRET, client.signal).catch(() => undefined);
  await new Promise((resolve) => setTimeout(resolve, 50));
  client.abort(); // Spring gave up (timeout) and closed the connection
  await pending;

  await wasAborted; // the test would hang here if the run were not aborted
});

test('secret comparison', () => {
  assert.equal(secretMatches('abc', 'abc'), true);
  assert.equal(secretMatches('abd', 'abc'), false);
  assert.equal(secretMatches('abcd', 'abc'), false);
  assert.equal(secretMatches(undefined, 'abc'), false);
  assert.equal(secretMatches(['abc'], 'abc'), false);
});
