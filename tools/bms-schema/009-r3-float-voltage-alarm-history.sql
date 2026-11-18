BEGIN;
SELECT pg_advisory_xact_lock(7165463149021);

DO $migration$
DECLARE
    installed integer;
BEGIN
    SELECT installed_schema_version INTO installed FROM bms.site WHERE id = 1;
    IF installed >= 9 THEN
        RETURN;
    END IF;
    IF installed IS DISTINCT FROM 8 THEN
        RAISE EXCEPTION 'BMS R3 migration 009 requires schema version 8' USING ERRCODE = '55000';
    END IF;

    ALTER TABLE bms.measurement_reason
        ADD COLUMN alarm_occurrence_id bigint,
        ADD CONSTRAINT measurement_reason_alarm_occurrence_fk
            FOREIGN KEY (alarm_occurrence_id) REFERENCES bms.alarm_occurrence(id),
        ADD CONSTRAINT measurement_reason_float_voltage_alarm_check CHECK (
            ((reason_code = 'FLOAT_VOLTAGE_ALARM') = (alarm_occurrence_id IS NOT NULL))
            AND (alarm_occurrence_id IS NULL OR (
                occurrence_number IS NOT DISTINCT FROM alarm_occurrence_id
                AND due_at IS NOT NULL
                AND threshold_value IS NOT NULL
                AND observed_value IS NOT NULL
            ))
        );

    CREATE UNIQUE INDEX measurement_reason_float_voltage_alarm_due_idx
        ON bms.measurement_reason (alarm_occurrence_id, due_at)
        WHERE alarm_occurrence_id IS NOT NULL;

    UPDATE bms.site SET installed_schema_version = 9, schema_applied_at = statement_timestamp() WHERE id = 1;
END;
$migration$;

COMMIT;
