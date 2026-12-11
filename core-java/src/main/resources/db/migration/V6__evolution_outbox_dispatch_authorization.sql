ALTER TABLE evolution_outbox
    ADD COLUMN IF NOT EXISTS dispatch_started_at TIMESTAMPTZ;
