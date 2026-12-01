import type Anthropic from '@anthropic-ai/sdk';

import type { RunnerConfig } from './config.ts';
import type { RunError, RunRequest, RunResult, RunUsage } from './contract.ts';
import { connectServers, toolSurfaceViolations, type ConnectServers } from './mcp.ts';
import { costUsd, supportsServerSideFallback } from './pricing.ts';

export interface AgentDeps {
  anthropic: Anthropic;
  connect?: ConnectServers;
}

/**
 * One agent run: connect the MCP servers through the forwarder, let Claude use their tools through the
 * SDK's Tool Runner, and stop on the final answer, the turn cap, the budget or the timer.
 *
 * `signal` is aborted when the Spring app closes the connection; the run then stops as soon as possible.
 */
export async function runAgent(request: RunRequest, config: RunnerConfig, deps: AgentDeps, signal: AbortSignal): Promise<RunResult> {
  const timer = AbortSignal.timeout(request.limits.timeoutMs);
  const stop = AbortSignal.any([signal, timer]);
  const usage: RunUsage = { inputTokens: 0, outputTokens: 0, cacheReadInputTokens: 0, cacheCreationInputTokens: 0 };
  const result: RunResult = {
    requestId: request.requestId,
    text: '',
    mcpStatus: {},
    toolsCalled: [],
    numTurns: 0,
    usage,
    costUsd: 0,
    error: null,
  };

  const servers = await (deps.connect ?? connectServers)(request.mcpServers, stop);
  result.mcpStatus = servers.status;
  try {
    const violations = toolSurfaceViolations(servers.tools, request.mcpServers);
    if (violations.length > 0) {
      console.error(`Tool surface check failed for request ${request.requestId}: ${violations.join(', ')}`);
      return { ...result, error: 'tool_surface_violation' };
    }

    const runner = deps.anthropic.beta.messages.toolRunner(
      {
        model: config.model,
        max_tokens: config.maxTokens,
        max_iterations: request.limits.maxTurns,
        // Send the full history every turn instead of using a server-side message thread:
        // the runner keeps no state, and the conversation is short.
        thread: false,
        system: request.systemPrompt,
        messages: [
          ...request.history.map((entry) => ({ role: entry.role, content: entry.text })),
          { role: 'user' as const, content: request.message },
        ],
        tools: servers.tools,
        output_config: { effort: config.effort },
        // If a request is refused, let the API retry it on a fallback model it picks by refusal category.
        // Only for models that offer it (not Claude Haiku 5.5).
        ...(supportsServerSideFallback(config.model)
          ? { betas: ['server-side-fallback-2026-07-01'], fallbacks: 'default' as const }
          : {}),
      },
      { signal: stop },
    );

    let last: Anthropic.Beta.Messages.BetaMessage | undefined;
    for await (const message of runner) {
      last = message;
      result.numTurns++;
      addUsage(usage, message.usage);
      for (const block of message.content) {
        if (block.type === 'tool_use') result.toolsCalled.push(block.name);
      }
      // Checked after each response, so a run can go over the budget by one response.
      if (costUsd(config.model, usage) > request.limits.maxBudgetUsd) {
        result.error = 'budget';
        break; // leaving the loop stops the runner: no further tool calls or requests
      }
    }

    if (result.error === null) {
      result.error = finalError(last);
      if (last && result.error === null) {
        result.text = last.content
          .filter((block) => block.type === 'text')
          .map((block) => block.text)
          .join('\n')
          .trim();
      }
    }
  } catch (error) {
    if (timer.aborted) {
      result.error = 'timeout';
    } else if (signal.aborted) {
      throw error; // the caller is gone; nobody will read the result
    } else {
      console.error(`Run ${request.requestId} failed: ${(error as Error).name}: ${(error as Error).message}`);
      result.error = 'internal';
    }
  } finally {
    await servers.close();
  }
  result.costUsd = costUsd(config.model, usage);
  return result;
}

/** Why the last response is not a usable final answer, or null if it is. */
function finalError(last: Anthropic.Beta.Messages.BetaMessage | undefined): RunError | null {
  if (!last) return 'internal';
  switch (last.stop_reason) {
    case 'refusal':
      return 'refusal';
    case 'tool_use':
      return 'max_turns'; // the Tool Runner stopped at max_iterations while Claude still wanted tools
    default:
      return null;
  }
}

function addUsage(total: RunUsage, usage: Anthropic.Beta.Messages.BetaUsage): void {
  total.inputTokens += usage.input_tokens;
  total.outputTokens += usage.output_tokens;
  total.cacheReadInputTokens += usage.cache_read_input_tokens ?? 0;
  total.cacheCreationInputTokens += usage.cache_creation_input_tokens ?? 0;
}
