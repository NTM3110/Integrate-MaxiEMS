BEGIN;
SELECT pg_advisory_xact_lock(7165463149021);
DO $migration$
DECLARE
    installed_version integer;
BEGIN
    SELECT installed_schema_version INTO installed_version FROM bms.site WHERE id = 1;
    IF installed_version IN (3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15) THEN
        RETURN;
    END IF;
    IF installed_version IS DISTINCT FROM 2 THEN
        RAISE EXCEPTION 'Expected R3 schema version 2' USING ERRCODE = '55000';
    END IF;

    ALTER TABLE bms.string_runtime
        ADD COLUMN history_current_excursion_started_at timestamptz,
        ADD COLUMN history_voltage_excursion_started_at timestamptz,
        ADD COLUMN history_next_voltage_due_at timestamptz;

    -- Development R3 has no imported historical versions.
    IF EXISTS (SELECT 1 FROM bms.battery_string_config_version) THEN
        RAISE EXCEPTION 'Cannot infer the configuration epoch for existing R3 versions' USING ERRCODE = '55000';
    END IF;
    ALTER TABLE bms.battery_string_config_version
        ADD COLUMN source_config_epoch bigint NOT NULL;

    UPDATE bms.site SET installed_schema_version = 3, schema_applied_at = statement_timestamp() WHERE id = 1;
END;
$migration$;
COMMIT;
