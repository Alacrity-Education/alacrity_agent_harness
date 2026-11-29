# AAH – WhatsApp channel, from the user to the Claude SDK microservice

## How to read this document

The tasks follow the path of a message: **User → WhatsApp → middleware → Authentik → MCP access → broker → Claude SDK microservice → back to the user.**

Implement them **in order**. Each task:

- builds on the interfaces exposed by the previous one;
- ends with a working, testable system;
- states what it **exposes** to the next task.

Don't start a task before the previous one meets its acceptance criteria.

![AAH architecture](./AAH_architecture.png)

## Before you start (applies to all tasks)

1. Inspect the repository:
   - build tool, Java version and Spring Boot version;
   - package layout;
   - existing Spring Security config;
   - whether Redis is already configured;
   - where the Claude SDK microservice lives and in which language.
2. Follow the existing conventions. Don't add dependencies that already exist. Don't upgrade Spring Boot.
3. If something here conflicts with existing code, **stop and report it**. Don't silently work around it.
4. The owner is fairly new to Spring Boot. Write clear, idiomatic code with short comments explaining *why* in the security-sensitive parts.
5. All secrets come from environment variables. Nothing secret goes into committed config.

## Global decisions (do not change without asking)

- WhatsApp: **official Cloud API only**. No unofficial WhatsApp Web libraries. No WhatsApp SDK dependency: use Spring `RestClient` + Jackson. The Graph API version is a property (default `v26.0`).
- No token, password or secret is ever sent through the WhatsApp chat.
- Only the middleware talks to WhatsApp. The Claude SDK service never gets WhatsApp credentials.
- Authentik is **not** called on every message. Identity and access are resolved at login and refreshed periodically.
- Redis holds the middleware state and acts as the broker (Redis Streams).

---

## Task 1: Connect the middleware to WhatsApp

**Goal:** the middleware receives WhatsApp messages and can reply. There is no authentication yet, so only test numbers can use it.

### Configuration

```yaml
alacrity_agent_harness:
  whatsapp:
    api-version: ${WA_API_VERSION:v26.0}
    phone-number-id: ${WA_PHONE_NUMBER_ID}
    access-token: ${WA_ACCESS_TOKEN}     # System User permanent token
    app-secret: ${WA_APP_SECRET}         # X-Hub-Signature-256
    verify-token: ${WA_VERIFY_TOKEN}     # webhook handshake
    bot-number: ${WA_BOT_NUMBER}         # used later for the wa.me redirect
    dev-allowlist: ${WA_DEV_ALLOWLIST:}  # comma-separated wa_ids, used only until Task 2
```

Bind it to a validated `@ConfigurationProperties` record, `WhatsAppProperties`.

### Implement

1. **`GET /webhook`**: Meta handshake. If `hub.mode == "subscribe"` and `hub.verify_token` matches, return `hub.challenge` as plain text. Otherwise return 403.
2. **`POST /webhook`**:
   - Read the body as **raw bytes**.
   - Verify `X-Hub-Signature-256` = `"sha256=" + hex(HMAC-SHA256(appSecret, body))` with `MessageDigest.isEqual`. If the header is missing or invalid, return 401 and log at WARN without the body.
   - Parse `entry[].changes[].value.messages[]`. Ignore `statuses[]`.
   - Dedupe by message `id`: `SET wamid:{id} 1 NX EX 86400`.
   - Hand each message to a `MessageHandler` **asynchronously**, through a bounded executor. Return 200 immediately.
3. **`InboundMessage`** record:
   - `waId` (from `from`), `messageId`, `timestamp`, `type`;
   - `text` for type `text`;
   - `buttonReplyId` for type `interactive` / `button_reply`.
4. **`WhatsAppClient`**: a `RestClient` with base URL `https://graph.facebook.com/{version}/{phoneNumberId}` and a Bearer token. It exposes:
   - `sendText(waId, text)`: splits text longer than 4096 characters, preferring paragraph or sentence boundaries;
   - `sendButtons(waId, bodyText, List<Button>)`: an interactive message with reply buttons.

   Retry 5xx/429 with backoff. Don't retry 4xx. Never log the access token.
5. **`MessageHandler` interface**: `void handle(InboundMessage msg)`. For this task, implement `DevEchoHandler`:
   - if `waId` is in `dev-allowlist`, echo the text back;
   - otherwise ignore the message.

   The handler is replaced in Task 2.
