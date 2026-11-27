BEGIN;
SELECT pg_advisory_xact_lock(7165463149021);
DO $migration$
DECLARE installed integer;
BEGIN
    SELECT installed_schema_version INTO installed FROM bms.site WHERE id=1;
    IF installed >= 14 THEN RETURN; END IF;
    IF installed IS DISTINCT FROM 13 THEN
        RAISE EXCEPTION 'BMS R3 migration 014 requires schema version 13' USING ERRCODE='55000';
    END IF;
    ALTER TABLE bms.measurement_reason ADD COLUMN alarm_history_purged_at timestamptz;
    ALTER TABLE bms.measurement_reason DROP CONSTRAINT measurement_reason_float_voltage_alarm_check;
    ALTER TABLE bms.measurement_reason ADD CONSTRAINT measurement_reason_float_voltage_alarm_check CHECK (
        ((reason_code='FLOAT_VOLTAGE_ALARM')=(alarm_occurrence_id IS NOT NULL OR alarm_history_purged_at IS NOT NULL))
        AND NOT (alarm_occurrence_id IS NOT NULL AND alarm_history_purged_at IS NOT NULL)
        AND (alarm_history_purged_at IS NULL OR occurrence_number IS NULL)
        AND ((alarm_occurrence_id IS NULL AND alarm_history_purged_at IS NULL)
            OR (due_at IS NOT NULL AND threshold_value IS NOT NULL AND observed_value IS NOT NULL))
        AND (alarm_occurrence_id IS NULL OR occurrence_number IS NOT DISTINCT FROM alarm_occurrence_id)
    );
    UPDATE bms.site SET installed_schema_version=14,schema_applied_at=statement_timestamp() WHERE id=1;
END;
$migration$;
COMMIT;
