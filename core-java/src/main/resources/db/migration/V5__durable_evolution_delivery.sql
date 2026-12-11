ALTER TABLE evolution_outbox
    DROP CONSTRAINT IF EXISTS evolution_outbox_status_check;

ALTER TABLE evolution_outbox
    ADD CONSTRAINT evolution_outbox_status_check
        CHECK (status IN ('pending', 'sending', 'delivered', 'failed', 'cancelled'));

ALTER TABLE evolution_outbox
    ADD COLUMN IF NOT EXISTS lease_token UUID,
    ADD COLUMN IF NOT EXISTS lease_until TIMESTAMPTZ;

ALTER TABLE messages
    ADD COLUMN IF NOT EXISTS source_organization_id UUID,
    ADD COLUMN IF NOT EXISTS source_channel TEXT,
    ADD COLUMN IF NOT EXISTS source_instance TEXT NOT NULL DEFAULT '';

UPDATE messages m
SET source_organization_id = c.organization_id,
    source_channel = c.channel
FROM conversations c
WHERE c.id = m.conversation_id
  AND (m.source_organization_id IS NULL OR m.source_channel IS NULL);

ALTER TABLE messages
    ADD CONSTRAINT messages_external_message_scope_check
        CHECK (
            external_message_id IS NULL
            OR (source_organization_id IS NOT NULL AND source_channel IS NOT NULL)
        );

DROP INDEX IF EXISTS messages_external_message_id_uidx;

CREATE UNIQUE INDEX IF NOT EXISTS messages_scoped_external_message_id_uidx
    ON messages (source_organization_id, source_channel, source_instance, external_message_id)
    WHERE external_message_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS evolution_outbox_due_idx
    ON evolution_outbox (next_attempt_at, created_at)
    WHERE status IN ('pending', 'sending');

UPDATE evolution_outbox
SET status = 'failed',
    last_error = COALESCE(last_error, 'Delivery attempt limit reached before outbox recovery.'),
    updated_at = now()
WHERE status = 'pending' AND attempts >= 5;
