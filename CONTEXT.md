# AAH – WhatsApp channel: architecture context

## About this document

This is **background context**, not a task list. It describes the target design of AAH (alacrity agent harness), so that every task shares the same vocabulary, contracts and rules. Tasks are in [TASK.md](TASK.md).

- Implement only what the current task asks. Use this document to understand where that piece fits and which interfaces it must respect.
- Some components described here may not exist yet. Don't build them unless the current task asks for it.
- If the current task contradicts this document, follow the task, but **point out the contradiction** in your summary.
- This design follows the architecture review in issue #1, accepted in full by the owner.
- The diagram source is `AAH_architecture.drawio` (draw.io), redrawn for this design. `AAH_architecture.png` is an export of it; re-export the PNG whenever the `.drawio` changes. This document wins if they ever differ.

![AAH architecture](./AAH_architecture.png)

---

## Core principles

1. **Nobody logs in through WhatsApp.** Anyone can message a WhatsApp number, so the chat is never an authentication channel. An Authentik administrator puts the person's phone number on their Authentik account; the app only *looks up* who a number belongs to.
2. **Unknown numbers get nothing.** No reply, no read receipt, no typing indicator, no agent run, no Redis key. Enforced by code, not by agent instructions.
3. **Each MCP server decides what the user may do.** AAH knows nothing about groups or user rights. It connects to each MCP server as an OAuth client, once per user, in a browser behind the Authentik login, the same way claude.ai does.
4. **AAH decides what the agent may do.** The agent only reaches MCP servers through a forwarder inside the Spring app, which allows only an explicit allowlist of read-only tools per server.
5. **Keep it simple.** One Spring application owns everything. The agent runs in a small stateless runner, built on the **official Claude API SDK** (`@anthropic-ai/sdk`), that Spring calls over local HTTP. No message broker.

---

## Shape: one application plus a stateless agent runner

| Component | Responsibility |
|---|---|
| **WhatsApp Cloud API** (Meta) | Delivers user messages to the webhook and sends the app's messages to users. Official API only. |
| **AAH app** (Spring Boot, this repo) | The whole application: webhook, sender identification (directory sync), connect page, MCP tokens, the **forwarder**, conversation history, limits, calling the runner, delivering replies, audit. The only component with WhatsApp credentials and user tokens. |
| **Runner** (TypeScript, official Claude API SDK `@anthropic-ai/sdk`, `runner/` in this repo) | Runs one agent run per HTTP call. Owns nothing: no database, no Redis, no WhatsApp credentials, no list of MCP servers, no knowledge of users. Its only secret is the Anthropic API key. Internal network only. |
| **Authentik** | Identity provider. Source of truth for users and their phone numbers (user attribute). Logs users in on the connect page and on the MCP servers. |
| **PostgreSQL** | MCP connections (encrypted tokens), registered OAuth clients, conversation history, audit. |
| **Redis** | Webhook dedupe and OAuth `state` only. |
| **MCP servers** | KINA and InvenTree for the MVP (the wiki comes after the MVP). Each one decides what the user may do. |

```
WhatsApp ──webhook──▶ AAH app ──POST /run──▶ runner ──MCP (handle)──▶ AAH app /mcp/{server} ──MCP (user token)──▶ KINA / InvenTree
            ◀──reply──        ◀──result──
```

Accepted cost: a message in flight is lost if the app or the runner restarts (the webhook already processes asynchronously in memory). Acceptable at this scale.

---

## Identity

### Directory sync

- A scheduled job (`DIRECTORY_SYNC_INTERVAL`, default `5m`) reads **all** Authentik users that have the phone attribute, through the Authentik API with a read-only service token, and builds an in-memory map `E.164 phone → user`.
- Values are parsed and normalized to E.164 (`+` and digits). A value that is not valid E.164 is **rejected and logged**, never guessed.
- A number held by **two or more** accounts maps to nobody, and is logged.
- Inactive users are left out.
- If Authentik is unreachable, the last good map is kept and the failure is logged. Before the first successful sync the map is empty (everyone is unknown).
- Unknown numbers therefore never cause an Authentik call.

### Stable user key

