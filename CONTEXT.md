# AAH – WhatsApp channel: architecture context

## About this document

This is **background context**, not a task list. It describes the target design of the WhatsApp channel for the AAH (alacrity agent harness) middleware, so that every task you get shares the same vocabulary, contracts and rules.

- Tasks are given **separately, one at a time**. Implement only what the current task asks. Use this document to understand where that piece fits and which interfaces it must respect.
- Some components described here may not exist yet. Don't build them unless the current task asks for it.
- If the current task contradicts this document, follow the task, but **point out the contradiction** in your summary.
- Reference diagram: `AAH_architecture.drawio` / `AAH_architecture.png`. **The diagram predates the current design** (it still shows a login from WhatsApp); this document wins where they differ.


![](./AAH_architecture.png)

---

## Core principles

1. **Nobody logs in through WhatsApp.** A WhatsApp number can be spammed by anyone, so the chat is never used to authenticate. An **Authentik administrator** links a phone number to an Authentik account. The middleware only *looks up* who a phone number belongs to.
2. **Only the MCP servers decide access.** The middleware and the Claude SDK service know nothing about groups or access levels and never decide whether a user may use a tool. Each MCP server (KINA, Inventree, …) checks the user itself, exactly as when the user connects to it from claude.ai.
3. **MCP servers issue their own tokens.** KINA is its own OAuth 2.1 authorization server: it delegates the login to Authentik, checks the user's groups, and issues its own tokens (`kina_…`). It does **not** accept Authentik tokens. AAH therefore connects to each MCP server as an OAuth client, once per user, in a browser, the same way claude.ai does. Inventree follows the same mechanism (still in beta; details to confirm).

---

## System overview

| Component | Responsibility |
|---|---|
| **WhatsApp Cloud API** (Meta) | Delivers user messages to the middleware webhook and sends the middleware's messages to users. |
| **AAH middleware** (Spring Boot) | The only component that talks to WhatsApp. Verifies webhooks, looks up the Authentik user for a phone number, hosts the web **connect page** where users connect their MCP accounts, holds and refreshes the per-user MCP tokens, publishes requests, delivers replies. |
| **Authentik** | Identity provider (OIDC). Source of truth for who a user is, which phone number and which Claude account belong to them (user attributes set by an admin), and group membership (read only by the MCP servers). |
| **PostgreSQL** | Durable middleware data: the per-user MCP connections (encrypted tokens). Already part of the project (JPA). |
| **Redis** | Short-lived middleware state (dedupe, phone lookup cache, OAuth `state`) and the broker (Redis Streams). |
| **Claude SDK microservice** | Runs the agent for each request and calls the MCP servers **with the user's own MCP tokens** it receives in the request. Makes no access decisions. Knows nothing about WhatsApp. |
| **MCP servers** | Internal tools (KINA, Inventree, …). Accessed only through the Claude SDK service. Each one alone decides whether the user may use it and with which rights. |

---

## Identity: phone number and Claude account

An Authentik administrator sets two **user attributes** on each account that may use the bot:

| Attribute (name configurable) | Example | Purpose |
|---|---|---|
| `phone_number` | `+40712345678` | The WhatsApp number allowed to talk to the bot as this user. E.164 format. |
| `claude_account` | `ana@example.com` | The person's Claude account, for **attribution only** (passed to the Claude SDK service and used in logs/metrics). It is not used to authenticate anywhere, and the agent always runs on the organisation's API key. |

Rules:

- The middleware normalizes both sides to E.164 (`+` and digits) before comparing. WhatsApp's `from` / `wa_id` is usually the phone number without `+`, but not always (known exceptions for some Brazilian and Mexican numbers). Romanian numbers are not affected.
- The lookup uses the Authentik admin API with a **read-only service token**: `GET /api/v3/core/users/?attributes={"phone_number":"+40…"}` (exact filter syntax to be checked against the deployed Authentik version). Only **active** users count.
- No match, more than one match, or an inactive user → the number is unknown.
- The result (positive and negative) is cached in Redis for `PHONE_CACHE_TTL` (default `5m`), so Authentik isn't called on every message, and an admin change takes effect within that time.
- Usernames cannot be renamed in Authentik; `sub` and `username` are stable identity keys.

---

## Flows

