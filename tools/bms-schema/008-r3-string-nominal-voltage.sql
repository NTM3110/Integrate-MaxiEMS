BEGIN;
SELECT pg_advisory_xact_lock(7165463149021);

DO $migration$
DECLARE
    installed integer;
BEGIN
    SELECT installed_schema_version INTO installed FROM bms.site WHERE id = 1;
    IF installed IN (8, 9, 10, 11, 12, 13, 14, 15) THEN
        RETURN;
    END IF;
    IF installed IS DISTINCT FROM 7 THEN
        RAISE EXCEPTION 'BMS R3 migration 008 requires schema version 7' USING ERRCODE = '55000';
    END IF;

    ALTER TABLE bms.battery_string_config_version
        ADD COLUMN nominal_cell_voltage_v bms.finite_numeric,
        ADD COLUMN rated_voltage_v smallint,
        ADD CONSTRAINT battery_string_config_voltage_pair_check
            CHECK ((nominal_cell_voltage_v IS NULL) = (rated_voltage_v IS NULL)),
        ADD CONSTRAINT battery_string_config_nominal_voltage_check
            CHECK (nominal_cell_voltage_v IN (1.2, 2)),
        ADD CONSTRAINT battery_string_config_rated_voltage_check
            CHECK (rated_voltage_v IN (110, 220));

    UPDATE bms.site SET installed_schema_version = 8, schema_applied_at = statement_timestamp() WHERE id = 1;
END;
$migration$;

COMMIT;
