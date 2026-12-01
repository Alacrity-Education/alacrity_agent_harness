/**
 * The POST /run contract between the Spring app and the runner (CONTEXT.md → The runner → Contract).
 */

export interface McpServerRef {
  /** Server name, e.g. "kina". Used as the tool name prefix. */
  name: string;
  /** Forwarder URL in the Spring app, e.g. http://app:8080/mcp/kina. */
  url: string;
  /** Per-run handle: the only credential the runner ever gets for this server. */
  handle: string;
}

export interface HistoryEntry {
  role: 'user' | 'assistant';
  text: string;
}

export interface RunLimits {
  maxTurns: number;
  maxBudgetUsd: number;
  timeoutMs: number;
}

export interface RunRequest {
  requestId: string;
  systemPrompt: string;
  history: HistoryEntry[];
  message: string;
  mcpServers: McpServerRef[];
  limits: RunLimits;
}

export type RunError = 'timeout' | 'budget' | 'max_turns' | 'refusal' | 'tool_surface_violation' | 'internal';

export interface RunUsage {
  inputTokens: number;
  outputTokens: number;
  cacheReadInputTokens: number;
  cacheCreationInputTokens: number;
}

export interface RunResult {
  requestId: string;
  text: string;
  mcpStatus: Record<string, 'connected' | 'failed'>;
  toolsCalled: string[];
  numTurns: number;
  usage: RunUsage;
  costUsd: number;
  error: RunError | null;
}

/** Server names become tool name prefixes, so they must be simple. */
const SERVER_NAME = /^[a-z][a-z0-9-]{0,30}$/;

export class InvalidRequestError extends Error {}

/** Checks the JSON body of POST /run. Throws InvalidRequestError with a short reason. */
export function parseRunRequest(body: unknown): RunRequest {
  const fail = (reason: string): never => {
    throw new InvalidRequestError(reason);
  };
  if (typeof body !== 'object' || body === null) fail('body must be an object');
  const b = body as Record<string, unknown>;

  const str = (key: string): string =>
    typeof b[key] === 'string' && (b[key] as string).length > 0 ? (b[key] as string) : fail(`${key} must be a non-empty string`);

  const history = Array.isArray(b.history) ? b.history : fail('history must be an array');
  for (const entry of history) {
    const e = entry as Record<string, unknown>;
    if ((e.role !== 'user' && e.role !== 'assistant') || typeof e.text !== 'string') {
      fail('history entries need role "user" or "assistant" and a text');
    }
  }

  const servers = Array.isArray(b.mcpServers) ? b.mcpServers : fail('mcpServers must be an array');
  const names = new Set<string>();
  for (const server of servers) {
    const s = server as Record<string, unknown>;
    if (typeof s.name !== 'string' || !SERVER_NAME.test(s.name)) fail('mcpServers[].name is invalid');
    if (names.has(s.name as string)) fail('mcpServers[].name must be unique');
    names.add(s.name as string);
    if (typeof s.url !== 'string' || !/^https?:\/\//.test(s.url)) fail('mcpServers[].url must be an http(s) URL');
    if (typeof s.handle !== 'string' || s.handle.length === 0) fail('mcpServers[].handle is required');
  }

  const l = (typeof b.limits === 'object' && b.limits !== null ? b.limits : fail('limits is required')) as Record<string, unknown>;
  const positive = (key: string): number =>
    typeof l[key] === 'number' && (l[key] as number) > 0 ? (l[key] as number) : fail(`limits.${key} must be a positive number`);

  return {
    requestId: str('requestId'),
    systemPrompt: str('systemPrompt'),
    history: history as HistoryEntry[],
    message: str('message'),
    mcpServers: servers as McpServerRef[],
    limits: { maxTurns: positive('maxTurns'), maxBudgetUsd: positive('maxBudgetUsd'), timeoutMs: positive('timeoutMs') },
  };
}