- The user key is the Authentik user **UUID**. The Authentik OIDC provider used for the connect page is configured with subject mode **"Based on the User's UUID"**, so the OIDC `sub` equals the UUID the API returns. Both sides share one immutable identifier.
- Never key anything by username (a deleted username can be given to a new person) or display name (two people can share one). The display name is only for display.
- `mcp_connection`, `conversation_message` and audit rows are keyed by the user key.
- When a user disappears from the sync or is deactivated: revoke (where supported) and delete their MCP connections and history.

### What counts as unknown

The sender is unknown when: the payload has no phone number (WhatsApp usernames / business-scoped user ids roll out during 2026), the number can't be parsed, no account has it, two accounts have it, or the account is inactive.

```java
record UserIdentity(UUID userKey, String username, String displayName) {}
// DirectoryService: Optional<UserIdentity> findByPhone(String e164)  — in-memory map, no I/O.
```

---

## Flows

### 1. Inbound message (webhook)

Order of work, in `POST /webhook`:

1. Verify `X-Hub-Signature-256` over the **raw body** (constant-time). Invalid → `401`.
2. Parse `entry[].changes[].value.messages[]`. Ignore `statuses[]`.
3. Identify the sender with `DirectoryService`. **Unknown → return `200` and stop.** No Graph API call, no Redis key, no runner call; only a metric counter.
4. Drop messages whose WhatsApp `timestamp` is older than `INBOUND_MAX_AGE` (default `5m`): after downtime Meta redelivers old messages.
5. Dedupe by message id (`SET wamid:{id} 1 NX EX 86400`).
6. Return `200` and process asynchronously on a bounded executor.

Read receipts or typing indicators, if added, are sent only for known users, after step 3.

### 2. Handling a known user's message

| Incoming | Action |
|---|---|
| `/reset` | delete the user's conversation history, confirm |
| `/conectare` | reply with the connect page URL and the state of each MCP connection |
| text | run the agent (flow 3) |
| unsupported type | reply "doar mesaje text deocamdată" |

### 3. Agent run

1. **Limits** (all in Spring):
   - global off switch `AGENT_ENABLED`;
   - per-user limits `USER_MESSAGES_PER_MINUTE`, `USER_MESSAGES_PER_DAY`, and a global `DAILY_BUDGET_USD`;
   - **one run in flight per user**: messages that arrive meanwhile are appended to that user's next turn;
   - a global cap `MAX_CONCURRENT_RUNS` (each run holds an API stream and MCP sessions open for up to `RUN_TIMEOUT`); a short bounded wait (`RUN_QUEUE_WAIT`), then a "ocupat, încearcă din nou" reply.
2. Load recent history (flow 6).
3. Create a **per-run handle** for each connected MCP server (random, mapped to one user and one request, removed when the run ends or times out).
4. `POST /run` to the runner (contract below), with a wall-clock timeout `RUN_TIMEOUT`, enforced by closing the connection (the runner aborts the run).
5. Store the exchange in history, write the audit row, deliver the reply (flow 5).
6. No automatic retry of a failed run. The user gets a generic error and can ask again.
7. If the runner reports an MCP server as `failed`, or the forwarder flagged the connection as needing attention, the reply tells the user to reconnect that server with `/conectare`.

### 4. Connecting MCP servers (connect page)

1. `https://<host>/connect`, behind the Authentik OIDC login (`oauth2Login` with `issuer-uri`). Lists each configured MCP server as **Conectat / Neconectat / Necesită reconectare**, with Connect / Disconnect.
2. Connect starts an authorization code flow with **PKCE S256** against that MCP server's authorization server, with:
   - `resource=<MCP URL>` on the authorize **and** token requests (required by the MCP spec; InvenTree and the wiki validate it);
   - the **narrowest read scopes** configured for that server (never empty: an empty scope on InvenTree grants everything the user may hold).
3. Endpoints are **discovered** from the MCP URL: `/.well-known/oauth-protected-resource`, then the authorization server metadata.
4. The OAuth client is **registered once per server** (dynamic client registration, `grant_types` including `refresh_token`) and stored in PostgreSQL. If the server answers `invalid_client` (or an error page at authorize), register again: all the servers delete unused clients.
5. The `state` is random, single-use, short-lived, and bound to the session's user key. The callback checks it, exchanges the code and stores the tokens encrypted.
6. If the MCP server refuses the user, nothing is stored and the page says so. AAH doesn't know or care why.
7. Disconnect revokes the tokens if the server has a revocation endpoint (the wiki has none), then deletes them locally.

