BEGIN;
SELECT pg_advisory_xact_lock(7165463149021);

DO $migration$
DECLARE
    installed integer;
BEGIN
    SELECT installed_schema_version INTO installed FROM bms.site WHERE id=1;
    IF installed IN (6, 7, 8, 9, 10, 11, 12, 13, 14, 15) THEN RETURN; END IF;
    IF installed IS DISTINCT FROM 5 THEN
        RAISE EXCEPTION 'BMS R3 migration 006 requires schema version 5';
    END IF;

    IF EXISTS (
        SELECT 1 FROM bms.measurement m
        JOIN bms.battery_string_config_version v ON (v.string_id,v.id)=(m.string_id,m.config_version_id)
        WHERE m.configured_cell_count IS DISTINCT FROM v.cell_count
           OR m.source_config_epoch IS DISTINCT FROM v.source_config_epoch
    ) THEN
        RAISE EXCEPTION 'Measurement configuration copies differ from the linked versions';
    END IF;

    ALTER TABLE bms.measurement DROP COLUMN configured_cell_count, DROP COLUMN source_config_epoch;
    UPDATE bms.site SET installed_schema_version=6,schema_applied_at=statement_timestamp() WHERE id=1;
END;
$migration$;
COMMIT;