### 1. Inbound message

1. User → WhatsApp → `POST /webhook` on the middleware.
2. The middleware:
   1. verifies `X-Hub-Signature-256` over the **raw body**;
   2. dedupes by WhatsApp message id;
   3. returns `200` immediately and processes the message asynchronously.
3. It looks up the Authentik user for the sender's phone number (cache first) and dispatches. See the dispatcher table below.

### 2. Connecting MCP servers (once per user and server, in a browser)

1. The user opens the **connect page** `https://<middleware>/connect` in a browser. The bot sends this plain URL on `/conectare`; it contains no token or state, so forwarding it is harmless.
2. The page is protected by a normal **Authentik OIDC login** (Spring `oauth2Login`, already configured in the project). This is a regular browser flow, unrelated to WhatsApp.
3. The page lists the configured MCP servers with **Connected / Not connected** and a Connect / Disconnect button for each. It shows connection state only, never access levels.
4. **Connect** → `GET /connect/{server}/start`: the middleware starts an OAuth 2.1 authorization code flow with PKCE (S256) **against that MCP server's own authorization endpoint**, as a registered OAuth client of that server. `state` → `{sub, server, codeVerifier}` is stored in Redis (single-use, short TTL).
5. The MCP server sends the user to Authentik (usually already signed in), checks their groups, and redirects to `GET /connect/{server}/callback`.
6. The callback consumes the `state`, checks that it belongs to the **same Authentik user** as the current browser session, exchanges the code at the MCP server's token endpoint, and stores the access + refresh tokens **encrypted** in PostgreSQL, keyed by `(sub, server)`.
7. If the MCP server refuses the user (e.g. not in its group), the callback receives an OAuth error. The page shows that the server refused access and nothing is stored. The middleware doesn't know or care why.
8. **Disconnect** revokes the tokens at the MCP server (best effort) and deletes them.

### 3. Request to the agent

A known user's text message becomes an `AgentRequest`. For each MCP server the user has connected, the middleware attaches a currently valid access token (`McpTokenProvider` refreshes it with the stored refresh token if it expires soon). The request is published to a sharded Redis stream; the shard is chosen by the phone number, so each user's messages stay in order.

The Claude SDK service builds an agent session **per request**, registers only the MCP servers present in `mcpTokens`, and sends each server its token as `Authorization: Bearer`. It does not filter tools. A refused tool call comes back as a tool error and the agent tells the user plainly.

If a refresh fails with `invalid_grant` (the MCP server revoked the user, e.g. removed from its group), the middleware deletes that connection. The server is simply not available to the agent until the user connects it again.

### 4. Reply

The Claude SDK service publishes an `AgentReply` to the reply stream. The middleware consumes it, checks that the phone number still belongs to a known user, and sends the text to WhatsApp, split if it is longer than 4096 characters. Errors become a generic message. Internal details never reach the user.

### Dispatcher behaviour (middleware)

| Sender | Incoming | Action |
|---|---|---|
| unknown number | anything | reply "Acest număr nu este înregistrat." at most once per `UNKNOWN_REPLY_COOLDOWN` per number; otherwise ignore. Never explain how to register. |
| known user | `/conectare` | reply with the connect page URL and which MCP servers are connected |
| known user | text | publish an `AgentRequest` (if no MCP server is connected, the agent still answers and the reply mentions `/conectare`) |
| known user | unsupported type | reply "doar mesaje text deocamdată" |

---

## Design decisions (and why)