Prefer Spring Security's OAuth2 client support (`oauth2Client()`, `OAuth2AuthorizedClientManager`, an encrypted JPA-backed `OAuth2AuthorizedClientService`) over a hand-written client. It already implements PKCE, state, public clients and refresh; discovery from the protected-resource metadata, dynamic registration and the `resource` parameter are added around it.

### 5. Reply delivery

- Before sending, check that the phone number still maps to the **same user key** as the request. Otherwise drop the reply.
- Convert the model's Markdown to WhatsApp formatting.
- Send with **link previews off**. Split text longer than 4096 characters, preferring paragraph or sentence boundaries.
- Errors become a generic message ("A apărut o eroare, încearcă din nou."). Internal details never reach the user.

### 6. Conversation history

- Spring owns the history; the runner is stateless (`persistSession: false`).
- Stored in PostgreSQL as text only: the user's message and the reply, **never tool results**. Follow-up questions work from what was said, and nothing fetched with earlier permissions is replayed.
- Keyed by the user key, never by phone number. If a number moves to another account, the new owner sees nothing of the old history.
- Only the last `HISTORY_MAX_EXCHANGES` exchanges (default 10) within `HISTORY_TTL` (default `6h`) are sent; older rows are deleted by a cleanup job.
- `/reset` deletes the user's history.

---

## The forwarder (`/mcp/{server}` in the Spring app)

The runner's MCP URLs point at Spring, for example `http://app:8080/mcp/kina`, with the per-run handle as the bearer token. The forwarder is the only path from the agent to an MCP server.

- **Reachability:** only from the runner's internal network. The reverse proxy (Caddy) does not route `/mcp/**`. A handle is useless outside its run.
- **Upstream:** the URL comes from configuration by server name, never from the request. Spring replaces `Authorization` with the user's current access token and forwards only the MCP headers (`Mcp-Session-Id`, `MCP-Protocol-Version`, `Accept`, `Last-Event-ID`).
- **Method policy (deny by default):** allowed JSON-RPC methods are `initialize`, `notifications/initialized`, `ping`, `tools/list`, `tools/call`. JSON-RPC batches (arrays) are rejected.
- **Tool allowlist:** `tools/call` is forwarded only if the tool name is on that server's allowlist (`MCP_<SERVER>_ALLOWED_TOOLS`); otherwise Spring answers with a JSON-RPC error and does not contact the server. `tools/list` results have every non-allowlisted tool removed, on every page. The allowlist is by **name**, not by the server's read-only hint, so a tool added later is unavailable until someone lists it.
- **Transport:** responses are `application/json` or `text/event-stream`; stream them through. Only `tools/list` is buffered and rewritten. `GET` → `405`. `DELETE` is forwarded.
- **Auth errors:** an upstream `401` → refresh (under the lock, see below) and retry once; this works in the middle of a run. A `403` → the user lost permission; return a tool error, don't refresh. If the refresh fails, return a tool error saying the connection needs attention, and mark the connection.
- **Audit:** one line per tool call: user key, request id, server, tool, duration, outcome. No arguments or results.
- Built as a plain controller with an HTTP client. A generic reverse proxy doesn't fit, because the policy needs the parsed JSON-RPC message.

Starting allowlists:

