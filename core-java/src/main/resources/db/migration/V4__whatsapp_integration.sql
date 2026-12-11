ALTER TABLE conversations
    ADD COLUMN IF NOT EXISTS human_takeover BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE messages
    ADD COLUMN IF NOT EXISTS external_message_id TEXT,
    ADD COLUMN IF NOT EXISTS delivery_key TEXT;

CREATE UNIQUE INDEX IF NOT EXISTS messages_external_message_id_uidx
    ON messages (external_message_id)
    WHERE external_message_id IS NOT NULL;

CREATE UNIQUE INDEX IF NOT EXISTS messages_delivery_key_uidx
    ON messages (delivery_key)
    WHERE delivery_key IS NOT NULL;

CREATE TABLE IF NOT EXISTS evolution_outbox (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    message_id UUID NOT NULL UNIQUE REFERENCES messages(id) ON DELETE CASCADE,
    conversation_id UUID NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,
    organization_id UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    delivery_key TEXT NOT NULL UNIQUE,
    destination_instance TEXT NOT NULL,
    destination_number TEXT NOT NULL,
    payload_text TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'pending'
        CHECK (status IN ('pending', 'delivered', 'failed')),
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_error TEXT,
    delivered_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
