BEGIN;
SELECT pg_advisory_xact_lock(7165463149021);

DO $migration$
DECLARE
    installed integer;
BEGIN
    SELECT installed_schema_version INTO installed FROM bms.site WHERE id = 1;
    IF installed >= 12 THEN
        RETURN;
    END IF;
    IF installed IS DISTINCT FROM 11 THEN
        RAISE EXCEPTION 'BMS R3 migration 012 requires schema version 11' USING ERRCODE = '55000';
    END IF;

    ALTER TABLE bms.alarm_occurrence ADD COLUMN trigger_reference_sample_id BIGINT
        REFERENCES bms.measurement_use(id);

    UPDATE bms.site SET installed_schema_version = 12, schema_applied_at = statement_timestamp() WHERE id = 1;
END;
$migration$;

COMMIT;