- **KINA:** `search_parts`, `search_parts_batch`, `get_part`, `list_distributors`
- **InvenTree:** `search_parts`, `get_part`, `list_parts`, `search_part_categories`, `list_part_categories`, `get_stock`, `get_stock_item`, `search_stock_locations`, `get_stock_location`, `list_stock_locations`. **Not** `search_part_images` (marked read, but it sends the query to Google with the instance's key).

### Token refresh rules

All servers rotate the refresh token on every use, and KINA revokes the previous access token on refresh.

- **One refresh at a time per `(user, server)`**: a database row lock around "read token → refresh → store".
- Store the new pair in the same transaction, before using it. If the response is lost, the connection is marked as needing reconnection and the connect page shows it.
- **`invalid_grant` does not delete the connection.** KINA and InvenTree also return it while Authentik is temporarily unreachable. Mark the connection `NEEDS_ATTENTION` and retry later; delete only on user disconnect or after repeated failures over `CONNECTION_FAILURE_GRACE` (default `24h`).

```java
enum McpConnectionStatus { CONNECTED, NEEDS_ATTENTION }
```

---

## The runner

### SDK choice: the official Claude API SDK

The runner uses the **official Claude API SDK for TypeScript, `@anthropic-ai/sdk`**, not the Claude Agent SDK (`@anthropic-ai/claude-agent-sdk`). This is an owner decision.

- The Agent SDK is Claude Code packaged as a library: it starts a `claude` subprocess with a shell, file and web tools that would have to be locked down and checked on every run. The Claude API SDK has **no built-in tools at all**: the model only ever sees the tools the runner sends in the request. The attack surface is smaller by construction, and there is nothing to lock down inside the process.
- The cost is that the runner owns the small amount of glue the Agent SDK would have provided: an MCP client per server, the tool loop, and the limits.

Building blocks (pinned versions in `runner/package.json`):

- **`@anthropic-ai/sdk`**: the Messages API. The tool loop uses the SDK's **Tool Runner** (`anthropic.beta.messages.toolRunner(...)`), or a manual loop if the spike shows the Tool Runner's hooks don't fit.
- **`@anthropic-ai/sdk/helpers/beta/mcp`**: `mcpTools(tools, mcpClient)` turns the tools listed by an MCP client into runnable tools for the Tool Runner.
- **`@modelcontextprotocol/sdk`**: the MCP client. One `Client` per server in the request, over Streamable HTTP, pointed at the forwarder URL with `Authorization: Bearer <handle>`.

### How a run works

1. Validate the shared secret and the request.
2. For each server in `mcpServers`: connect an MCP client to its forwarder URL with the handle, `initialize`, then `tools/list` (already filtered by the forwarder). A server that fails to connect is reported as `failed` and left out; the run continues without it.
3. Build the tool list. Tool names are prefixed with the server name (`kina__search_parts`, `inventree__get_part`), because two servers can expose the same tool name; the runner maps the prefixed name back to the right client when Claude calls it.
4. **Tool surface check:** every tool in the request to Claude must be one of those prefixed MCP tools. No server tools (web search, web fetch, code execution) and no other client tools are ever added. If the check fails, the run is refused (`tool_surface_violation`).
5. Call Claude through the Tool Runner with the system prompt, the history (as plain text messages) and the user's message. Tool results from the forwarder go back to Claude as tool results; a refused or failed call is an `is_error` result that the agent reports plainly.
6. Stop on the final answer, on the turn cap, on the budget, or on the timer; close the MCP clients; return the result.

### Model settings

- Model: `RUNNER_MODEL`, from `.env`, required (the example value is `claude-opus-5-5`). No default in code; the runner refuses to start without it.
- Thinking: adaptive (always on for this model); depth set with `RUNNER_EFFORT`, from `.env`, required (example `medium`).
- Refusals: always check `stop_reason` before reading the content. Server-side refusal fallbacks (beta `server-side-fallback-2026-07-01`, `fallbacks: "default"`) are requested only for models that offer them (not Claude Haiku 5.5); a refusal that ends the run returns `error: "refusal"`.
- Each model the runner may use needs an entry in `runner/src/pricing.ts` (prices, fallback support); the runner refuses to start with an unknown model.
- `max_tokens` large enough not to cut answers (streaming, `finalMessage()`); answers to WhatsApp are short by instruction in the system prompt, not by truncation.

### Contract

`POST /run` (plain HTTP, returns when the run ends; Spring cancels by closing the connection, and the runner aborts the in-flight API request and closes the MCP clients with an `AbortController`). Every call carries the shared secret header `X-Runner-Secret`.

Request:

```json
{
  "requestId": "uuid",
  "systemPrompt": "...",
  "history": [ { "role": "user", "text": "..." }, { "role": "assistant", "text": "..." } ],
  "message": "...",
  "mcpServers": [ { "name": "kina", "url": "http://app:8080/mcp/kina", "handle": "..." } ],
  "limits": { "maxTurns": 10, "maxBudgetUsd": 0.5, "timeoutMs": 120000 }
}
```

Response:

```json
{
  "requestId": "uuid",
  "text": "...",
  "mcpStatus": { "kina": "connected" },
  "toolsCalled": [ "kina__search_parts" ],
  "numTurns": 3,
  "usage": { "inputTokens": 0, "outputTokens": 0, "cacheReadInputTokens": 0, "cacheCreationInputTokens": 0 },
  "costUsd": 0.012,
  "error": null
}
```

`error` is a short type (`timeout`, `budget`, `max_turns`, `refusal`, `tool_surface_violation`, `internal`), never a stack trace. `usage` is summed over every API response of the run; `costUsd` is computed from it with the model's prices.

### Safety rules in the runner

- The runner has no tools of its own and no filesystem or network access beyond `api.anthropic.com` and the forwarder. It stores nothing: no sessions, no files, no history between calls.
- The **tool surface check** (step 4 above) runs on every run.
- It does not filter MCP tools; the forwarder does.
- Limits as a second line behind Spring: the turn cap, the budget (from `usage` after each API response; an estimate, can be exceeded by one response) and its own wall-clock timer.
- Tool output is untrusted text. It only ever reaches Claude as a tool result, never as instructions in the system prompt.
- Pin the SDK versions; upgrade them deliberately.

### Container

Non-root, read-only filesystem with a tmpfs, capabilities dropped, no published port, outbound traffic only to `api.anthropic.com` and the Spring app.

### Development

`.devcontainer/runner/devcontainer.json` defines the runner's dev container (`typescript-node:24`, opens in `runner/`, loads the repository's `.env` into the container).

