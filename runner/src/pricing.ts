import type { RunUsage } from './contract.ts';

/**
 * What the runner needs to know per model. Prices in USD per million tokens; check them against
 * Anthropic's pricing page when adding or changing a model.
 */
interface ModelInfo {
  input: number;
  output: number;
  cacheRead: number;
  cacheWrite: number;
  /** Whether the API can retry a refused request on a fallback model (`fallbacks: "default"`). */
  serverSideFallback: boolean;
}

const MODELS: Record<string, ModelInfo> = {
  // Cache writes are priced at 1.25x input (5-minute cache).
  'claude-opus-5-5': { input: 4, output: 20, cacheRead: 0.2, cacheWrite: 5, serverSideFallback: true },
  // Prices for prompts up to 100K tokens (above that: 0.50 / 2.50). Cache prices assumed at the usual
  // 0.1x (read) and 1.25x (write) of input: confirm on the pricing page.
  'claude-haiku-5-5': { input: 0.1, output: 0.5, cacheRead: 0.01, cacheWrite: 0.125, serverSideFallback: false },
};

/** Whether refused requests can be retried on a fallback model by the API for this model. */
export function supportsServerSideFallback(model: string): boolean {
  return MODELS[model]?.serverSideFallback ?? false;
}

/** Throws at startup if the model has no known price, so the budget can always be enforced. */
export function assertKnownModel(model: string): void {
  if (!MODELS[model]) {
    throw new Error(`No price known for model "${model}"; add it to src/pricing.ts`);
  }
}

/** Estimated cost of a run. An estimate: the invoice is the reference. */
export function costUsd(model: string, usage: RunUsage): number {
  const price = MODELS[model];
  if (!price) return 0;
  const perToken = (perMillion: number) => perMillion / 1_000_000;
  return (
    usage.inputTokens * perToken(price.input) +
    usage.outputTokens * perToken(price.output) +
    usage.cacheReadInputTokens * perToken(price.cacheRead) +
    usage.cacheCreationInputTokens * perToken(price.cacheWrite)
  );
}
