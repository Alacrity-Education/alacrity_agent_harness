import assert from 'node:assert/strict';
import { test } from 'node:test';

import type Anthropic from '@anthropic-ai/sdk';

import { runAgent } from '../src/agent.ts';
import type { RunnerConfig } from '../src/config.ts';
import { parseRunRequest } from '../src/contract.ts';
import type { ConnectServers } from '../src/mcp.ts';
import { validRequest } from './fixtures.ts';

const config: RunnerConfig = { port: 0, sharedSecret: 's', model: 'claude-opus-5-5', effort: 'medium', maxTokens: 16000 };

/** A message as the Tool Runner yields it. Only the fields the runner reads. */
function message(stopReason: string, content: unknown[], tokens = { input: 1000, output: 100 }) {
  return {
    stop_reason: stopReason,
    content,
    usage: { input_tokens: tokens.input, output_tokens: tokens.output, cache_read_input_tokens: 0, cache_creation_input_tokens: 0 },
  };
}

/** A fake Anthropic client whose Tool Runner yields the given messages and records its parameters. */
function fakeAnthropic(messages: unknown[]) {
  const calls: { params: Record<string, unknown>; options: { signal?: AbortSignal } }[] = [];
  const anthropic = {
    beta: {
      messages: {
        toolRunner(params: Record<string, unknown>, options: { signal?: AbortSignal }) {
          calls.push({ params, options });
          return (async function* () {
            for (const m of messages) yield m;
          })();
        },
      },
    },
  } as unknown as Anthropic;
  return { anthropic, calls };
}

/** Pretends to connect: one KINA tool, no network. */
const connect = (toolNames = ['kina__search_parts']): ConnectServers => async () => ({
  tools: toolNames.map((name) => ({ name, input_schema: { type: 'object' }, run: async () => 'ok', parse: (x: unknown) => x })) as never,
  status: { kina: 'connected' },
  close: async () => {},
});

const request = () => parseRunRequest(validRequest());

test('a normal run returns the final text, the tools called, turns, usage and cost', async () => {
  const { anthropic, calls } = fakeAnthropic([
    message('tool_use', [{ type: 'tool_use', id: 't1', name: 'kina__search_parts', input: {} }]),
    message('end_turn', [{ type: 'text', text: 'Found 3 parts.' }]),
  ]);

  const result = await runAgent(request(), config, { anthropic, connect: connect() }, new AbortController().signal);

  assert.equal(result.error, null);
  assert.equal(result.text, 'Found 3 parts.');
  assert.deepEqual(result.toolsCalled, ['kina__search_parts']);
  assert.equal(result.numTurns, 2);
  assert.deepEqual(result.usage, { inputTokens: 2000, outputTokens: 200, cacheReadInputTokens: 0, cacheCreationInputTokens: 0 });
  assert.ok(Math.abs(result.costUsd - (2000 * 4 + 200 * 20) / 1_000_000) < 1e-9);
  assert.deepEqual(result.mcpStatus, { kina: 'connected' });

  // What was asked of the Tool Runner.
  const params = calls[0]!.params;
  assert.equal(params.model, 'claude-opus-5-5');
  assert.equal(params.max_iterations, 10);
  assert.equal(params.thread, false);
  assert.equal(params.fallbacks, 'default');
  assert.deepEqual(params.output_config, { effort: 'medium' });
  assert.deepEqual((params.tools as { name: string }[]).map((t) => t.name), ['kina__search_parts']);
  assert.deepEqual(params.messages, [
    { role: 'user', content: 'hi' },
    { role: 'assistant', content: 'hello' },
    { role: 'user', content: 'Find a 10uF 0805 capacitor' },
  ]);
  assert.ok(calls[0]!.options.signal instanceof AbortSignal);
});

test('no refusal fallback is requested for a model without it (Claude Haiku 5.5)', async () => {
  const { anthropic, calls } = fakeAnthropic([message('end_turn', [{ type: 'text', text: 'ok' }])]);
  const haiku: RunnerConfig = { ...config, model: 'claude-haiku-5-5' };

  const result = await runAgent(request(), haiku, { anthropic, connect: connect() }, new AbortController().signal);

  assert.equal(result.error, null);
  assert.equal(calls[0]!.params.model, 'claude-haiku-5-5');
  assert.equal('fallbacks' in calls[0]!.params, false);
  assert.equal('betas' in calls[0]!.params, false);
});

test('the run stops when the budget is exceeded', async () => {
  // 0.5 USD budget; one response of 200k input tokens costs 0.8 USD.
  const { anthropic } = fakeAnthropic([
    message('tool_use', [{ type: 'tool_use', id: 't1', name: 'kina__search_parts', input: {} }], { input: 200_000, output: 0 }),
    message('end_turn', [{ type: 'text', text: 'never reached' }]),
  ]);

  const result = await runAgent(request(), config, { anthropic, connect: connect() }, new AbortController().signal);

  assert.equal(result.error, 'budget');
  assert.equal(result.numTurns, 1);
  assert.equal(result.text, '');
});

test('hitting the turn cap while Claude still wants tools is max_turns', async () => {
  const { anthropic } = fakeAnthropic([message('tool_use', [{ type: 'tool_use', id: 't1', name: 'kina__search_parts', input: {} }])]);

  const result = await runAgent(request(), config, { anthropic, connect: connect() }, new AbortController().signal);

  assert.equal(result.error, 'max_turns');
});

test('a refusal is reported, not passed on as an answer', async () => {
  const { anthropic } = fakeAnthropic([message('refusal', [{ type: 'text', text: 'partial' }])]);

  const result = await runAgent(request(), config, { anthropic, connect: connect() }, new AbortController().signal);

  assert.equal(result.error, 'refusal');
  assert.equal(result.text, '');
});

test('a tool that is not a prefixed MCP tool of this run stops the run before calling Claude', async () => {
  const { anthropic, calls } = fakeAnthropic([message('end_turn', [{ type: 'text', text: 'x' }])]);

  const result = await runAgent(request(), config, { anthropic, connect: connect(['kina__search_parts', 'bash']) }, new AbortController().signal);

  assert.equal(result.error, 'tool_surface_violation');
  assert.equal(calls.length, 0);
});

test('the timer turns a slow run into a timeout', async () => {
  const anthropic = {
    beta: {
      messages: {
        toolRunner(_params: unknown, options: { signal: AbortSignal }) {
          return (async function* () {
            await new Promise((_resolve, reject) => options.signal.addEventListener('abort', () => reject(new Error('aborted'))));
          })();
        },
      },
    },
  } as unknown as Anthropic;
  const slow = parseRunRequest({ ...validRequest(), limits: { maxTurns: 10, maxBudgetUsd: 0.5, timeoutMs: 50 } });

  const result = await runAgent(slow, config, { anthropic, connect: connect() }, new AbortController().signal);

  assert.equal(result.error, 'timeout');
});