---

## Design decisions (and why)

| Decision | Reason |
|---|---|
| No login or linking through WhatsApp; an Authentik admin sets the phone number. | Anyone can message a WhatsApp number. |
| Unknown numbers are dropped silently, in code. | Requirement: no response and no work for unknown numbers. |
| Directory sync instead of per-number lookups. | Authentik's attribute filter is an exact match, so it can't normalize; the sync also detects duplicates and keeps unknown numbers off Authentik. |
| User key = Authentik UUID, also the OIDC `sub`. | One immutable identifier on both sides; usernames can be reused. |
| One Spring app + stateless runner over local HTTP; no broker. | The broker only moved credentials through a queue to reach one run. Simpler, and tokens never leave Spring. |
| Runner built on the official Claude API SDK (`@anthropic-ai/sdk`) with an MCP client and the Tool Runner, not the Claude Agent SDK. | No built-in tools, no subprocess, nothing to lock down: the model sees only the tools the runner sends. The runner owns a little glue (MCP clients, loop, limits) instead. |
| Forwarder with a per-run handle instead of giving the runner tokens. | Spring always uses the current token, can refresh mid-run, and the handle is useless outside the forwarder or after the run. |
| Read-only tool allowlist in the forwarder. | The MCP server decides what the user may do; the forwarder decides what the agent may do. A new tool is unavailable until listed. |
| Narrowest scopes, `resource` parameter, discovery, dynamic registration. | Matches how KINA, InvenTree and the wiki actually behave; a stored token carries no more rights than the agent uses. |
| Refresh under a lock; `invalid_grant` marks instead of deleting. | Rotating refresh tokens and Authentik restarts would otherwise disconnect users. |
| Spring owns history, as text only, for hours. | Keeps the runner stateless and avoids replaying old tool results. |
| Official WhatsApp Cloud API, plain `RestClient` + Jackson, Graph API version as a property (`v26.0`). | Unofficial libraries risk a ban; the API surface is tiny. |
| Flat environment variables; startup refuses unresolved or `change-me` values. | Spring leaves unresolved `${…}` placeholders as literal strings. |

### Accepted risks

- A message in flight is lost on a restart of the app or the runner.
- With read-only tools, no network or file tools, and replies only to the requesting user, the remaining risk of untrusted tool output is a **misleading answer**.
- `maxBudgetUsd` is checked after each API response, so a run can exceed it by one response.

---

## Spring app: target structure and vocabulary

Root package: `ro.alacrity.aah` (renamed from the misspelled `alacirtyagentharness`, see TASK.md). Class names are the shared vocabulary across tasks.

