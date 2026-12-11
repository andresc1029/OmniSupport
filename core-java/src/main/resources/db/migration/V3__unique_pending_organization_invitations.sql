DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM organization_invitations
        WHERE accepted_at IS NULL
        GROUP BY organization_id, lower(email)
        HAVING count(*) > 1
    ) THEN
        RAISE EXCEPTION 'Duplicate pending organization invitations must be resolved before applying V3.';
    END IF;
END
$$;

CREATE UNIQUE INDEX organization_invitations_pending_email_uidx
    ON organization_invitations (organization_id, lower(email))
    WHERE accepted_at IS NULL;
