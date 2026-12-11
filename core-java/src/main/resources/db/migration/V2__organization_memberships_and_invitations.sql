ALTER TABLE organization_members
    ADD COLUMN IF NOT EXISTS email TEXT;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conname = 'organization_members_role_check'
          AND conrelid = 'organization_members'::regclass
    ) THEN
        ALTER TABLE organization_members
            ADD CONSTRAINT organization_members_role_check
            CHECK (role IN ('owner', 'admin', 'agent', 'viewer')) NOT VALID;
    END IF;
END
$$;

CREATE TABLE IF NOT EXISTS organization_invitations (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
    email TEXT NOT NULL,
    role TEXT NOT NULL CHECK (role IN ('admin', 'agent', 'viewer')),
    token_hash TEXT NOT NULL UNIQUE,
    invited_by UUID NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    accepted_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS organization_invitations_org_created_idx
    ON organization_invitations (organization_id, created_at DESC);
