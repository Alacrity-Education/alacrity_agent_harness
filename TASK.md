# AAH – implementation tasks

## How to read this document

The design is in [CONTEXT.md](CONTEXT.md); this file only says **what to build, in which order**. Where a task is short, the details are in CONTEXT.md and the task points there.

Implement the tasks **in order**. Each task ends with a working, testable system and states what it exposes to the next one. Don't start a task before the previous one meets its acceptance criteria.

The order follows the architecture review in issue #1: fix the scaffold, prove the risky part (the agent reaching MCP servers through the forwarder) early, then build the path of a message.

The runner is built on the **official Claude API SDK** (`@anthropic-ai/sdk`), not the Claude Agent SDK (owner decision, see CONTEXT.md → *The runner*). Every pull request that touches the runner says so.

![AAH architecture](./AAH_architecture.png)

> Diagram source: [AAH_architecture.drawio](AAH_architecture.drawio). Re-export the PNG whenever it changes.

## Before every task

1. Read CONTEXT.md and inspect the repo (Maven, Java 27, Spring Boot 4.2.0, package layout, Security config, `runner/`).
2. Follow existing conventions. Don't add dependencies that already exist. Don't upgrade Spring Boot.
3. If something conflicts with existing code, **stop and report it**.
4. Every change comes with tests (unit, WireMock, Testcontainers) and keeps `.env.example` in sync.
5. End with a short summary: what was done, deviations, open issues.

---

## Task 1: Fix the scaffold

**Goal:** a clean base that starts only with valid configuration.