```
…/whatsapp/   WhatsAppWebhookController, SignatureVerifier, WhatsAppClient, InboundMessage, MarkdownToWhatsApp
…/directory/  DirectoryService, DirectorySyncJob, AuthentikUserClient, PhoneNumbers, UserIdentity
…/chat/       MessageHandler, CommandHandler, RunCoordinator (per-user in-flight + global cap), RateLimiter
…/history/    ConversationMessage, ConversationRepository, HistoryService
…/mcp/        McpServerProperties, McpConnection, McpConnectionStatus, McpConnectController,
              McpClientRegistrationService, McpTokenService (refresh under lock), TokenCipher
…/forwarder/  McpForwarderController, ForwarderPolicy, RunHandleRegistry
…/runner/     RunnerClient, RunRequest, RunResult
…/audit/      AuditService
…/config/     *Properties records, SecurityConfig, RequiredSettingsValidator, RedisConfig, AsyncConfig
```

```java
record InboundMessage(String phoneE164, String messageId, Instant timestamp, String type, String text) {}
interface MessageHandler { void handle(UserIdentity user, InboundMessage msg); }
```

---

## Storage

### PostgreSQL (Flyway migrations)

| Table | Content |
|---|---|
| `mcp_oauth_client` | per server: registered client id, encrypted secret (if any), registration time |
| `mcp_connection` | `(user_key, server)`: encrypted access and refresh tokens, expiries, status, last failure, timestamps |
| `conversation_message` | user key, role, text, time |
| `audit_run` / `audit_tool_call` | request id, user key, time, server, tool, duration, outcome, turns, usage, cost. No message text or tool results. |

### Redis

| Key | Type | Content | TTL |
|---|---|---|---|
| `wamid:{message_id}` | string | dedupe marker | 24h |
| `mcpstate:{state}` | string (JSON) | `{userKey, server, codeVerifier}`, read with `GETDEL` | `CONNECT_STATE_TTL` (10m) |

Run handles live in memory in the Spring app (they only exist while a run is in flight).

---

## Configuration reference

All configuration comes from environment variables in the `.env` format shared with the other alacrity services: `#` section headers, a one-line comment above anything not self-explanatory, `change-me` for every value that must be filled in, `Optional:` for variables that can stay empty. The repo ships `.env.example`; the real `.env` is never committed.

```dotenv
# Docker image
IMAGE=ghcr.io/alacrity-education/aah
TAG=latest

# Database
PG_DATABASE=aah
PG_USER=aah
PG_PASS=change-me

# Redis (webhook dedupe and OAuth state)
REDIS_HOST=redis
REDIS_PORT=6379
REDIS_PASSWORD=change-me

# WhatsApp Cloud API
# Graph API version used for all calls to Meta
WA_API_VERSION=v26.0
WA_PHONE_NUMBER_ID=change-me
# Permanent token of a Meta System User (not the temporary "Getting started" token)
WA_ACCESS_TOKEN=change-me
# App Secret, used to verify the X-Hub-Signature-256 header on incoming webhooks
WA_APP_SECRET=change-me
# Token you choose; must match the one configured on the Meta webhook
WA_VERIFY_TOKEN=change-me
# Messages older than this are dropped (Meta redelivers old messages after downtime)
INBOUND_MAX_AGE=5m

# OIDC login for the connect page (Authentik; provider subject mode must be "Based on the User's UUID")
OIDC_ISSUER_URI=change-me
OIDC_CLIENT_ID=change-me
OIDC_CLIENT_SECRET=change-me

# Authentik directory sync
# Base URL of Authentik, e.g. https://auth.example.com
AUTHENTIK_API_URL=change-me
# Token of a service account that can only read users
AUTHENTIK_API_TOKEN=change-me
# User attribute holding the WhatsApp phone number (E.164)
PHONE_ATTRIBUTE=phone_number
# How often users and phone numbers are re-read from Authentik
DIRECTORY_SYNC_INTERVAL=5m

# Public URL of this app, used for the connect page link and OAuth redirect URIs
PUBLIC_BASE_URL=change-me
# How long an MCP connect attempt stays valid
CONNECT_STATE_TTL=10m
# How long a connection may keep failing to refresh before it is deleted
CONNECTION_FAILURE_GRACE=24h
# Key and hex salt used to encrypt stored MCP tokens and client secrets
TOKEN_ENCRYPTION_KEY=change-me
TOKEN_ENCRYPTION_SALT=change-me

# MCP server: KINA
MCP_KINA_URL=https://kina.alacrity.ro/mcp
# Client authentication: client_secret_basic or none (public client)
MCP_KINA_CLIENT_AUTH=client_secret_basic
MCP_KINA_SCOPES=kina
# Comma-separated tools the agent may call; everything else is blocked
MCP_KINA_ALLOWED_TOOLS=search_parts,search_parts_batch,get_part,list_distributors

# MCP server: InvenTree (beta instance; production has no MCP plugin yet)
MCP_INVENTREE_URL=change-me
# Client authentication: client_secret_basic or none (public client)
MCP_INVENTREE_CLIENT_AUTH=client_secret_basic
MCP_INVENTREE_SCOPES=g:read r:view:part r:view:part_category r:view:stock r:view:stock_location
# Comma-separated tools the agent may call; everything else is blocked
MCP_INVENTREE_ALLOWED_TOOLS=search_parts,get_part,list_parts,search_part_categories,list_part_categories,get_stock,get_stock_item,search_stock_locations,get_stock_location,list_stock_locations

# Runner (official Claude API SDK service)
RUNNER_URL=http://runner:8787
# Shared secret sent on every call to the runner
RUNNER_SHARED_SECRET=change-me
# Base URL the runner uses to reach the forwarder
FORWARDER_BASE_URL=http://app:8080
# Anthropic API key (read by the runner only)
ANTHROPIC_API_KEY=change-me
# Claude model the runner uses
RUNNER_MODEL=claude-opus-5-5
# Thinking depth: low, medium, high, xhigh or max
RUNNER_EFFORT=medium

# Agent limits
# Set to false to stop all agent runs
AGENT_ENABLED=true
RUN_TIMEOUT=2m
RUN_MAX_TURNS=10
RUN_MAX_BUDGET_USD=0.50
MAX_CONCURRENT_RUNS=2
# How long a message waits for a free run slot before the user gets "busy"
RUN_QUEUE_WAIT=20s
USER_MESSAGES_PER_MINUTE=5
USER_MESSAGES_PER_DAY=100
DAILY_BUDGET_USD=20

# Conversation history
HISTORY_TTL=6h
HISTORY_MAX_EXCHANGES=10

# Set to true when running behind a reverse proxy (caddy, nginx, etc.) to trust X-Forwarded-* headers
TRUST_PROXY_HEADERS=true
```

