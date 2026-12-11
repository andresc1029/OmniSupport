# OmniSupport AI

MVP monorepo for a multi-tenant support inbox with a Spring Boot API, a React dashboard, and a TypeScript/Inngest worker. Knowledge retrieval uses PostgreSQL full-text search; it does not require pgvector or embeddings.

## Services

- `core-java`: Java 21 / Spring Boot REST API, Supabase JWT verification, tenant membership checks, Flyway schema migration, and PostgreSQL text search.
- `frontend-react`: React/TypeScript dashboard with Supabase sign-in, organizations, conversation history, and text knowledge management.
- `ai-worker-ts`: Inbound webhook receiver, Inngest job, knowledge lookup, LLM reply generation, and reply persistence.

## Local configuration

1. Copy the root `.env.example` to `.env` and set database, worker, webhook, and LLM values. The backend reads these directly from the process environment; PowerShell does not automatically load `.env`.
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

6. Ensure Maven 3.9+ and Java 21 are available in `PATH`. On first API startup, Flyway creates the OmniSupport tables in the configured PostgreSQL database.
7. Create or invite a user in Supabase Auth; the dashboard signs in existing users.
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
- `GET /api/organizations/{id}/conversations` — tenant-scoped inbox.
- `POST /api/organizations/{id}/conversations/{conversationId}/messages` — agent reply.
- `PATCH /api/organizations/{id}/conversations/{conversationId}/status` — take over or return a conversation to AI.
- `GET /api/organizations/{id}/knowledge/search?q=...` — PostgreSQL full-text search.
- `POST /webhooks/inbound` on the worker — accepts an inbound message using `X-Webhook-Secret`.
- `GET /api/inngest` on the worker — Inngest function endpoint.

The worker expects inbound webhook JSON with `organizationId`, `channel`, `externalId`, `content`, and optional `contactName`. The dashboard supports agent replies and handoff status, but WhatsApp/Evolution API delivery, PDF extraction, token-usage metrics, and realtime push updates still need channel/provider integration.
