import { createHash, timingSafeEqual } from 'node:crypto';
import http from 'node:http';
import { fileURLToPath } from 'node:url';

import Anthropic from '@anthropic-ai/sdk';

import { runAgent } from './agent.ts';
import { loadConfig, type RunnerConfig } from './config.ts';
import { InvalidRequestError, parseRunRequest, type RunRequest, type RunResult } from './contract.ts';
import { assertKnownModel } from './pricing.ts';

const MAX_BODY_BYTES = 1024 * 1024;

export type RunHandler = (request: RunRequest, signal: AbortSignal) => Promise<RunResult>;

/**
 * The runner's HTTP API:
 *   POST /run     one agent run (needs X-Runner-Secret)
 *   GET  /health  liveness
 * Reachable only on the internal Docker network.
 */
export function createServer(config: RunnerConfig, handle: RunHandler): http.Server {
  return http.createServer(async (req, res) => {
    const url = req.url ?? '/';
    if (url === '/health' && req.method === 'GET') return send(res, 200, { status: 'UP' });
    if (url !== '/run') return send(res, 404, { error: 'not_found' });
    if (req.method !== 'POST') return send(res, 405, { error: 'method_not_allowed' });
    if (!secretMatches(req.headers['x-runner-secret'], config.sharedSecret)) return send(res, 401, { error: 'unauthorized' });

    let request: RunRequest;
    try {
      const body = await readBody(req);
      if (body === null) return send(res, 413, { error: 'too_large' });
      request = parseRunRequest(JSON.parse(body));
    } catch (error) {
      const reason = error instanceof InvalidRequestError ? error.message : 'body must be JSON';
      return send(res, 400, { error: 'bad_request', reason });
    }

    // Spring cancels a run by closing the connection: abort everything the run is doing.
    const controller = new AbortController();
    res.on('close', () => {
      if (!res.writableEnded) controller.abort();
    });

    const started = Date.now();
    try {
      const result = await handle(request, controller.signal);
      // One line per run, for the logs. Never message text or tool results.
      console.log(JSON.stringify({
        run: request.requestId,
        turns: result.numTurns,
        tools: result.toolsCalled.length,
        costUsd: Number(result.costUsd.toFixed(4)),
        error: result.error,
        ms: Date.now() - started,
      }));
      send(res, 200, result);
    } catch (error) {
      if (controller.signal.aborted) return; // the caller is gone
      console.error(`Run ${request.requestId} crashed: ${(error as Error).name}`);
      send(res, 500, { requestId: request.requestId, error: 'internal' });
    }
  });
}

/** Constant-time comparison, on digests so that the length of the secret doesn't leak either. */
export function secretMatches(given: string | string[] | undefined, expected: string): boolean {
  if (typeof given !== 'string') return false;
  const digest = (value: string) => createHash('sha256').update(value).digest();
  return timingSafeEqual(digest(given), digest(expected));
}

/** The request body as text, or null if it is larger than MAX_BODY_BYTES. */
async function readBody(req: http.IncomingMessage): Promise<string | null> {
  const chunks: Buffer[] = [];
  let size = 0;
  for await (const chunk of req) {
    size += (chunk as Buffer).length;
    if (size > MAX_BODY_BYTES) return null;
    chunks.push(chunk as Buffer);
  }
  return Buffer.concat(chunks).toString('utf8');
}

function send(res: http.ServerResponse, status: number, body: unknown): void {
  if (res.writableEnded || res.destroyed) return;
  res.writeHead(status, { 'Content-Type': 'application/json' });
  res.end(JSON.stringify(body));
}

// Started directly (npm start / node src/server.ts), not when imported by tests.
if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const config = loadConfig();
  assertKnownModel(config.model);
  const anthropic = new Anthropic(); // reads ANTHROPIC_API_KEY
  const server = createServer(config, (request, signal) => runAgent(request, config, { anthropic }, signal));
  server.listen(config.port, () => console.log(`AAH runner listening on port ${config.port} (model ${config.model})`));
  for (const event of ['SIGTERM', 'SIGINT'] as const) {
    process.on(event, () => server.close(() => process.exit(0)));
  }
}
