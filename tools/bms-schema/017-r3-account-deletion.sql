BEGIN;
SELECT pg_advisory_xact_lock(7165463149021);
DO $migration$
DECLARE installed integer;
BEGIN
    SELECT installed_schema_version INTO installed FROM bms.site WHERE id = 1;
    IF installed >= 17 THEN RETURN; END IF;
    IF installed IS DISTINCT FROM 16 THEN
        RAISE EXCEPTION 'BMS R3 migration 017 requires schema version 16' USING ERRCODE = '55000';
    END IF;

    ALTER TABLE bms.account ADD COLUMN deleted_at TIMESTAMPTZ,
        ADD CONSTRAINT account_deleted_disabled CHECK (deleted_at IS NULL OR NOT enabled);

    UPDATE bms.site SET installed_schema_version = 17, schema_applied_at = statement_timestamp() WHERE id = 1;
END
$migration$;
COMMIT;
