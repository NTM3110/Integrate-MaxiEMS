BEGIN;
SELECT pg_advisory_xact_lock(7165463149021);
DO $migration$
DECLARE installed integer;
BEGIN
    SELECT installed_schema_version INTO installed FROM bms.site WHERE id = 1;
    IF installed >= 16 THEN RETURN; END IF;
    IF installed IS DISTINCT FROM 15 THEN
        RAISE EXCEPTION 'BMS R3 migration 016 requires schema version 15' USING ERRCODE = '55000';
    END IF;

    ALTER TABLE bms.site
        ADD COLUMN tc_current_offset_modbus0 SMALLINT NOT NULL DEFAULT 0 CHECK (tc_current_offset_modbus0 >= -32767),
        ADD COLUMN tc_current_offset_modbus1 SMALLINT NOT NULL DEFAULT 0 CHECK (tc_current_offset_modbus1 >= -32767),
        ADD COLUMN tc_current_offset_modbus2 SMALLINT NOT NULL DEFAULT 0 CHECK (tc_current_offset_modbus2 >= -32767);

    UPDATE bms.site SET installed_schema_version = 16, schema_applied_at = statement_timestamp() WHERE id = 1;
END
$migration$;
COMMIT;
