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
- `PATCH /api/organizations/{id}/conversations/{conversationId}/status` — take over or return a conversation to AI.
- `GET /api/organizations/{id}/knowledge/search?q=...` — PostgreSQL full-text search.
- `POST /webhooks/inbound` on the worker — accepts an inbound message using `X-Webhook-Secret`.
- `GET /api/inngest` on the worker — Inngest function endpoint.

Conversation replies and status changes are available to owners, admins, and agents. Knowledge changes are available to owners and admins; all organization members can read conversations, messages, and search knowledge. Historic memberships may not have an email address until the user is added through the updated organization/invitation flows. Invitation delivery is not configured; distribute the returned token link securely.

Only owners can rename an organization, grant the owner role, or manage owner/admin memberships. Admins can invite agents/viewers and change or remove those roles, but cannot modify owners or admins. Invitations store only a SHA-256 token digest, expire after seven days, and can be accepted only by a Supabase-authenticated user whose JWT email matches the invitation. The frontend can open an email draft or copy the link; an email delivery provider is not configured.

V3 adds a partial unique index for one unaccepted invitation per organization and normalized email. Active invitations are not silently replaced; repeated requests return `409 Conflict`, preserving the link already issued. Expired invitations can be reissued by atomically rotating the stored token hash. V3 checks for existing duplicate pending invitations and fails without deleting or rewriting rows if any are found.

The worker expects inbound webhook JSON with `organizationId`, `channel`, `externalId`, `content`, and optional `contactName`. The dashboard supports agent replies and handoff status, but WhatsApp/Evolution API delivery, PDF extraction, token-usage metrics, and realtime push updates still need channel/provider integration.