6. **Security config**: `/webhook` is `permitAll` and excluded from CSRF. Everything else stays as it is.
7. **`BotMessages`**: user-facing texts in a properties file with Romanian defaults, so they can change without touching code.

### Exposes to Task 2

`InboundMessage`, `WhatsAppClient`, the `MessageHandler` interface and the `BotMessages` texts.

### Acceptance criteria

- Valid signature → 200. Tampered body → 401. Missing header → 401.
- The handshake works with the right token and returns 403 with a wrong one.
- A duplicate message id is handled once.
- WireMock tests check the JSON sent for text, buttons and long-text splitting.
- Manual check: through an ngrok/cloudflared tunnel, a message from an allowlisted number gets echoed back.

### Setup to document in the README

1. Create a Meta Business app with the WhatsApp product. Note the `phone_number_id`.
2. Generate a permanent token from a **System User**.
3. Note the App Secret.
4. Set the webhook to `https://<middleware>/webhook` with the verify token and subscribe to `messages`.
5. For local development, use a tunnel.

---

## Task 2: Authenticate the user through the middleware with Authentik

**Goal:** only users who linked their `wa_id` to an Authentik account can use the bot. The login link the bot sends points **directly** to Authentik.

### Configuration

```yaml
aah:
  authentik:
    issuer-uri: ${AUTHENTIK_ISSUER_URI}   # https://auth.example.com/application/o/<slug>/
    base-url: ${AUTHENTIK_BASE_URL}       # https://auth.example.com
    client-id: ${AUTHENTIK_CLIENT_ID}
    client-secret: ${AUTHENTIK_CLIENT_SECRET}
    redirect-uri: ${AUTHENTIK_REDIRECT_URI}   # https://<middleware>/oidc/callback
    scopes: openid profile email offline_access
  linking:
    state-ttl: 10m
    binding-ttl: 30d
    revalidate-every: 1h
    link-resend-cooldown: 60s
    refresh-token-key: ${LINKING_REFRESH_TOKEN_KEY}
    refresh-token-salt: ${LINKING_REFRESH_TOKEN_SALT}
```

Add `spring-security-oauth2-jose` if it is missing. **Do not** use Spring's `oauth2Login`, because it binds the OIDC state to the browser session.

### Implement

1. **`UserIdentity`** record: `sub`, `username`, `email`, `groups`.
2. **Binding store** (Redis hash `binding:{wa_id}`):

   ```java
   record Binding(String waId, UserIdentity identity, BindingStatus status, // PENDING_CONFIRMATION, ACTIVE
                  Instant createdAt, Instant expiresAt, Instant revalidateAt,
                  String encryptedRefreshToken) {}
   ```

   - Operations: `find`, `savePending`, `activate`, `update`, `delete`, `findDueForRevalidation(now)`. The last one uses a sorted set `binding:revalidate` scored by `revalidateAt`.
   - Encrypt the refresh token with Spring Security Crypto (`Encryptors.delux(key, salt)`). Never log it.
3. **`LoginUrlFactory.create(waId)`**:
   - If `linkpending:{wa_id}` points to a still-valid state, return the **same** URL.
   - Otherwise generate `state`, `nonce` and `code_verifier` (32 bytes from `SecureRandom`, base64url without padding) and compute `code_challenge = base64url(SHA-256(verifier))`.
   - Store `oidc:{state}` → `{waId, codeVerifier, nonce}` and `linkpending:{wa_id}` → state, both with TTL `state-ttl`.
   - Build `{base-url}/application/o/authorize/` with `client_id`, `response_type=code`, `redirect_uri`, `scope`, `state`, `nonce`, `code_challenge` and `code_challenge_method=S256`.
4. **`GET /oidc/callback`** (`permitAll`):
   1. If there is an `error` parameter, consume the state and show a "login cancelled" page.
   2. Run `GETDEL oidc:{state}`. If it is missing, return a 400 "link expired or already used" page. Delete `linkpending:{wa_id}`.
   3. Exchange the code at `{base-url}/application/o/token/`: `authorization_code` grant with `code_verifier`, client credentials through HTTP Basic.
   4. Validate the ID token with a `JwtDecoder` built from `issuer-uri`. Add an `aud` validator (must contain `client-id`) and check that `nonce` matches. Any failure → 400 page, WARN log, no binding.
   5. Build the `UserIdentity`. Call `savePending` with the encrypted refresh token.
   6. Send the buttons "Te-ai conectat ca {username}. Tu ai fost?" with ids `link_yes` = **Da** and `link_no` = **Nu**.
   7. Respond with `302` to `https://wa.me/{bot-number}`.
