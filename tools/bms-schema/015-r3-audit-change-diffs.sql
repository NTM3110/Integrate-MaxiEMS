BEGIN;
SELECT pg_advisory_xact_lock(7165463149021);
DO $migration$
DECLARE installed integer;
BEGIN
    SELECT installed_schema_version INTO installed FROM bms.site WHERE id = 1;
    IF installed >= 15 THEN RETURN; END IF;
    IF installed IS DISTINCT FROM 14 THEN
        RAISE EXCEPTION 'BMS R3 migration 015 requires schema version 14' USING ERRCODE = '55000';
    END IF;

    CREATE FUNCTION bms.audit_jsonb_diff(old_values jsonb, new_values jsonb) RETURNS jsonb
    LANGUAGE sql IMMUTABLE SET search_path = pg_catalog
    AS $diff$
        SELECT COALESCE(jsonb_object_agg(field, jsonb_build_object('old', old_value, 'new', new_value)), '{}'::jsonb)
        FROM jsonb_each(old_values) AS old_fields(field, old_value)
        FULL JOIN jsonb_each(new_values) AS new_fields(field, new_value) USING (field)
        WHERE COALESCE(old_value, 'null'::jsonb) IS DISTINCT FROM COALESCE(new_value, 'null'::jsonb)
    $diff$;

    ALTER TABLE bms.asset_change ADD COLUMN changes jsonb NOT NULL DEFAULT '{}'::jsonb
        CHECK (jsonb_typeof(changes) = 'object');
    ALTER TABLE bms.string_change ADD COLUMN changes jsonb NOT NULL DEFAULT '{}'::jsonb
        CHECK (jsonb_typeof(changes) = 'object');

    UPDATE bms.asset_change AS change
    SET changes = (
        SELECT bms.audit_jsonb_diff(
            jsonb_object_agg(field_name, old_value),
            jsonb_object_agg(field_name, new_value))
        FROM (
            SELECT regexp_replace(field.key, '^before_(site|asset)_', '\1.') AS field_name,
                   field.value AS old_value,
                   to_jsonb(change) -> ('after_' || substr(field.key, 8)) AS new_value
            FROM jsonb_each(to_jsonb(change)) AS field
            WHERE field.key ~ '^before_(site|asset)_'
        ) AS fields
    );
    ALTER TABLE bms.asset_change
        DROP COLUMN before_site_site_label,
        DROP COLUMN before_site_owner,
        DROP COLUMN before_site_operational_team,
        DROP COLUMN before_site_substation,
        DROP COLUMN before_site_coordinates,
        DROP COLUMN before_site_maxicom_serial,
        DROP COLUMN before_asset_serial_number,
        DROP COLUMN before_asset_manufacturer,
        DROP COLUMN before_asset_model,
        DROP COLUMN before_asset_manufacture_date,
        DROP COLUMN before_asset_installation_date,
        DROP COLUMN before_asset_dc_level,
        DROP COLUMN before_asset_battery_bank_id,
        DROP COLUMN before_asset_technology,
        DROP COLUMN before_asset_batch_lot_number,
        DROP COLUMN before_asset_commissioning_date,
        DROP COLUMN before_asset_responsible_person,
        DROP COLUMN before_asset_sensor_mapping,
        DROP COLUMN before_asset_sensor_calibration_status,
        DROP COLUMN before_asset_replacement_date,
        DROP COLUMN before_asset_normal_voltage,
        DROP COLUMN before_asset_current_limit,
        DROP COLUMN before_asset_test_ocv,
        DROP COLUMN before_asset_test_float_voltage,
        DROP COLUMN before_asset_test_ir,
        DROP COLUMN before_asset_test_negative_terminal_temp,
        DROP COLUMN before_asset_replacement_soh_threshold,
        DROP COLUMN before_asset_soh_warning_threshold,
        DROP COLUMN after_site_site_label,
        DROP COLUMN after_site_owner,
        DROP COLUMN after_site_operational_team,
        DROP COLUMN after_site_substation,
        DROP COLUMN after_site_coordinates,
        DROP COLUMN after_site_maxicom_serial,
        DROP COLUMN after_asset_serial_number,
        DROP COLUMN after_asset_manufacturer,
        DROP COLUMN after_asset_model,
        DROP COLUMN after_asset_manufacture_date,
        DROP COLUMN after_asset_installation_date,
        DROP COLUMN after_asset_dc_level,
        DROP COLUMN after_asset_battery_bank_id,
        DROP COLUMN after_asset_technology,
        DROP COLUMN after_asset_batch_lot_number,
        DROP COLUMN after_asset_commissioning_date,
        DROP COLUMN after_asset_responsible_person,
        DROP COLUMN after_asset_sensor_mapping,
        DROP COLUMN after_asset_sensor_calibration_status,
        DROP COLUMN after_asset_replacement_date,
        DROP COLUMN after_asset_normal_voltage,
        DROP COLUMN after_asset_current_limit,
        DROP COLUMN after_asset_test_ocv,
        DROP COLUMN after_asset_test_float_voltage,
        DROP COLUMN after_asset_test_ir,
        DROP COLUMN after_asset_test_negative_terminal_temp,
        DROP COLUMN after_asset_replacement_soh_threshold,
        DROP COLUMN after_asset_soh_warning_threshold;

    UPDATE bms.string_change AS change
    SET changes = (
        SELECT bms.audit_jsonb_diff(
            jsonb_object_agg(field_name, old_value),
            jsonb_object_agg(field_name, new_value))
        FROM (
            SELECT regexp_replace(field.key, '^before_(alarm)_', '\1.') AS field_name,
                   field.value AS old_value,
                   to_jsonb(change) -> ('after_' || substr(field.key, 8)) AS new_value
            FROM jsonb_each(to_jsonb(change)) AS field
            WHERE field.key ~ '^before_(alarm)_'
        ) AS fields
    );
    ALTER TABLE bms.string_change
        DROP COLUMN before_alarm_mode,
        DROP COLUMN before_alarm_low_cell_deviation_fraction,
        DROP COLUMN before_alarm_high_cell_deviation_fraction,
        DROP COLUMN before_alarm_battery_voltage_low_v,
        DROP COLUMN before_alarm_battery_voltage_high_v,
        DROP COLUMN before_alarm_resistance_baseline_multiplier,
        DROP COLUMN before_alarm_cell_temperature_above_average_c,
        DROP COLUMN before_alarm_cell_temperature_above_ambient_c,
        DROP COLUMN before_alarm_float_current_baseline_multiplier,
        DROP COLUMN before_alarm_charge_overcurrent_capacity_fraction,
        DROP COLUMN before_alarm_low_soc_pct,
        DROP COLUMN before_alarm_high_ambient_temperature_c,
        DROP COLUMN before_alarm_midpoint_imbalance_v,
        DROP COLUMN after_alarm_mode,
        DROP COLUMN after_alarm_low_cell_deviation_fraction,
        DROP COLUMN after_alarm_high_cell_deviation_fraction,
        DROP COLUMN after_alarm_battery_voltage_low_v,
        DROP COLUMN after_alarm_battery_voltage_high_v,
        DROP COLUMN after_alarm_resistance_baseline_multiplier,
        DROP COLUMN after_alarm_cell_temperature_above_average_c,
        DROP COLUMN after_alarm_cell_temperature_above_ambient_c,
        DROP COLUMN after_alarm_float_current_baseline_multiplier,
        DROP COLUMN after_alarm_charge_overcurrent_capacity_fraction,
        DROP COLUMN after_alarm_low_soc_pct,
        DROP COLUMN after_alarm_high_ambient_temperature_c,
        DROP COLUMN after_alarm_midpoint_imbalance_v;

    UPDATE bms.site SET installed_schema_version = 15, schema_applied_at = statement_timestamp() WHERE id = 1;
END;
$migration$;
COMMIT;