1. Rename the package `ro.alacrity.alacirtyagentharness` → `ro.alacrity.aah`, and the artifact `alacirtyagentharness` → `aah` (application class, test class, `spring.application.name`).
2. Replace `.env.example` (currently MeetMaster's) with the variables the app reads **now** (database, Redis if added, OIDC, `TRUST_PROXY_HEADERS`), in the format of CONTEXT.md. Later tasks add their own variables.
3. Authentik login: use `issuer-uri` (`OIDC_ISSUER_URI`) instead of the four endpoint variables, so the ID token's `iss` is checked. Principal name from `sub`, not from the display-name claim.
4. `RequiredSettingsValidator`: refuse to start if any bound `app.*` or OIDC setting still contains `${` or equals `change-me`.
5. Remove `HealthController` (it returns `"startus"`); add Spring Boot Actuator and expose only `health`.
6. `SecurityConfig`: health is public; everything else stays behind login for now. Tighten the CSP: no inline scripts, images only from `'self'`.
7. Remove the `DataSourceAutoConfiguration` exclude; add Flyway with an empty baseline migration.
8. `deploy/docker-compose.yml`: add the app service and Redis; publish nothing for PostgreSQL and Redis; bind the app to `127.0.0.1`. Add a `Dockerfile` for the app.
9. `.gitignore`: stop ignoring `mvnw*` (the wrapper is committed).

**Acceptance criteria**

- A test starts the context with a missing variable and one set to `change-me`, and both fail with a clear message.
- A test with a complete configuration (Testcontainers PostgreSQL) starts, and `/actuator/health` is `UP` without login.
- `docker compose config` shows no published ports for PostgreSQL and Redis.

---

## Task 2: Spike – runner through a minimal forwarder, against KINA

**Goal:** prove the riskiest part before building the rest. See CONTEXT.md → *The runner* and *The forwarder*.

1. ~~The runner's dev container~~ **Done:** `.devcontainer/runner/devcontainer.json` (`typescript-node:24`), with `@anthropic-ai/sdk` installed and pinned in `runner/package.json`.
2. Add `@modelcontextprotocol/sdk` (pinned) and write `runner/` in TypeScript: `POST /run` as in the contract, the shared secret header, one MCP client per server (Streamable HTTP to the forwarder URL with `Authorization: Bearer <handle>`), tools from `mcpTools()` renamed to `<server>__<tool>`, the Tool Runner (`anthropic.beta.messages.toolRunner`) with `RUNNER_MODEL` / `RUNNER_EFFORT`, refusal handling, the turn cap, the budget from `usage`, its own timer, and abort on connection close.
3. The **tool surface check**: refuse the run if any tool in the request to Claude is not one of the prefixed MCP tools of the servers in the run.
4. ~~A minimal forwarder in Spring at `/mcp/kina`~~ **Done, in full** (CONTEXT.md → *The forwarder*): handles, method policy, allowlist, `tools/list` filtering (JSON and event streams), `401` refresh-and-retry, `403`, audit. Tokens come from `MCP_KINA_DEV_TOKEN` until task 4.
5. A runner `Dockerfile`: non-root, read-only filesystem with tmpfs, capabilities dropped, no published port.

**Acceptance criteria**

- A real run asks KINA a question through the forwarder and returns text, `mcpStatus`, `toolsCalled`, turns, usage and cost.
- A tool that is not a prefixed MCP tool, added to the request on purpose, makes the run fail with `tool_surface_violation`.
- Two servers exposing the same tool name both work (prefixing).
- A non-allowlisted tool is absent from `tools/list` and a call to it gets a JSON-RPC error without reaching KINA.
- Closing the HTTP connection aborts the run.
- Write down in the summary anything the SDKs did differently from CONTEXT.md (Tool Runner hooks, MCP session header, streaming). If the Tool Runner can't enforce the limits or abort, switch to a manual loop and say so.

**Exposes:** the runner and the forwarder skeleton.

---

## Task 3: Webhook, directory sync and silent drop

**Goal:** the app receives WhatsApp messages, knows who sent them, and ignores everyone else completely. See CONTEXT.md → *Identity* and *Flows 1, 2, 5*.

1. `WhatsAppProperties` and the WhatsApp variables in `.env.example`.
2. `GET /webhook`: Meta handshake (`hub.mode=subscribe` and matching `hub.verify_token` → `hub.challenge`, otherwise `403`).
3. `POST /webhook` in the order of CONTEXT.md flow 1: signature on raw bytes → parse → identify → **unknown: 200 and stop** → stale check (`INBOUND_MAX_AGE`) → dedupe → async handling on a bounded executor. `/webhook` is public and excluded from CSRF.
4. `DirectorySyncJob` + `AuthentikUserClient` + `PhoneNumbers`: read all users with the phone attribute, normalize to E.164, reject invalid values, map duplicates to nobody, skip inactive users, keep the last good map on failure.
5. `WhatsAppClient` (`RestClient`, Graph API version as a property): `sendText` with splitting at 4096 characters and link previews off; retry 5xx/429 with backoff, never 4xx; never log the token.
6. `MarkdownToWhatsApp` conversion.
7. `BotMessages` with Romanian defaults.
8. For known users, a placeholder `MessageHandler` that replies "Salut {displayName}" (replaced in task 5).

**Acceptance criteria**

- Valid signature → `200`; tampered body or missing header → `401`. Handshake works and returns `403` with a wrong token.
- **A test that fails if an unknown sender causes any call to the Graph API, any Redis key or any runner call**, for each unknown case: no phone number, unparsable number, no account, duplicate number, inactive account.
- Messages older than `INBOUND_MAX_AGE` are dropped; a duplicate message id is handled once.
- Sync tests (WireMock Authentik): normalization, invalid value rejected, duplicate → nobody, Authentik down keeps the last map.
- WireMock tests for the JSON sent: text, long-text splitting, link previews off.
- Manual check through a tunnel: a registered number gets "Salut …", an unregistered one gets nothing (no blue ticks).

**Exposes:** `InboundMessage`, `UserIdentity`, `DirectoryService`, `WhatsAppClient`, `MessageHandler`, `BotMessages`.

---

## Task 4: Connect page against KINA

**Goal:** a user connects KINA once in the browser; the app holds the tokens and refreshes them safely. See CONTEXT.md → *Flow 4* and *Token refresh rules*.

1. `/connect` behind the Authentik login, keyed by the user UUID (`sub`). States: Conectat / Neconectat / Necesită reconectare.
2. Discovery from `MCP_<SERVER>_URL` (protected-resource metadata → authorization server metadata).
3. Dynamic client registration once per server, stored in `mcp_oauth_client`; re-register on `invalid_client`. Support client auth `client_secret_basic` and `none`.
4. Authorization code + PKCE S256 with `resource` on authorize and token requests, and the configured narrowest scopes. Prefer Spring Security's OAuth2 client support (`OAuth2AuthorizedClientManager`, an encrypted JPA-backed `OAuth2AuthorizedClientService`).
5. `McpTokenService`: refresh under a row lock per `(user, server)`, store the new pair in the same transaction, `invalid_grant` → `NEEDS_ATTENTION`, deletion only on disconnect or after `CONNECTION_FAILURE_GRACE`.
6. Disconnect: revoke if the server has a revocation endpoint, then delete.
7. `/conectare` command: reply with the connect URL and the connection states.
8. Remove connections of users who disappear from the directory sync.

**Acceptance criteria**

- WireMock MCP authorization server: discovery, registration, `resource` and scopes on both requests, PKCE, single-use state bound to the session user.
- Two concurrent refreshes for the same user and server result in exactly one refresh call.
- `invalid_grant` marks the connection and keeps it; repeated failures beyond the grace period delete it.
- `invalid_client` triggers a new registration.
- Manual check against the real KINA: connect, see "Conectat", disconnect.
- Then repeat the manual check against the InvenTree **beta** instance.

**Exposes:** `McpConnection`, `McpTokenService`, the connect page.

---

## Task 5: Wire Spring to the runner

**Goal:** a known user's question is answered by the agent using that user's MCP connections, through the forwarder. See CONTEXT.md → *Flow 3*, *The forwarder*, *Flow 6*.

1. `RunHandleRegistry`: random per-run handles mapped to `(user, request, server)`, removed when the run ends or times out.
2. Complete the forwarder: method policy (deny by default, batches rejected), allowlist on `tools/call` and every `tools/list` page, `GET` → `405`, `DELETE` forwarded, user token from `McpTokenService`, `401` → refresh and retry once, `403` → tool error, refresh failure → tool error + `NEEDS_ATTENTION`, one audit line per tool call.
3. `RunnerClient`: `POST /run` with the shared secret, `RUN_TIMEOUT` enforced by closing the connection.
4. `HistoryService`: store text-only exchanges keyed by user UUID; send the last `HISTORY_MAX_EXCHANGES` within `HISTORY_TTL`; cleanup job; `/reset`.
5. Replace the placeholder handler: build the run request (system prompt, history, message, connected servers with handles, limits), call the runner, store history, audit, deliver.
6. Reply delivery: same user key check before sending, Markdown conversion, generic error on failure, reconnect hint when a server is `failed` or needs attention.

**Acceptance criteria**

- Forwarder tests: each disallowed method, a batch, a non-allowlisted call (server not contacted), `tools/list` filtering across pages, `401` refresh-and-retry, `403`, expired handle.
- A handle stops working after its run ends.
- A reply for a number that now maps to another user is dropped.
- History: tool results never stored; old exchanges not sent; `/reset` clears.
- Manual end-to-end: ask a parts question on WhatsApp and get an answer from KINA.

---

## Task 6: Limits and pressure

**Goal:** the bot stays within its budget and degrades politely. See CONTEXT.md → *Flow 3, step 1*.

1. `AGENT_ENABLED` off switch.
2. `RateLimiter`: `USER_MESSAGES_PER_MINUTE`, `USER_MESSAGES_PER_DAY`, global `DAILY_BUDGET_USD` (from the costs the runner reports).
3. `RunCoordinator`: one run in flight per user (later messages are appended to the next turn), global `MAX_CONCURRENT_RUNS` with `RUN_QUEUE_WAIT`, then the "busy" reply.
4. No automatic retry of failed runs.

**Acceptance criteria**

- Tests for each limit, the off switch, the per-user queueing and the global cap.

---

## Task 7: Hardening and documentation

1. End-to-end test (Testcontainers + WireMock for Meta, Authentik and an MCP server, plus a fake runner): registered message → run → forwarder → reply; unknown sender → nothing at all.
2. README: setup for Meta, Authentik (subject mode UUID, phone attribute, service account), MCP servers, deployment with Caddy (never routing `/mcp/**`), local development with a tunnel.
3. Check that `AAH_architecture.drawio` still matches what was built, and re-export `AAH_architecture.png` from it.
4. Go through the **security invariants** in CONTEXT.md one by one and report the result, with the test that covers each.

---

## Out of scope for the MVP

See CONTEXT.md → *Out of scope for the MVP* (wiki, media, templates, write tools, any WhatsApp login).