5. **`AuthenticatedMessageDispatcher implements MessageHandler`**. It replaces `DevEchoHandler`, and the dev allowlist is removed.

   | Binding state | Incoming | Action |
   |---|---|---|
   | none / expired (delete first) | anything | send the login link (respect `link-resend-cooldown`) |
   | `PENDING_CONFIRMATION` | `link_yes` | `activate`, send welcome |
   | `PENDING_CONFIRMATION` | `link_no` | `delete`, send "legătura a fost anulată" |
   | `PENDING_CONFIRMATION` | other | resend buttons |
   | `ACTIVE` | text `/logout` | revoke the refresh token at `/application/o/revoke/` (best effort), `delete`, confirm |
   | `ACTIVE` | text | call `AuthenticatedMessageHandler.handle(Binding, InboundMessage)` |
   | `ACTIVE` | unsupported type | reply "doar mesaje text deocamdată" |

   For this task, `AuthenticatedMessageHandler` replies "Salut {username}" so the flow can be tested end to end.
6. **Revalidation job** (`@Scheduled`, every `revalidate-every`). For each binding that is due:
   - **Refresh succeeds:** store the rotated refresh token, if one is returned. Call the userinfo endpoint `{base-url}/application/o/userinfo/` with the new access token and update `UserIdentity` (especially `groups`). Push `revalidateAt` forward.
   - **`invalid_grant`:** delete the binding and notify the user (best effort; it may fail outside the 24h window).
   - **No refresh token:** delete the binding once `expiresAt` has passed.

   Expose a hook `onIdentityRefreshed(Binding)` for Task 3.

### Exposes to Task 3

`UserIdentity`, `Binding`, `BindingStore`, the `AuthenticatedMessageHandler` interface and the `onIdentityRefreshed` hook.

### Acceptance criteria

- WireMock fakes Authentik's token, JWKS, userinfo and revoke endpoints, with JWTs signed by a test RSA key.
- A state is accepted once only. Wrong `nonce`, `aud`, `iss` or an expired token are each rejected.
- `error=access_denied` is handled.
- Every row of the dispatcher table has a unit test.
- Revalidation is tested on the success path, on `invalid_grant` and on expiry.
- No tokens in the logs.
- Manual check: an unknown number gets the link, logs in, presses Da, then gets "Salut {username}".

### Setup to document in the README

1. In Authentik, create an OAuth2/OpenID provider:
   - **confidential** client;
   - strict redirect URI;
   - scopes `openid profile email offline_access`.
2. **Select an RS256 signing key** on the provider. Without one, tokens are HS256 and JWKS validation fails.
3. Create an application for the provider. Its slug defines the issuer URL.
4. Check that the `profile` scope mapping returns `groups`. Authentik's default mapping does, but confirm it on your version.

---

## Task 3: Resolve the user's access to the MCP servers

**Goal:** for each authenticated user, the middleware knows which MCP servers (KINA, Inventree, …) they may use and whether they have read-only or read-write access. Authentik is the source of truth, through group membership.

### Model

```java
enum McpAccessLevel { NONE, READ, READ_WRITE }

record McpAccessProfile(Map<String, McpAccessLevel> servers, Instant resolvedAt) {
    McpAccessLevel levelFor(String server) { return servers.getOrDefault(server, McpAccessLevel.NONE); }
}
```

### Configuration (group → access mapping)

```yaml
aah:
  mcp:
    servers:
      kina:
        read-groups: [aah-kina-read]
        write-groups: [aah-kina-write]
      inventree:
        read-groups: [aah-inventree-read]
        write-groups: [aah-inventree-write]
    require-any-access: false   # if true, users with NONE everywhere cannot use the bot
```

Resolution rules:

- A user in any `write-groups` → `READ_WRITE` (write implies read).
- Else a user in any `read-groups` → `READ`.
- Else → `NONE`.
- A server missing from the config means `NONE` for everyone. The default is deny.

### Implement

1. **`McpAccessResolver.resolve(UserIdentity) -> McpAccessProfile`**: a pure function from groups and config. No I/O.
2. **`McpAccessService`** with these methods:
   - `McpAccessProfile getProfile(String waId)`: reads the profile cached on the binding. It **never** calls Authentik.
   - `McpAccessLevel getLevel(String waId, String server)`.
   - `boolean canRead(String waId, String server)` / `boolean canWrite(String waId, String server)`.
   - `void refresh(Binding binding)`: re-resolves from `binding.identity().groups()` and saves.
