/**
 * Runner settings, read once from the environment (the .env file) at startup.
 * The model and the effort have no defaults in code: they must be set in .env.
 * ANTHROPIC_API_KEY is read by the Anthropic SDK itself and never handled here.
 */

export type Effort = 'low' | 'medium' | 'high' | 'xhigh' | 'max';

export interface RunnerConfig {
  /** Port the HTTP server listens on (inside the internal Docker network only). */
  port: number;
  /** Secret the Spring app sends in X-Runner-Secret on every call. */
  sharedSecret: string;
  /** Claude model used for every run. */
  model: string;
  /** Thinking depth. */
  effort: Effort;
  /** Upper bound for one model response. */
  maxTokens: number;
}

const EFFORTS: readonly Effort[] = ['low', 'medium', 'high', 'xhigh', 'max'];

export function loadConfig(env: NodeJS.ProcessEnv = process.env): RunnerConfig {
  const sharedSecret = required(env, 'RUNNER_SHARED_SECRET');
  const model = required(env, 'RUNNER_MODEL');
  const effort = required(env, 'RUNNER_EFFORT') as Effort;
  if (!EFFORTS.includes(effort)) {
    throw new Error(`RUNNER_EFFORT must be one of ${EFFORTS.join(', ')}`);
  }
  return {
    port: Number(env.RUNNER_PORT || 8787),
    sharedSecret,
    model,
    effort,
    maxTokens: Number(env.RUNNER_MAX_TOKENS || 16000),
  };
}

/** Same rule as the Spring app: refuse to start with a missing, empty or example value. */
function required(env: NodeJS.ProcessEnv, name: string): string {
  const value = (env[name] ?? '').trim();
  if (value === '' || value.toLowerCase() === 'change-me') {
    throw new Error(`${name} is missing or still "change-me" (set it in .env)`);
  }
  return value;
}