### Rules

- **One variable per setting, flat names, uppercase.** Every variable the app reads appears in `.env.example`.
- **Startup check:** `RequiredSettingsValidator` refuses to start if any bound setting still contains `${` or equals `change-me` (Spring leaves unresolved placeholders as literal strings). It has a test.
- **Adding an MCP server:** add its `MCP_<SERVER>_*` block (URL, client auth, scopes, allowed tools) and its mapping. Nothing changes in the runner.
- **Durations** use Spring's format: `10m`, `1h`, `30d`.
- `TRUST_PROXY_HEADERS=true` registers `ForwardedHeaderFilter` through a `@ConditionalOnProperty` bean (already in `SecurityConfig`).

### Mapping into Spring

`application.yaml` only references the variables; groups bind to validated `@ConfigurationProperties` records under the existing `app` prefix. The Authentik login uses `spring.security.oauth2.client.provider.oidc.issuer-uri`, so the ID token's `iss` is checked.

---

## External setup (for README / manual configuration)

**Meta / WhatsApp**

1. Business app with the WhatsApp product; note the `phone_number_id`.
2. Permanent token from a **System User**.
3. Note the App Secret.
4. Webhook `https://<host>/webhook` with the verify token, subscribed to `messages`.
5. Public HTTPS required; use a tunnel (ngrok, cloudflared) for local development.

**Authentik**

1. OAuth2/OpenID provider + application for the connect page: confidential client, **exact** redirect URI `https://<host>/login/oauth2/code/oidc` (no patterns), scopes `openid profile email`, RS256 signing key, **subject mode "Based on the User's UUID"**.
2. A service account that can only **view users**, with an API token (`AUTHENTIK_API_TOKEN`).
3. On each person who may use the bot, set the `phone_number` attribute in E.164 (`+40712345678`).
4. MCP access groups are managed with each MCP server, not in AAH.

**MCP servers**

- Nothing to configure by hand: AAH discovers the endpoints from `MCP_<SERVER>_URL` and registers itself as a client. Its redirect URI is `https://<host>/connect/{server}/callback`.
- InvenTree: only the beta instance has the MCP plugin. Build against KINA first.

