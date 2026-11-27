BEGIN;
SELECT pg_advisory_xact_lock(7165463149021);
DO $migration$
DECLARE installed integer;
BEGIN
    SELECT installed_schema_version INTO installed FROM bms.site WHERE id=1;
    IF installed >= 13 THEN RETURN; END IF;
    IF installed IS DISTINCT FROM 12 THEN
        RAISE EXCEPTION 'BMS R3 migration 013 requires schema version 12' USING ERRCODE='55000';
    END IF;
    ALTER TABLE bms.alarm_occurrence
        ADD COLUMN affected_cell_indices integer[] NOT NULL DEFAULT '{}',
        ADD COLUMN current_affected_cell_indices integer[] NOT NULL DEFAULT '{}',
        ADD COLUMN trigger_affected_cell_indices integer[] NOT NULL DEFAULT '{}';
    ALTER TABLE bms.alarm_transition
        ADD COLUMN affected_cell_indices integer[] NOT NULL DEFAULT '{}';
    -- Preserve every legacy occurrence and its identity. No historical incidents are merged.
    UPDATE bms.alarm_occurrence SET affected_cell_indices=ARRAY[cell_index],
        current_affected_cell_indices=CASE WHEN condition_active THEN ARRAY[cell_index] ELSE '{}'::integer[] END,
        trigger_affected_cell_indices=ARRAY[cell_index]
        WHERE alarm_type='SENSOR_MODULE_FAILURE' AND cell_index IS NOT NULL;
    UPDATE bms.alarm_transition t SET affected_cell_indices=o.trigger_affected_cell_indices
        FROM bms.alarm_occurrence o WHERE t.occurrence_id=o.id AND t.transition_type='RAISED';
    UPDATE bms.site SET installed_schema_version=13,schema_applied_at=statement_timestamp() WHERE id=1;
END;
$migration$;
COMMIT;
