# OmniSupport AI

MVP monorepo for a multi-tenant support inbox with a Spring Boot API, a React dashboard, and a TypeScript/Inngest worker. Knowledge retrieval uses PostgreSQL full-text search; it does not require pgvector or embeddings.

## Services

- `core-java`: Java 21 / Spring Boot REST API, Supabase JWT verification, tenant membership checks, Flyway schema migration, and PostgreSQL text search.
- `frontend-react`: React/TypeScript dashboard with Supabase sign-in, organizations, conversation history, and text knowledge management.
- `ai-worker-ts`: Inbound webhook receiver, Inngest job, knowledge lookup, LLM reply generation, and reply persistence.

## Local configuration

1. Copy the root `.env.example` to `.env` and set database, worker, webhook, and LLM values. The backend reads these directly from the process environment; PowerShell does not automatically load `.env`.
   Set `CORS_ALLOWED_ORIGINS` to a comma-separated list of exact frontend origins (for example `http://localhost:5173,https://support.example.com`). Wildcards and URL paths are rejected.
2. Set `VITE_SUPABASE_URL`, `VITE_SUPABASE_ANON_KEY`, and `VITE_CORE_API_URL` in `frontend-react/.env.local`.
3. Copy `ai-worker-ts/.env.example` to `ai-worker-ts/.env`. Set the same `WORKER_API_KEY` and `WEBHOOK_SECRET` values used by the core API/root environment.
4. In PowerShell, load the core API values into the current session before launching:

   ```powershell
   $env:DB_URL = "jdbc:postgresql://localhost:5432/omnisupport"
   $env:DB_USER = "postgres"
   $env:DB_PASSWORD = "<your database password>"
   $env:SUPABASE_URL = "https://<your-project>.supabase.co"
   $env:WORKER_API_KEY = "<shared random value>"
   ```

   Use the database connection URL/credentials from your Supabase project's connection settings. Do not commit `.env` files.
5. Install packages once:

   ```powershell
   Set-Location frontend-react; npm install
   Set-Location ..\ai-worker-ts; npm install
   ```

6. Ensure Maven 3.9+ and Java 21 are available in `PATH`. On first API startup, Flyway creates the OmniSupport tables in the configured PostgreSQL database. The JWT issuer is derived as `${SUPABASE_URL}/auth/v1` while ES256 JWKS verification remains enabled.
7. Register through the dashboard or create/invite a user in Supabase Auth. Email confirmation and password recovery follow the Supabase project settings.
8. Start the Inngest Dev Server in another terminal if using local event processing:

   ```powershell
   npx inngest-cli@latest dev
   ```

9. From the repository root, start the available application services in separate PowerShell windows:

   ```powershell
   .\start-dev.ps1
   ```

## Main endpoints

- `GET /api/health` — liveness check.
- `GET /api/organizations` / `POST /api/organizations` — authenticated organization management.
- `GET /api/organizations/{id}/members` — list member IDs, known emails, roles, and join dates.
- `GET /api/organizations/{id}` / `PATCH /api/organizations/{id}` — read organization details; only owners can rename it.
- `POST /api/organizations/{id}/invitations` — create a seven-day invitation for an email and role (`admin`, `agent`, or `viewer`). The returned token is shown once; share it through a trusted channel.
- `POST /api/invitations/accept` — accept an invitation using its token while authenticated as the invited email address.
- `PATCH /api/organizations/{id}/members/{userId}/role` — change a member role (`owner`, `admin`, `agent`, or `viewer`).
- `DELETE /api/organizations/{id}/members/{userId}` — revoke a membership.
- `GET /api/organizations/{id}/conversations` — tenant-scoped inbox.
- `POST /api/organizations/{id}/conversations/{conversationId}/messages` — agent reply.
- `PATCH /api/organizations/{id}/conversations/{conversationId}/human-takeover` — take over or return a conversation to AI without changing its status.
- `PATCH /api/organizations/{id}/conversations/{conversationId}/status` — update the independent `open`, `pending`, or `closed` status.
- `GET /api/organizations/{id}/knowledge/search?q=...` — PostgreSQL full-text search.
- `POST /webhooks/inbound` on the worker — accepts an inbound message using `X-Webhook-Secret`.
- `POST /webhooks/evolution` on the worker — receives Evolution `messages.upsert` events.
- `GET /api/inngest` on the worker — Inngest function endpoint.

Conversation replies and status changes are available to owners, admins, and agents. Knowledge changes are available to owners and admins; all organization members can read conversations, messages, and search knowledge. Historic memberships may not have an email address until the user is added through the updated organization/invitation flows. Invitation delivery is not configured; distribute the returned token link securely.

Only owners can rename an organization, grant the owner role, or manage owner/admin memberships. Admins can invite agents/viewers and change or remove those roles, but cannot modify owners or admins. Invitations store only a SHA-256 token digest, expire after seven days, and can be accepted only by a Supabase-authenticated user whose JWT email matches the invitation. The frontend can open an email draft or copy the link; an email delivery provider is not configured.

V3 adds a partial unique index for one unaccepted invitation per organization and normalized email. Active invitations are not silently replaced; repeated requests return `409 Conflict`, preserving the link already issued. Expired invitations can be reissued by atomically rotating the stored token hash. V3 checks for existing duplicate pending invitations and fails without deleting or rewriting rows if any are found.

The normalized worker webhook accepts `organizationId`, `channel`, `externalId`, `content`, and optional `contactName`; non-WhatsApp channels continue to persist AI replies in OmniSupport. Evolution instance mappings are configured in `ai-worker-ts/.env` using `EVOLUTION_INSTANCES` (organization ID, instance name, API base URL, and Evolution API key). Set `EVOLUTION_WEBHOOK_SECRET` to a separate shared secret and configure Evolution's per-instance webhook custom headers with `x-omnisupport-secret` set to that value before enabling the webhook. The worker rejects Evolution webhooks when this secret is missing or invalid. Evolution 2.3.8 includes an `apikey` property in webhook payloads, but OmniSupport deliberately does not treat that body field as webhook authentication.

AI replies to WhatsApp are stored in the persistent `evolution_outbox`. A scheduled Inngest function claims due entries with a database lease, requests dispatch authorization from Java, sends through Evolution only after authorization, and records confirmation or retry state. V6 records the logical dispatch start in `dispatch_started_at`. Authorization and Human Takeover lock the conversation first and the outbox row second: if takeover wins, pending and unstarted `sending` entries are cancelled and cannot be authorized; if authorization wins, that delivery is considered in flight and takeover does not cancel it. A request already authorized may be sent or remain in flight after takeover because PostgreSQL cannot atomically coordinate an external HTTP request.

Delivery failures are retried with increasing delays up to five total attempts; exhausted entries become `failed` instead of remaining pending. If an already-authorized attempt fails after takeover, it is cancelled rather than retried. A worker/backend failure after authorization can leave the outcome ambiguous; lease recovery can result in a repeated send if takeover is not active. If takeover is active before a worker reports the result, the expired dispatch is not retried and may remain `sending` for manual reconciliation.

Evolution API 2.3.8's text-send request does not accept a provider idempotency key. If Evolution accepts a send but the worker loses the response or fails before recording confirmation in OmniSupport, a later lease recovery may send the same text again. The outbox therefore provides durable at-least-once delivery attempts, not exactly-once WhatsApp delivery. V5 scopes inbound message uniqueness by organization, channel, source instance, and external message ID without deleting historical messages. Apply V4–V6 through the normal, authorized deployment process; the application does not run production migrations during this integration work.