3. Store the `McpAccessProfile` on the `Binding`. Compute it:
   - at linking time, when the binding becomes `ACTIVE`;
   - in the `onIdentityRefreshed` hook from Task 2.

   So a group change in Authentik propagates within at most `revalidate-every`.
4. If `require-any-access` is true and the profile is `NONE` for every server, refuse at confirmation time with "contul tău nu are acces la bot" and delete the binding.
5. New bot command **`/acces`**: replies with the user's current access, e.g. "KINA: citire și scriere, Inventree: doar citire". It helps users and admins debug group setup.
6. Log access changes at INFO: `wa_id` hash, server, old → new level. No PII beyond the username.

### Exposes to Task 4

`McpAccessService`, `McpAccessProfile` and `McpAccessLevel`.

### Acceptance criteria

- Unit tests for the resolver: write implies read, unknown server → NONE, multiple groups, empty groups.
- Integration test: a revalidation that returns different `groups` updates the profile.
- `require-any-access` is tested both ways.
- `/acces` prints the correct summary.

### Setup to document in the README

Create the groups in Authentik and add users to them. Explain that changes take effect within `revalidate-every`, or immediately after `/logout` + login.

---

## Task 4: Send authenticated requests to the Claude SDK microservice

**Goal:** an `ACTIVE` user's text message reaches the Claude SDK microservice together with the user's identity and MCP access profile.

### Configuration

```yaml
aah:
  broker:
    request-stream-prefix: aah.requests
    reply-stream: aah.replies
    shards: 4
```

### Message contract (`AgentRequest`, JSON, versioned)

```json
{
  "schemaVersion": 1,
  "requestId": "uuid",
  "conversationId": "wa:<wa_id>",
  "messageId": "<whatsapp message id>",
  "user": { "sub": "...", "username": "...", "groups": ["..."] },
  "mcpAccess": { "kina": "READ_WRITE", "inventree": "READ" },
  "text": "...",
  "receivedAt": "ISO-8601"
}
```

`conversationId` is an opaque key for conversation history only. It is never an identity.

### Implement

1. **`RequestPublisher.publish(AgentRequest)`**: `XADD` to `aah.requests.{shard}` with `shard = Math.floorMod(waId.hashCode(), shards)`. Messages from the same user always land on the same shard, which keeps them in order.
2. Replace the Task 2 placeholder `AuthenticatedMessageHandler` with one that:
   - builds the `AgentRequest` from the binding, `McpAccessService.getProfile` and the message;
   - publishes it;
   - optionally marks the WhatsApp message as read, so the user sees it was received.
3. Write **`CONTRACT.md`** in the repo with the request/reply schemas (reply below in Task 6), the shard rule and the consumer-group names. The Claude SDK service is implemented against this file.

### Exposes to Task 5

The populated streams `aah.requests.{0..shards-1}` and `CONTRACT.md`.

### Acceptance criteria

- Testcontainers Redis: a message from an `ACTIVE` user produces exactly one `AgentRequest` on the right shard, with the correct `mcpAccess`.
- Users who are not `ACTIVE` never produce a request.

---

## Task 5: Claude SDK microservice: consume, enforce MCP access, run the agent

**Goal:** the microservice processes each request with **only** the MCP tools the user is allowed to use.

This lives in the Claude SDK service's own repo/module and language. Follow `CONTRACT.md` from Task 4.

### Configuration (in the Claude SDK service)

```yaml
mcp_servers:
  kina:
    # connection details (url / command) as already used in the harness
    read_tools: [search_items, get_item, list_locations]   # explicit allowlist
  inventree:
    read_tools: [search_parts, get_part, get_stock]
```

The rule: users with `READ` get **only** the tools in `read_tools`. Users with `READ_WRITE` get all tools of that server. A new tool that is not listed is therefore available to writers only. The default is safe.

### Implement

1. Consume `aah.requests.{shard}` with one consumer group per shard and **one active consumer per shard**. Process sequentially within a shard.
2. For each request:
   1. Build the agent options per request. Do **not** reuse a session configured for another user.
   2. Register only the MCP servers where `mcpAccess[server] != NONE`.
   3. Build the allowed tool list. In the Agent SDK, MCP tool names have the form `mcp__<server>__<tool>`:
      - `READ` → only the `read_tools` of that server;
      - `READ_WRITE` → all tools of that server.

      Pass the list as the allowed-tools option and explicitly disallow the other tools of those servers. Check the exact option names for the SDK version in use.
   4. Load conversation history by `conversationId`.
   5. Run the agent with `text`.
