# AAH – Alacrity Agent Harness

AAH lets people in the organisation talk to a Claude agent over **WhatsApp**. The agent can use internal tools (MCP servers such as KINA and Inventree), but only with the rights each person has on those tools.

This README is a short summary. The full design, contracts and configuration reference live in [CONTEXT.md](CONTEXT.md).

![AAH architecture](./AAH_architecture.png)

> The diagram predates the current design (it still shows a login from WhatsApp). Where they differ, [CONTEXT.md](CONTEXT.md) is correct.

## How it works

1. **A message arrives.** WhatsApp (official Cloud API) calls the middleware's `/webhook`. The middleware checks Meta's signature, drops duplicates and answers `200` at once.
2. **Who is it?** An Authentik administrator has stored the person's phone number on their Authentik account. The middleware looks the number up (cached for a few minutes). Unknown numbers get a short "not registered" reply at most once a day. Nobody ever logs in through WhatsApp.
3. **Which tools?** Each person connects their MCP accounts once, on the web **connect page** (`/connect`, behind the Authentik login). AAH connects to each MCP server as an OAuth client, the same way claude.ai does, and stores the tokens encrypted.
4. **The agent runs.** The middleware puts the message, the user and short-lived MCP tokens on a Redis stream. The Claude SDK service runs the agent and calls the MCP servers with that user's tokens.
5. **The answer goes back.** The reply comes back on another Redis stream and the middleware sends it on WhatsApp.

## Key rules

- **Only the MCP servers decide access.** AAH knows nothing about groups or read/write rights. Each MCP server checks the user's Authentik groups itself.
- **WhatsApp is never used to authenticate.** No login links, codes or tokens in chat.
- **The Claude account** of each person is an Authentik attribute (`claude_account`), used only to record who made a request. The agent always runs on the organisation's API key.
- **No secrets in logs or chat.** MCP tokens are encrypted at rest; only short-lived access tokens leave the middleware.

## Components

| Component | Role |
|---|---|
| AAH middleware (this repo, Spring Boot) | WhatsApp webhook, phone number lookup, connect page, MCP tokens, publishing requests and delivering replies |
| Authentik | Identity provider; holds phone numbers, Claude accounts and groups |
| PostgreSQL | Encrypted per-user MCP connections |
| Redis | Short-lived state and the message broker (Redis Streams) |
| Claude SDK service | Runs the agent per request with the user's MCP tokens |
| MCP servers (KINA, Inventree) | Internal tools; each decides access on its own |

## Setup

Configuration comes only from environment variables. Copy `.env.example` to `.env` and fill in every `change-me`. You need:

- **Meta / WhatsApp:** a Business app with the WhatsApp product, a permanent System User token, the App Secret, and the webhook set to `https://<middleware>/webhook`. Use a tunnel (ngrok, cloudflared) for local development.
- **Authentik:** an OIDC provider for the connect page, a read-only service account token for the phone lookup, and the `phone_number` / `claude_account` attributes on each user.
- **Each MCP server:** AAH registered as an OAuth client, with redirect URI `https://<middleware>/connect/{server}/callback`.

Step-by-step instructions and every variable are in [CONTEXT.md](CONTEXT.md#configuration-reference).

## Status

Work in progress. Open points to verify are listed at the end of [CONTEXT.md](CONTEXT.md#open-points-to-verify-not-design-decisions).