| Decision | Reason |
|---|---|
| No login or linking through WhatsApp; an Authentik admin links the phone number to the account. | Anyone can message a WhatsApp number; the chat must not be an authentication channel. |
| Official WhatsApp Cloud API only; no WhatsApp SDK, plain Spring `RestClient` + Jackson. | Unofficial WhatsApp Web libraries risk the number being banned. The API surface we need is tiny. |
| Graph API version is a property (default `v26.0`). | Meta releases new versions regularly. |
| Access is decided only by the MCP servers. | One place decides access (the tool itself), the same as from claude.ai. |
| AAH is an OAuth client of each MCP server and holds per-user MCP tokens. | KINA only accepts its own tokens, and this works with KINA unchanged. |
| MCP connections happen on a web page behind Authentik login, and the callback checks that the session user matches the `state` user. | A connection can only be made by the account owner, and never ends up under someone else's account. |
| MCP tokens in PostgreSQL (encrypted); ephemeral state and broker in Redis. | Tokens must survive restarts (losing them forces every user to reconnect); PostgreSQL is already in the project. |
| The phone lookup is cached briefly in Redis. | Authentik availability and latency don't affect every message; admin changes still apply within minutes. |
| The Claude account is an Authentik attribute used only for attribution. | Some people's Claude account differs from their Authentik account. The agent runs on the organisation's API key and cannot act as a person's claude.ai account. |
| Redis Streams, sharded by phone number. | Redis is needed anyway. Sharding keeps each user's messages in order. |
| Only the middleware has WhatsApp credentials and stores MCP tokens. The Claude SDK service gets short-lived MCP access tokens per request, never refresh tokens. | Separation of concerns and a smaller blast radius. |
| Configuration through flat environment variables (`.env` format shared with the other alacrity services). | One deployment style across services. |

---

## Middleware: target structure and vocabulary

Root package: `ro.alacrity.alacirtyagentharness`. Class and interface names are the shared vocabulary across tasks. Use them unless the task says otherwise.

```
…/whatsapp/   WhatsAppWebhookController, SignatureVerifier, WhatsAppClient, InboundMessage, MessageHandler
…/identity/   UserIdentity, PhoneNumbers (E.164 normalization), AuthentikUserDirectory, UserLookupService
…/mcp/        McpConnection, McpConnectionRepository, McpConnectController,
              McpOAuthClient, McpTokenProvider, TokenCipher
…/routing/    MessageDispatcher, BotMessages
…/broker/     RequestPublisher, ReplyListener, AgentRequest, AgentReply
…/config/     *Properties records, SecurityConfig, RedisConfig, AsyncConfig
```

Key types:

```java
record InboundMessage(String waId, String messageId, Instant timestamp, String type,
                      String text, String buttonReplyId) {}

interface MessageHandler { void handle(InboundMessage msg); }

record UserIdentity(String sub, String username, String email, String claudeAccount) {}

// UserLookupService: Optional<UserIdentity> findByPhone(String e164)  — cache first, then Authentik.

// JPA entity, one row per (sub, server)
McpConnection { sub, server, encryptedAccessToken, accessTokenExpiresAt,
                encryptedRefreshToken, connectedAt, updatedAt }

// McpTokenProvider: Map<String, String> currentTokens(String sub)
//   server -> valid access token; refreshes as needed; drops connections on invalid_grant.
```

---

## Storage

### PostgreSQL

| Table | Content |
|---|---|
| `mcp_connection` | `(sub, server)` primary key, encrypted access and refresh tokens, expiries, timestamps. |

Schema changes go through migrations (Flyway if added; follow whatever the project adopts).

### Redis

| Key | Type | Content | TTL |
|---|---|---|---|
| `wamid:{message_id}` | string | dedupe marker | 24h |
| `phone:{e164}` | string (JSON) | cached `UserIdentity`, or a "not found" marker | `PHONE_CACHE_TTL` |
| `unknownreply:{e164}` | string | cooldown marker for the "not registered" reply | `UNKNOWN_REPLY_COOLDOWN` |
| `mcpstate:{state}` | string (JSON) | `{sub, server, codeVerifier}`, read with `GETDEL` | `CONNECT_STATE_TTL` (10m) |
| `aah.requests.{shard}` | stream | `AgentRequest` | trimmed (`MAXLEN ~`) |
| `aah.replies` | stream | `AgentReply` | trimmed (`MAXLEN ~`) |

---

## Contracts between the middleware and the Claude SDK service

### `AgentRequest`

Published to `aah.requests.{shard}`, with `shard = Math.floorMod(e164.hashCode(), shards)`.

```json
{
  "schemaVersion": 1,
  "requestId": "uuid",
  "conversationId": "wa:<e164>",
  "messageId": "<whatsapp message id>",
  "user": { "sub": "...", "username": "...", "claudeAccount": "..." },
  "mcpTokens": { "kina": "kina_..." },
  "text": "...",
  "receivedAt": "ISO-8601"
}
```

### `AgentReply`

Published to `aah.replies`.

