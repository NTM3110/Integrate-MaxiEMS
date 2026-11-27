BEGIN;
SELECT pg_advisory_xact_lock(7165463149021);

DO $migration$
DECLARE
    installed integer;
BEGIN
    SELECT installed_schema_version INTO installed FROM bms.site WHERE id=1;
    IF installed IN (5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15) THEN
        RETURN;
    END IF;
    IF installed IS DISTINCT FROM 4 THEN
        RAISE EXCEPTION 'BMS R3 migration 005 requires schema version 4';
    END IF;

    ALTER TABLE bms.asset_soh_entry
        ADD COLUMN source_event_id bigint,
        ADD CONSTRAINT asset_soh_source_event_fk FOREIGN KEY (source_event_id)
            REFERENCES bms.calibration_event(id),
        ADD CONSTRAINT asset_soh_source_event_check
            CHECK ((source = 'CALIBRATION') = (source_event_id IS NOT NULL));

    CREATE UNIQUE INDEX asset_soh_source_event_unique
        ON bms.asset_soh_entry(asset_id,source_event_id) WHERE source_event_id IS NOT NULL;

    UPDATE bms.site SET installed_schema_version=5,schema_applied_at=statement_timestamp() WHERE id=1;
END;
$migration$;

CREATE OR REPLACE FUNCTION bms.validate_asset_soh_source_event()
RETURNS trigger LANGUAGE plpgsql AS $validate$
BEGIN
    IF NEW.source_event_id IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM bms.asset asset JOIN bms.calibration_event event ON event.string_id=asset.string_id
        WHERE asset.id=NEW.asset_id AND event.id=NEW.source_event_id
    ) THEN
        RAISE EXCEPTION 'Asset and SoH source event must belong to the same battery string'
            USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$validate$;

CREATE OR REPLACE TRIGGER asset_soh_validate_source_event
BEFORE INSERT OR UPDATE OF asset_id,source_event_id ON bms.asset_soh_entry
FOR EACH ROW EXECUTE FUNCTION bms.validate_asset_soh_source_event();

-- The approval action identifies the authoritative run even if a later event
-- becomes the reference displayed in Asset Management.
CREATE OR REPLACE FUNCTION bms.publish_asset_event_soh(approved_event bigint)
RETURNS void LANGUAGE sql AS $publish$
    INSERT INTO bms.asset_soh_entry(asset_id,soh_pct,measured_at,source,source_event_id)
    SELECT asset.id,rt.endpoint_capacity_soh_pct,m.measured_at,'CALIBRATION',event.id
    FROM bms.calibration_event event
    JOIN bms.asset asset ON asset.string_id=event.string_id AND asset.asset_type='BMS_STRING_PROFILE'
    JOIN bms.calibration_action approval ON approval.event_id=event.id AND approval.effect_kind='BASELINE_APPROVAL'
    JOIN bms.calibration_run run ON run.id=approval.run_id AND run.approved_at IS NOT NULL
    JOIN bms.calibration_runtime rt ON rt.run_id=run.id AND rt.endpoint_sample_id=run.report_selected_sample_id
    JOIN bms.measurement_use u ON u.id=run.report_selected_sample_id AND u.run_id=run.id
        AND u.purpose='CALIBRATION' AND u.quality='VALID'
    JOIN bms.measurement m ON m.id=u.measurement_id
    WHERE event.id=approved_event AND event.status='COMPLETED'
        AND event.event_type IN ('INITIAL_BASELINE','SIX_MONTH_INSPECTION')
        AND rt.endpoint_capacity_soh_pct IS NOT NULL
    ON CONFLICT (asset_id,source_event_id) WHERE source_event_id IS NOT NULL DO NOTHING;
$publish$;

SELECT bms.publish_asset_event_soh(id) FROM bms.calibration_event
WHERE status='COMPLETED' AND event_type IN ('INITIAL_BASELINE','SIX_MONTH_INSPECTION');

COMMIT;