**Deployment**

- Docker Compose: app, runner, PostgreSQL, Redis. Nothing published for PostgreSQL, Redis or the runner; the app bound to `127.0.0.1` behind Caddy.
- Caddy routes `/webhook`, `/connect/**`, `/login/**`, `/oauth2/**` and the health endpoint. **Never `/mcp/**`.**

---

## Security invariants (must always hold)

- Webhook signature verified on raw bytes with a constant-time comparison; invalid → `401`.
- An unknown sender causes **no** Graph API call, no runner call and no Redis key (tested).
- WhatsApp is never an authentication channel.
- A phone number maps to a user only through the synced Authentik attribute of an **active** user, valid E.164, held by exactly one account.
- Everything per user is keyed by the Authentik UUID, never username or display name.
- MCP connections are made only on the connect page, behind Authentik login: PKCE S256, random single-use `state` bound to the session user, `resource` parameter, narrowest scopes.
- The runner never holds a user token; it only gets per-run handles that work at the forwarder during that run.
- The forwarder allows only the listed JSON-RPC methods and allowlisted tools, by name; batches are rejected; the upstream URL comes from configuration.
- The runner sends Claude only the MCP tools it got through the forwarder (prefixed `<server>__<tool>`), checks that on every run, and stores nothing.
- No WhatsApp, Authentik, MCP or Anthropic secrets in logs or chat. MCP tokens encrypted at rest. No message text or tool results in logs.
- Public endpoints: `/webhook` (excluded from CSRF), the OIDC login endpoints, `/connect/**` callbacks, and the actuator health endpoint. `/mcp/**` is internal only.
- The app refuses to start with unresolved or `change-me` settings.

---

## Working conventions for agents

- Before changing anything, inspect the repo: Maven, Java 27, Spring Boot 4.2.0, package layout, Security config, PostgreSQL/Redis setup, and the `runner/` module.
- Follow existing conventions. Don't add dependencies that already exist. Don't upgrade Spring Boot. Undertow is not an option (unsupported in Spring Boot 4).
- If the existing code conflicts with this design, **stop and report**.
- The owner is fairly new to Spring Boot: clear, idiomatic code, short comments explaining *why* in security-sensitive parts.
- Every change comes with tests: unit tests for logic; WireMock for the Graph API, Authentik and the MCP servers; Testcontainers for PostgreSQL and Redis.
- Any new variable goes into `.env.example` in the same change.
- User-facing texts live in a properties file (`BotMessages`), with Romanian defaults.
- End each task with a short summary: what was done, deviations from this document, open issues.

---

## Out of scope for the MVP

- The wiki MCP server (after the MVP). The config model already allows it: client auth `none` and no revocation endpoint.
- Media messages, message templates, messages outside WhatsApp's 24h window.
- Any login, linking or self-registration through WhatsApp. A future self-service flow for phone numbers must verify the number or be reviewed by an admin (Authentik doesn't enforce unique attributes, so a duplicate would lock out a colleague).
- Write tools of any MCP server.

## Owner decisions

1. No login through WhatsApp; an Authentik admin sets the phone number.
2. Each MCP server decides what the user may do; AAH knows nothing about the user's groups or rights.
3. The architecture review in issue #1 is accepted in full: one Spring app plus a stateless runner, the forwarder with a read-only tool allowlist, silent drop of unknown numbers, directory sync, and the rest.
4. `claude_account` is dropped (nothing consumed it).
5. Usernames cannot be renamed in Authentik (still, nothing is keyed by username).
6. The runner uses the **official Claude API SDK** (`@anthropic-ai/sdk`), not the Claude Agent SDK. The pull request that introduces the runner must say so.

## Open points

- The spike (TASK.md, task 2) must confirm that `@modelcontextprotocol/sdk`'s Streamable HTTP client works through the forwarder (streamed responses, `Mcp-Session-Id`), that `mcpTools()` + the Tool Runner work with prefixed tool names, and that the turn cap, budget and abort can be enforced with the Tool Runner (otherwise use a manual loop).
- WhatsApp business-scoped user ids: whether to remember a user's BSUID the first time it arrives together with a known number. Until decided, a message without a phone number is unknown.