```json
{
  "schemaVersion": 1,
  "requestId": "uuid",
  "conversationId": "wa:<e164>",
  "text": "...",
  "error": null
}
```

### Rules

- `conversationId` is an opaque key for conversation history. It is never an identity.
- `mcpTokens` holds short-lived **access** tokens only. They are used for that one request and never stored or logged by the Claude SDK service.
- The Claude SDK service consumes each request shard with its own consumer group and **one active consumer per shard**, processing sequentially. It `XACK`s a request only **after** publishing the reply.
- The middleware consumes replies with the consumer group `aah-middleware`. It `XACK`s after successful delivery and leaves failed deliveries un-acked for reclaim.
- `error` holds a short internal code. No stack traces. The middleware maps any error to a generic user message.
- Breaking changes require a new `schemaVersion`.

### Claude SDK service: calling the MCP servers

- Register exactly the MCP servers present in `mcpTokens`, each with `Authorization: Bearer <token>`. Server URLs come from the service's own config.
- Do not filter tools; access is the MCP server's decision.
- Never reuse an agent session (or its MCP connections) built for a different user.
- A refused call (401/403 or a tool error) is reported to the user in plain words, without internal details.

---

## Configuration reference

All configuration comes from **environment variables**, in the same `.env` format used by the other alacrity services:

- sections with a `#` comment header;
- a one-line comment above any variable that isn't self-explanatory;
- `change-me` for every value that must be filled in;
- `Optional:` in the comment of variables that can stay empty.

The repo ships a committed **`.env.example`**. The real `.env` is never committed.

```dotenv
# Docker image
IMAGE=ghcr.io/alacrity-education/aah
TAG=latest

# Database
PG_DATABASE=aah
PG_USER=aah
PG_PASS=change-me

# Redis (short-lived state + message broker)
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

# OIDC login for the connect page (Authentik)
OIDC_CLIENT_ID=change-me
OIDC_CLIENT_SECRET=change-me
OIDC_AUTH_URL=change-me
OIDC_TOKEN_URL=change-me
OIDC_USER_INFO_URL=change-me
OIDC_JWKS_URL=change-me
# JWT claim used as the user's display name
NAME_CLAIM=name

# Authentik API (phone number lookup)
# Base URL of Authentik, e.g. https://auth.example.com
AUTHENTIK_API_URL=change-me
# Token of a service account that can only read users
AUTHENTIK_API_TOKEN=change-me
# User attribute holding the WhatsApp phone number (E.164)
PHONE_ATTRIBUTE=phone_number
# User attribute holding the person's Claude account (attribution only)
CLAUDE_ACCOUNT_ATTRIBUTE=claude_account
# How long a phone number lookup is cached (max delay for an admin change to apply)
PHONE_CACHE_TTL=5m
# Minimum time between two "not registered" replies to the same unknown number
UNKNOWN_REPLY_COOLDOWN=24h

# Public URL of this middleware, used for the connect page link and OAuth redirect URIs
PUBLIC_BASE_URL=change-me
# How long an MCP connect attempt stays valid
CONNECT_STATE_TTL=10m
# Key and hex salt used to encrypt stored MCP tokens
TOKEN_ENCRYPTION_KEY=change-me
TOKEN_ENCRYPTION_SALT=change-me

# MCP server: KINA (AAH is registered as an OAuth client of KINA)
MCP_KINA_AUTH_URL=change-me
MCP_KINA_TOKEN_URL=change-me
MCP_KINA_REVOKE_URL=change-me
MCP_KINA_CLIENT_ID=change-me
MCP_KINA_CLIENT_SECRET=change-me
# Optional: scopes to request (empty = server default)
MCP_KINA_SCOPES=

# MCP server: Inventree
MCP_INVENTREE_AUTH_URL=change-me
MCP_INVENTREE_TOKEN_URL=change-me
MCP_INVENTREE_REVOKE_URL=change-me
MCP_INVENTREE_CLIENT_ID=change-me
MCP_INVENTREE_CLIENT_SECRET=change-me
# Optional: scopes to request (empty = server default)
MCP_INVENTREE_SCOPES=

# Message broker (Redis Streams)
BROKER_REQUEST_STREAM_PREFIX=aah.requests
BROKER_REPLY_STREAM=aah.replies
# Number of request streams; messages from one user always go to the same one
BROKER_SHARDS=4

# Set to true when running behind a reverse proxy (caddy, nginx, etc.) to trust X-Forwarded-* headers
TRUST_PROXY_HEADERS=true
```

