# AAH runner

Runs one Claude agent run per `POST /run` call from the AAH Spring app. Built on the **official Claude API SDK** (`@anthropic-ai/sdk`) with `@modelcontextprotocol/sdk`; it reaches MCP servers only through the Spring forwarder, using the per-run handles it is given. Design: [CONTEXT.md → The runner](../CONTEXT.md).

| File | What it does |
|---|---|
| `src/server.ts` | HTTP API: `POST /run` (needs `X-Runner-Secret`), `GET /health`; aborts the run when the caller disconnects |
| `src/contract.ts` | Request/response types and request validation |
| `src/mcp.ts` | One MCP client per server (forwarder URL + handle), tools renamed `<server>__<tool>`, the tool surface check |
| `src/agent.ts` | The run: Tool Runner, turn cap, budget, timer, refusal handling |
| `src/pricing.ts` | Model prices for the cost estimate and the budget |
| `src/config.ts` | Settings from the environment |

## Develop (in the dev container `aah-runner`)

```bash
npm test            # unit tests (no network, no API calls)
npm run typecheck
npm start           # reads its settings from the repository's .env (loaded into the container)
```

Settings, all from `.env`: `RUNNER_SHARED_SECRET`, `RUNNER_MODEL` and `RUNNER_EFFORT` are required (the runner refuses to start without them); `RUNNER_PORT` (8787) and `RUNNER_MAX_TOKENS` (16000) are optional; `ANTHROPIC_API_KEY` is read by the SDK.