3. Never trust the `mcpAccess` field for anything beyond tool selection. Never let the model's output change it.
4. **Defense in depth** (recommended; ask the owner before implementing): the MCP servers themselves should also enforce read/write per user, e.g. by receiving `user.sub` or a scoped token. Restricting tools in the agent alone is the first line of defense, not the only one.

### Exposes to Task 6

The `AgentReply` messages on `aah.replies`.

### Acceptance criteria

- A test with a `READ` user: write tools are not offered to the agent and cannot be called.
- A test with `NONE` for a server: that server is not registered at all.
- Two users interleaved on the same shard don't share sessions or tools.

---

## Task 6: Send the reply back to the user

**Goal:** close the loop. The agent's answer reaches the user on WhatsApp.

### Reply contract (`AgentReply`, on stream `aah.replies`)

```json
{
  "schemaVersion": 1,
  "requestId": "uuid",
  "conversationId": "wa:<wa_id>",
  "text": "...",
  "error": null
}
```

### Implement

1. **Claude SDK service:** after the agent finishes, publish an `AgentReply` with the same `requestId` and `conversationId`. `XACK` the request **only after** the reply is published. On failure, publish a reply with `error` set (a short internal code) and no stack traces.
2. **Middleware:** `ReplyListener` with a `StreamMessageListenerContainer` and consumer group `aah-middleware`. For each reply it:
   1. extracts `wa_id` from `conversationId`;
   2. checks the binding is still `ACTIVE`. If the user logged out meanwhile, it drops the reply and acks;
   3. sends `text` with `sendText`, which splits long messages. If `error` is set, it sends a generic message such as "A apărut o eroare, încearcă din nou". Internal details are never forwarded;
   4. `XACK`s. If sending fails after retries, it leaves the message un-acked for reclaim and logs it.

### Acceptance criteria

- Testcontainers tests:
  - a reply is sent and acked;
  - an error reply produces the generic message;
  - a reply for a logged-out user is dropped;
  - a long reply is split.
- Manual check, end to end: send a question on WhatsApp and get the agent's answer, using only the tools allowed for that user.

---

## Task 7: End-to-end hardening and documentation

1. An end-to-end test (Testcontainers + WireMock for Meta and Authentik) covering: first message → link → callback → Da → question → reply.
2. README section "WhatsApp channel" covering the setup steps from Tasks 1–3, all configuration properties and local development with a tunnel.
3. Run the security checklist below and report the result.

### Security checklist

- [ ] Webhook signature verified on raw bytes, with a constant-time comparison.
- [ ] OIDC `state` is random, single-use and short-lived. PKCE S256 is used. `nonce`, `aud`, `iss` and `exp` are checked.
- [ ] A binding becomes active only after the in-chat **Da** confirmation.
- [ ] Authentik is not on the per-message path.
- [ ] MCP access is derived only from Authentik groups, defaults to deny and is enforced per request in the Claude SDK service.
- [ ] No access, refresh or ID tokens in logs or chat. Refresh tokens are encrypted at rest. No secrets in committed config.
- [ ] Only `/webhook` and `/oidc/callback` (plus existing health endpoints) are public.
- [ ] The Claude SDK service has no WhatsApp credentials. Internal errors are never echoed to users.

---

## Out of scope

- Media messages (images, audio, documents).
- Message templates and outbound messages outside the 24h window (except the best-effort revalidation notice).
- Writing `wa_id` into Authentik user attributes.
- Device authorization grant (an alternative login flow for Task 2).

## Open questions: ask the owner, don't guess

1. Group names for MCP access (Task 3): are the suggested `aah-<server>-read/write` names fine, or do groups already exist?
2. Should users with no MCP access be able to use the bot at all (`require-any-access`)?
3. Is `revalidate-every: 1h` acceptable as the maximum delay for revoking access, and `binding-ttl: 30d` as the login lifetime?
4. Which tools of each MCP server count as read-only (`read_tools` in Task 5)?
5. Should the MCP servers also enforce per-user permissions (Task 5, step 4)?
6. Which Authentik subject mode does the provider use? It affects whether `sub` stays stable if a user is renamed.