### Rules

- **One variable per setting, flat names, uppercase.** Don't rely on Spring's relaxed binding of nested names. Every variable the app reads must appear in `.env.example`.
- **Adding an MCP server** means adding its `MCP_<SERVER>_*` block to `.env.example` and to the mapping below, registering AAH as an OAuth client on that server, and adding its URL to the Claude SDK service config.
- **Durations** use Spring's format: `10m`, `1h`, `30d`.
- **`TRUST_PROXY_HEADERS=true`** registers Spring's `ForwardedHeaderFilter` through a `@ConditionalOnProperty` bean (already in `SecurityConfig`). When it is false, `X-Forwarded-*` headers are ignored.

### Mapping into Spring

`application.yaml` only references the variables. The project's existing prefix is `app`. Each group binds to a validated `@ConfigurationProperties` record. Required values have no default, so the app fails at startup if they're missing. The existing `spring.security.oauth2.client` block (Authentik login) stays as it is.

```yaml
spring:
  data:
    redis:
      host: ${REDIS_HOST}
      port: ${REDIS_PORT:6379}
      password: ${REDIS_PASSWORD}

app:
  trust-proxy-headers: ${TRUST_PROXY_HEADERS:false}
  public-base-url: ${PUBLIC_BASE_URL}
  whatsapp:
    api-version: ${WA_API_VERSION:v26.0}
    phone-number-id: ${WA_PHONE_NUMBER_ID}
    access-token: ${WA_ACCESS_TOKEN}
    app-secret: ${WA_APP_SECRET}
    verify-token: ${WA_VERIFY_TOKEN}
  identity:
    authentik-api-url: ${AUTHENTIK_API_URL}
    authentik-api-token: ${AUTHENTIK_API_TOKEN}
    phone-attribute: ${PHONE_ATTRIBUTE:phone_number}
    claude-account-attribute: ${CLAUDE_ACCOUNT_ATTRIBUTE:claude_account}
    phone-cache-ttl: ${PHONE_CACHE_TTL:5m}
    unknown-reply-cooldown: ${UNKNOWN_REPLY_COOLDOWN:24h}
  mcp:
    connect-state-ttl: ${CONNECT_STATE_TTL:10m}
    token-encryption-key: ${TOKEN_ENCRYPTION_KEY}
    token-encryption-salt: ${TOKEN_ENCRYPTION_SALT}
    servers:
      kina:
        auth-url: ${MCP_KINA_AUTH_URL}
        token-url: ${MCP_KINA_TOKEN_URL}
        revoke-url: ${MCP_KINA_REVOKE_URL}
        client-id: ${MCP_KINA_CLIENT_ID}
        client-secret: ${MCP_KINA_CLIENT_SECRET}
        scopes: ${MCP_KINA_SCOPES:}
      inventree:
        auth-url: ${MCP_INVENTREE_AUTH_URL}
        token-url: ${MCP_INVENTREE_TOKEN_URL}
        revoke-url: ${MCP_INVENTREE_REVOKE_URL}
        client-id: ${MCP_INVENTREE_CLIENT_ID}
        client-secret: ${MCP_INVENTREE_CLIENT_SECRET}
        scopes: ${MCP_INVENTREE_SCOPES:}
  broker:
    request-stream-prefix: ${BROKER_REQUEST_STREAM_PREFIX:aah.requests}
    reply-stream: ${BROKER_REPLY_STREAM:aah.replies}
    shards: ${BROKER_SHARDS:4}
```

---

## External setup (for README / manual configuration)

**Meta / WhatsApp**

1. Create a Business app with the WhatsApp product. Note the `phone_number_id`.
2. Generate a permanent token from a **System User**. The "Getting started" token is temporary.
3. Note the App Secret.
4. Set the webhook to `https://<middleware>/webhook`, with the verify token, subscribed to `messages`.
5. Meta requires public HTTPS. For local development, use ngrok or cloudflared.

**Authentik**

