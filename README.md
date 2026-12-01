# AAH – Alacrity Agent Harness

AAH lets people in the organisation talk to a Claude agent over **WhatsApp**. The agent can read from internal tools (MCP servers: KINA and InvenTree for the MVP), always with the rights the person has on those tools.

This README is a short summary. The full design is in [CONTEXT.md](CONTEXT.md) and the implementation plan in [TASK.md](TASK.md). The design follows the architecture review in issue #1.

![AAH architecture](./AAH_architecture.png)

> Diagram source: [AAH_architecture.drawio](AAH_architecture.drawio) (open it in draw.io / diagrams.net). The PNG is an export of it.

## How it works

1. **A message arrives.** WhatsApp (official Cloud API) calls `/webhook`. The app checks Meta's signature.
2. **Who is it?** An Authentik administrator has put the person's phone number on their account. The app syncs all users with a phone number every few minutes and looks the sender up in memory. **Unknown numbers get nothing at all**: no reply, no read receipt, no work.
3. **Which tools?** Each person connects their MCP accounts once on the web **connect page** (`/connect`, behind the Authentik login). The app connects to each MCP server as an OAuth client, like claude.ai does, and keeps the tokens encrypted.
4. **The agent runs.** The Spring app calls a small, stateless **runner** (TypeScript, built on the official Claude API SDK `@anthropic-ai/sdk`) over local HTTP. The runner reaches the MCP servers only through a **forwarder** inside the Spring app, which swaps a one-run handle for the user's real token and lets through only an allowlist of read-only tools.
5. **The answer goes back** on WhatsApp. The app keeps a few hours of conversation history (text only) so follow-up questions work.

## Key rules

- **WhatsApp is never used to authenticate.** No login links, codes or tokens in chat.
- **Each MCP server decides what the user may do; AAH decides what the agent may do** (read-only tools, listed by name).
- **The runner never holds a user token,** has no database and no WhatsApp credentials, and has no tools of its own: the model only sees the MCP tools that came through the forwarder, checked on every run.
- **Limits:** one run per user at a time, a global cap on parallel runs, per-user and daily budgets, a timeout per run.
- **No secrets in logs or chat.** The app refuses to start while any setting is missing or still `change-me`.

## Components

| Component | Role |
|---|---|
| AAH app (this repo, Spring Boot) | Webhook, directory sync, connect page, MCP tokens, forwarder, history, limits, delivery, audit |
| Runner (`runner/`, TypeScript, `@anthropic-ai/sdk`) | Runs one Claude agent run per call; stateless, internal only. Dev container: `.devcontainer/runner/` |
| Authentik | Users, phone numbers, logins |
| PostgreSQL | MCP connections (encrypted), OAuth clients, history, audit |
| Redis | Webhook dedupe and OAuth state |
| MCP servers (KINA, InvenTree) | Internal tools; each decides access on its own |

## Setup

Configuration comes only from environment variables: copy `.env.example` to `.env` and fill in every `change-me`. In short:

- **Meta / WhatsApp:** a Business app with the WhatsApp product, a permanent System User token, the App Secret, and the webhook `https://<host>/webhook`. Use a tunnel for local development.
- **Authentik:** an OIDC provider for the connect page with subject mode "Based on the User's UUID", a read-only service account token for the directory sync, and the `phone_number` attribute (E.164) on each user.
- **MCP servers:** nothing to configure by hand; the app discovers their endpoints and registers itself.
- **Deployment:** Docker Compose behind Caddy. PostgreSQL, Redis and the runner are not published, and Caddy never routes `/mcp/**`.

Details and every variable: [CONTEXT.md](CONTEXT.md#configuration-reference).

## Status

Design accepted; implementation starts with [TASK.md](TASK.md) task 1 (scaffold fixes), then a spike of the runner against KINA.
