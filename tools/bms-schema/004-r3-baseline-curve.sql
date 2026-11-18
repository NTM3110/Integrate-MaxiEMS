BEGIN;
SELECT pg_advisory_xact_lock(7165463149021);

-- R3 v7 uses Ah-valued reasons. Keep its curve reader installed during replay.
DO $definition$
BEGIN
IF (SELECT installed_schema_version FROM bms.site WHERE id=1) < 7 THEN
-- Called inside approval, or once for approved results saved before curve publication.
CREATE OR REPLACE FUNCTION bms.publish_initial_baseline_curve(result_run bigint)
RETURNS void LANGUAGE plpgsql AS $curve$
DECLARE
    basis numeric;
    configured_cells integer;
    published timestamptz;
BEGIN
    SELECT e.rated_capacity_ah,e.cell_count,r.result_published_at
    INTO STRICT basis,configured_cells,published
    FROM bms.calibration_run r
    JOIN bms.calibration_step process ON process.id=r.step_id
    JOIN bms.calibration_step stage ON stage.id=process.parent_stage_id
    JOIN bms.calibration_event e ON e.id=stage.event_id
    JOIN bms.calibration_runtime rt ON rt.run_id=r.id
    WHERE r.id=result_run AND e.event_type='INITIAL_BASELINE' AND e.status='COMPLETED'
        AND process.step_type='CONTROLLED_DISCHARGE' AND stage.step_type='DISCHARGE'
        AND r.state='COMPLETED' AND r.approved_at IS NOT NULL
        AND rt.endpoint_endpoint_type='CUTOFF' AND rt.endpoint_corrected_ah>0
        AND rt.safety_frozen_used_ah IS NULL
    FOR UPDATE OF r;

    IF published IS NOT NULL THEN RETURN; END IF;

    INSERT INTO bms.calibration_curve_point
        (run_id,cell_index,point_order,sample_id,milestone_pct,discharged_ah,
         normalized_actual_dod_pct,cell_voltage_v,cell_temperature_c,cell_resistance_uohm)
    WITH candidates AS (
        SELECT cutoff.cell_index,u.id AS sample_id,cutoff.cutoff_raw_used_ah AS capacity,
            CASE WHEN u.id=cutoff.cutoff_endpoint_sample_id THEN cutoff.cutoff_raw_used_ah ELSE u.raw_used_ah END AS ah,
            CASE WHEN u.id=cutoff.cutoff_endpoint_sample_id THEN cutoff.cutoff_raw_used_ah/basis*100
                 ELSE source.milestone END AS milestone,
            c.voltage_v,c.temperature_c,c.resistance_uohm,u.id=cutoff.cutoff_endpoint_sample_id AS endpoint
        FROM bms.calibration_cell cutoff
        JOIN bms.measurement_use u ON u.run_id=cutoff.run_id AND u.purpose='CALIBRATION' AND u.quality='VALID'
        JOIN bms.measurement_cell c ON c.measurement_id=u.measurement_id AND c.cell_index=cutoff.cell_index
        LEFT JOIN LATERAL (
            SELECT max(CASE WHEN reason_code='START_SNAPSHOT' THEN 0 ELSE milestone_value END) AS milestone
            FROM bms.measurement_reason WHERE use_id=u.id
                AND reason_code IN ('START_SNAPSHOT','DOD_MILESTONE_5_PERCENT')
        ) source ON true
        WHERE cutoff.run_id=result_run AND cutoff.cutoff_initialized AND cutoff.cutoff_raw_used_ah>0
            AND c.quality_code IN ('VALID','FRESH') AND c.voltage_v>0
            AND (u.id=cutoff.cutoff_endpoint_sample_id
                OR (source.milestone IS NOT NULL AND u.raw_used_ah>=0 AND u.raw_used_ah<cutoff.cutoff_raw_used_ah))
    ), unique_points AS (
        SELECT DISTINCT ON (cell_index,milestone) *
        FROM candidates ORDER BY cell_index,milestone,endpoint DESC,ah,sample_id
    )
    SELECT result_run,cell_index,
        row_number() OVER (PARTITION BY cell_index ORDER BY ah,endpoint,sample_id)-1,
        sample_id,milestone,ah,ah/capacity*100,voltage_v,temperature_c,resistance_uohm
    FROM unique_points;

    IF (SELECT count(*) FROM bms.calibration_curve_point
            WHERE run_id=result_run AND normalized_actual_dod_pct=100
              AND cell_index BETWEEN 1 AND configured_cells) <> configured_cells THEN
        RAISE EXCEPTION 'Full-cutoff curve requires valid evidence for every configured cell' USING ERRCODE='23514';
    END IF;

    UPDATE bms.calibration_run SET result_published_at=now(),result_algorithm_version='R3_FULL_CUTOFF_V1',
        result_integrity_status='VALID' WHERE id=result_run;
END;
$curve$;

END IF;
END;
$definition$;

DO $migration$
DECLARE
    installed_version integer;
    approved record;
BEGIN
    SELECT installed_schema_version INTO installed_version FROM bms.site WHERE id=1;
    IF installed_version>=4 THEN RETURN; END IF;
    IF installed_version IS DISTINCT FROM 3 THEN
        RAISE EXCEPTION 'Expected R3 schema version 3' USING ERRCODE='55000';
    END IF;

    FOR approved IN
        SELECT e.string_id,r.id,a.action_id
        FROM bms.calibration_action a JOIN bms.calibration_event e ON e.id=a.event_id
        JOIN bms.calibration_run r ON r.id=a.run_id
        WHERE a.effect_kind='BASELINE_APPROVAL' AND e.event_type='INITIAL_BASELINE'
            AND e.status='COMPLETED' AND r.approved_at IS NOT NULL
        ORDER BY r.approved_at,r.id
    LOOP
        PERFORM bms.publish_initial_baseline_curve(approved.id);
        WITH selected AS (
            UPDATE bms.battery_string SET active_baseline_run_id=approved.id,
                baseline_selection_epoch=baseline_selection_epoch+1
            WHERE id=approved.string_id AND active_baseline_run_id IS NULL
            RETURNING id,baseline_selection_epoch
        )
        INSERT INTO bms.string_change (action_id,string_id,change_kind,observation_state,
            after_baseline_run_id,before_selection_epoch,after_selection_epoch)
        SELECT approved.action_id,id,'BASELINE','KNOWN',approved.id,
            baseline_selection_epoch-1,baseline_selection_epoch FROM selected;
    END LOOP;

    UPDATE bms.site SET installed_schema_version=4,schema_applied_at=statement_timestamp() WHERE id=1;
END;
$migration$;
COMMIT;
