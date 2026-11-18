BEGIN;
SELECT pg_advisory_xact_lock(7165463149021);

DO $migration$
DECLARE
    installed integer;
BEGIN
    SELECT installed_schema_version INTO installed FROM bms.site WHERE id = 1;
    IF installed >= 11 THEN
        RETURN;
    END IF;
    IF installed IS DISTINCT FROM 10 THEN
        RAISE EXCEPTION 'BMS R3 migration 011 requires schema version 10' USING ERRCODE = '55000';
    END IF;

    -- The typed milestone and the plain selection reason used to be written separately.
    DELETE FROM bms.measurement_reason plain
    USING bms.measurement_use use_row
    WHERE plain.use_id = use_row.id AND use_row.purpose = 'CALIBRATION'
        AND plain.reason_code IN ('TARGET_DOD', 'CUTOFF')
        AND plain.milestone_type IS NULL AND plain.milestone_value IS NULL
        AND plain.occurrence_number IS NULL AND plain.due_at IS NULL
        AND plain.threshold_value IS NULL AND plain.observed_value IS NULL
        AND plain.reference_value IS NULL AND plain.history_milestone_ah IS NULL
        AND plain.history_discharge_run_id IS NULL AND plain.alarm_occurrence_id IS NULL
        AND EXISTS (
            SELECT 1 FROM bms.measurement_reason typed
            WHERE typed.use_id = plain.use_id AND typed.reason_code = plain.reason_code
                AND typed.milestone_type = plain.reason_code AND typed.milestone_value IS NOT NULL
        );

    UPDATE bms.site SET installed_schema_version = 11, schema_applied_at = statement_timestamp() WHERE id = 1;
END;
$migration$;

COMMIT;