1. OAuth2/OpenID provider + application for the AAH connect page: confidential client, redirect URI `https://<middleware>/login/oauth2/code/oidc`, scopes `openid profile email`. Select an RS256 signing key.
2. A service account with permission to **view users only**; create an API token for it (`AUTHENTIK_API_TOKEN`).
3. For each person who may use the bot, set the user attributes `phone_number` (E.164) and `claude_account`.
4. MCP access groups are managed with each MCP server (e.g. KINA's `OIDC_REQUIRED_GROUPS`), not in AAH.

**Each MCP server (KINA, Inventree)**

1. Register AAH as an OAuth client of the server, with redirect URI `https://<middleware>/connect/{server}/callback`. KINA supports dynamic client registration (`POST /oauth/register`) and Client ID Metadata Documents; pick one and note the client id/secret.
2. Copy the server's authorize, token and revoke URLs into the `MCP_<SERVER>_*` variables.

---

## Security invariants (must always hold)

- The webhook signature is verified on raw bytes, with a constant-time comparison. Invalid → 401.
- WhatsApp is never an authentication channel: no login links, codes or tokens are sent or accepted in chat.
- A phone number maps to a user only through the admin-set Authentik attribute of an **active** user; ambiguous matches are refused.
- MCP connections are made only on the connect page, behind Authentik login. The OAuth `state` is random (32 bytes, `SecureRandom`), single-use and short-lived, uses PKCE S256, and is bound to the session's Authentik user.
- Access decisions are made only by the MCP servers. No component uses a shared token to call an MCP on a user's behalf.
- No WhatsApp, Authentik API or MCP tokens in logs or chat. MCP tokens are encrypted at rest (Spring Security Crypto). Only short-lived MCP access tokens leave the middleware, in `AgentRequest`.
- Public endpoints: `/webhook` (excluded from CSRF), the OAuth login endpoints and existing health endpoints. `/connect/**` requires an authenticated Authentik session.
- The Claude SDK service has no WhatsApp credentials and stores no MCP tokens. Internal errors are never shown to users.

---

## Working conventions for agents

- Before changing anything, inspect the repo: build tool (Maven), Java (27) and Spring Boot (4.2.0) versions, package layout, existing Spring Security config, Redis/PostgreSQL setup, and where the Claude SDK service lives.
- Follow the existing conventions. Don't add dependencies that already exist. Don't upgrade Spring Boot.
- If the existing code conflicts with this design, **stop and report**. Don't silently work around it.
- The owner is fairly new to Spring Boot. Write clear, idiomatic code with short comments explaining *why* in the security-sensitive parts.
- Every change comes with tests: unit tests for logic; WireMock for the Meta Graph API, the Authentik API and the MCP OAuth endpoints; Testcontainers for Redis and PostgreSQL.
- Configuration only through environment variables. Any new variable is added to `.env.example` in the same change.
- User-facing bot texts live in a properties file (`BotMessages`), with Romanian defaults.
- End each task with a short summary covering what was done, any deviations from this document and any open issues.

---

## Out of scope (unless a task says otherwise)

- Media messages (images, audio, documents).
- Message templates and outbound messages outside WhatsApp's 24h window.
- Any login, linking or self-registration through WhatsApp.
- Access control inside the middleware or the Claude SDK service.

## Owner decisions

1. Access to each MCP is decided only by the MCP itself, through the user's Authentik login and groups (read-only vs read-write, highest group wins). The middleware and the Claude SDK service know nothing about groups.
2. No login through WhatsApp; an Authentik admin links the phone number to the account.
3. AAH connects to each MCP as an OAuth client, once per user, in a browser.
4. The Claude account is linked as an Authentik attribute, for attribution only.
5. Usernames cannot be renamed in Authentik.

## Open points (to verify, not design decisions)

- The exact Authentik API filter for user attributes on the deployed version.
- Inventree's OAuth endpoints and client registration (beta).
- Whether WhatsApp's username / business-scoped user id rollout can hide the sender's phone number from the webhook; if so, the phone lookup needs a fallback.
- KINA's token response doesn't say which Authentik user signed in at the MCP step. The callback can only check the AAH session user; if someone signs into a *different* Authentik account at the MCP step, AAH can't detect it. Acceptable for now, since both logins normally share the same Authentik SSO session.
