BEGIN;
SELECT pg_advisory_xact_lock(7165463149021);

DO $migration$
DECLARE
    installed integer;
BEGIN
    SELECT installed_schema_version INTO installed FROM bms.site WHERE id = 1;
    IF installed >= 10 THEN
        RETURN;
    END IF;
    IF installed IS DISTINCT FROM 9 THEN
        RAISE EXCEPTION 'BMS R3 migration 010 requires schema version 9' USING ERRCODE = '55000';
    END IF;

    ALTER TABLE bms.account ADD COLUMN password_change_required boolean NOT NULL DEFAULT false;

    UPDATE bms.site SET installed_schema_version = 10, schema_applied_at = statement_timestamp() WHERE id = 1;
END;
$migration$;

COMMIT;
