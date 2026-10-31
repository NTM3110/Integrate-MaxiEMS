package io.openems.edge.bms.service.calibration.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;

/** Curve ownership is process+attempt. Active selection remains explicit and retains its selection time. */
public final class CalibrationDischargeResultMigration {
	private CalibrationDischargeResultMigration(){ }

	public static void migrate(Connection connection)throws SQLException{
		try(var sql=connection.createStatement()){
			sql.execute("""
				CREATE TABLE IF NOT EXISTS bms.calibration_discharge_result (
					process_id BIGINT NOT NULL,attempt_number INTEGER NOT NULL CHECK(attempt_number>=0),
					calibration_event_id BIGINT NOT NULL,string_id UUID NOT NULL,calibration_stage_id BIGINT NOT NULL,
					result_schema_version INTEGER NOT NULL CHECK(result_schema_version>0),capacity_reference_ah NUMERIC NOT NULL CHECK(capacity_reference_ah>0),
					string_safe_usable_capacity_ah NUMERIC NOT NULL CHECK(string_safe_usable_capacity_ah>0),all_cells_endpoint_ah NUMERIC NOT NULL,
					cell_count INTEGER NOT NULL CHECK(cell_count>0),point_count INTEGER NOT NULL CHECK(point_count>=0),published_at TIMESTAMPTZ NOT NULL DEFAULT now(),
					PRIMARY KEY(process_id,attempt_number),UNIQUE(process_id,attempt_number,string_id,calibration_event_id),
					FOREIGN KEY(process_id,calibration_event_id,calibration_stage_id) REFERENCES bms.calibration_process(id,calibration_event_id,calibration_stage_id),
					FOREIGN KEY(process_id,attempt_number) REFERENCES bms.calibration_process_attempt(calibration_process_id,attempt_number),
					CHECK(all_cells_endpoint_ah>=string_safe_usable_capacity_ah))
				""");
			sql.execute("""
				CREATE TABLE IF NOT EXISTS bms.calibration_discharge_curve_point (
					process_id BIGINT NOT NULL,attempt_number INTEGER NOT NULL,cell_index INTEGER NOT NULL CHECK(cell_index>0),point_order INTEGER NOT NULL CHECK(point_order>=0),
					calibration_sample_id BIGINT NOT NULL REFERENCES bms.calibration_sample(id),milestone_percent NUMERIC NOT NULL,
					normalized_actual_dod_percent NUMERIC NOT NULL,discharged_ah NUMERIC NOT NULL,cell_voltage_v NUMERIC NOT NULL,
					cell_temperature_c NUMERIC,cell_resistance_uohm INTEGER,cell_soc_pct NUMERIC,cell_soh_pct NUMERIC,
					string_voltage_v NUMERIC,average_voltage_v NUMERIC,quality VARCHAR(32) NOT NULL,usable BOOLEAN NOT NULL,
					created_at TIMESTAMPTZ NOT NULL DEFAULT now(),PRIMARY KEY(process_id,attempt_number,cell_index,point_order),
					FOREIGN KEY(process_id,attempt_number) REFERENCES bms.calibration_discharge_result(process_id,attempt_number))
				""");
			sql.execute("""
				CREATE TABLE IF NOT EXISTS bms.calibration_active_baseline (
					string_id UUID PRIMARY KEY REFERENCES bms.bms_string(id),calibration_event_id BIGINT NOT NULL REFERENCES bms.calibration_event(id),
					process_id BIGINT NOT NULL,process_attempt_number INTEGER NOT NULL,activated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
					FOREIGN KEY(process_id,process_attempt_number,string_id,calibration_event_id)
						REFERENCES bms.calibration_discharge_result(process_id,attempt_number,string_id,calibration_event_id))
				""");
			boolean legacy;
			try(var row=sql.executeQuery("SELECT 1 FROM pg_tables WHERE schemaname='bms' AND tablename='calibration_curve_version'")){legacy=row.next();}
			if(legacy){
				sql.execute("""
					INSERT INTO bms.calibration_discharge_result(process_id,attempt_number,calibration_event_id,string_id,calibration_stage_id,result_schema_version,
					capacity_reference_ah,string_safe_usable_capacity_ah,all_cells_endpoint_ah,cell_count,point_count,published_at)
					SELECT calibration_process_id,process_attempt_number,calibration_event_id,string_id,calibration_stage_id,curve_schema_version,
					capacity_reference_ah,string_safe_usable_capacity_ah,all_cells_endpoint_ah,cell_count,point_count,published_at FROM bms.calibration_curve_version
					ON CONFLICT DO NOTHING
					""");
				sql.execute("""
					INSERT INTO bms.calibration_discharge_curve_point(process_id,attempt_number,cell_index,point_order,calibration_sample_id,milestone_percent,
					normalized_actual_dod_percent,discharged_ah,cell_voltage_v,cell_temperature_c,cell_resistance_uohm,cell_soc_pct,cell_soh_pct,string_voltage_v,average_voltage_v,quality,usable,created_at)
					SELECT result.calibration_process_id,result.process_attempt_number,point.cell_index,point.point_order,point.calibration_sample_id,point.milestone_percent,
					point.normalized_actual_dod_percent,point.discharged_ah,point.cell_voltage_v,point.cell_temperature_c,point.cell_resistance_uohm,point.cell_soc_pct,point.cell_soh_pct,
					point.string_voltage_v,point.average_voltage_v,point.quality,point.usable,point.created_at FROM bms.calibration_curve_point point
					JOIN bms.calibration_curve_version result ON result.id=point.curve_version_id ON CONFLICT DO NOTHING
					""");
				sql.execute("""
					DO $$ BEGIN
					IF EXISTS(SELECT calibration_process_id,process_attempt_number,calibration_event_id,string_id,calibration_stage_id,curve_schema_version,
					 capacity_reference_ah,string_safe_usable_capacity_ah,all_cells_endpoint_ah,cell_count,point_count,published_at FROM bms.calibration_curve_version
					 EXCEPT SELECT process_id,attempt_number,calibration_event_id,string_id,calibration_stage_id,result_schema_version,
					 capacity_reference_ah,string_safe_usable_capacity_ah,all_cells_endpoint_ah,cell_count,point_count,published_at FROM bms.calibration_discharge_result) THEN
					 RAISE EXCEPTION 'conflicting discharge result migration' USING ERRCODE='22023'; END IF;
					IF EXISTS(SELECT result.calibration_process_id,result.process_attempt_number,point.cell_index,point.point_order,point.calibration_sample_id,point.milestone_percent,
					 point.normalized_actual_dod_percent,point.discharged_ah,point.cell_voltage_v,point.cell_temperature_c,point.cell_resistance_uohm,point.cell_soc_pct,point.cell_soh_pct,
					 point.string_voltage_v,point.average_voltage_v,point.quality,point.usable,point.created_at FROM bms.calibration_curve_point point
					 JOIN bms.calibration_curve_version result ON result.id=point.curve_version_id
					 EXCEPT SELECT process_id,attempt_number,cell_index,point_order,calibration_sample_id,milestone_percent,normalized_actual_dod_percent,discharged_ah,
					 cell_voltage_v,cell_temperature_c,cell_resistance_uohm,cell_soc_pct,cell_soh_pct,string_voltage_v,average_voltage_v,quality,usable,created_at FROM bms.calibration_discharge_curve_point) THEN
					 RAISE EXCEPTION 'conflicting discharge curve-point migration' USING ERRCODE='22023'; END IF;
					END $$
					""");
				sql.execute("ALTER TABLE bms.calibration_active_baseline ADD COLUMN IF NOT EXISTS process_id BIGINT,ADD COLUMN IF NOT EXISTS process_attempt_number INTEGER");
				sql.execute("""
					UPDATE bms.calibration_active_baseline active SET process_id=result.calibration_process_id,process_attempt_number=result.process_attempt_number
					FROM bms.calibration_curve_version result WHERE result.id=active.curve_version_id AND result.string_id=active.string_id
					AND result.calibration_event_id=active.calibration_event_id AND active.process_id IS NULL
					""");
				sql.execute("ALTER TABLE bms.calibration_active_baseline ALTER COLUMN process_id SET NOT NULL,ALTER COLUMN process_attempt_number SET NOT NULL");
				sql.execute("ALTER TABLE bms.calibration_active_baseline DROP COLUMN curve_version_id");
				sql.execute("ALTER TABLE bms.calibration_active_baseline ADD CONSTRAINT active_baseline_business_result FOREIGN KEY(process_id,process_attempt_number,string_id,calibration_event_id) REFERENCES bms.calibration_discharge_result(process_id,attempt_number,string_id,calibration_event_id)");
				sql.execute("DROP TABLE bms.calibration_curve_point");sql.execute("DROP TABLE bms.calibration_curve_version");
			}
			sql.execute("CREATE INDEX IF NOT EXISTS calibration_discharge_curve_sample_idx ON bms.calibration_discharge_curve_point(calibration_sample_id)");
			for(var table:java.util.List.of("calibration_discharge_result","calibration_discharge_curve_point")){
				sql.execute("DROP TRIGGER IF EXISTS "+table+"_append_only ON bms."+table);
				sql.execute("CREATE TRIGGER "+table+"_append_only BEFORE UPDATE OR DELETE ON bms."+table+" FOR EACH ROW EXECUTE FUNCTION bms.reject_calibration_append_only_mutation()");
			}
			sql.execute("""
				CREATE OR REPLACE FUNCTION bms.check_calibration_curve_point_owner() RETURNS trigger LANGUAGE plpgsql AS $$
				BEGIN
					IF NOT EXISTS(SELECT 1 FROM bms.calibration_sample sample JOIN bms.calibration_discharge_result result
					 ON result.process_id=NEW.process_id AND result.attempt_number=NEW.attempt_number
					 WHERE sample.id=NEW.calibration_sample_id AND sample.calibration_process_id=result.process_id
					 AND sample.process_attempt_number=result.attempt_number AND sample.calibration_event_id=result.calibration_event_id
					 AND sample.calibration_stage_id=result.calibration_stage_id) THEN
					 RAISE EXCEPTION 'curve point sample has another process attempt owner' USING ERRCODE='23514'; END IF;
					RETURN NEW;
				END $$
				""");
			sql.execute("DROP TRIGGER IF EXISTS calibration_curve_point_owner ON bms.calibration_discharge_curve_point");
			sql.execute("CREATE TRIGGER calibration_curve_point_owner BEFORE INSERT ON bms.calibration_discharge_curve_point FOR EACH ROW EXECUTE FUNCTION bms.check_calibration_curve_point_owner()");
			sql.execute("""
				CREATE OR REPLACE FUNCTION bms.check_calibration_curve_count() RETURNS trigger LANGUAGE plpgsql AS $$
				DECLARE owner_process BIGINT; owner_attempt INTEGER; expected_count INTEGER; actual_count INTEGER;
				BEGIN
					owner_process:=NEW.process_id;owner_attempt:=NEW.attempt_number;
					SELECT point_count INTO expected_count FROM bms.calibration_discharge_result WHERE process_id=owner_process AND attempt_number=owner_attempt;
					IF NOT FOUND THEN RETURN NULL; END IF;
					SELECT count(*) INTO actual_count FROM bms.calibration_discharge_curve_point WHERE process_id=owner_process AND attempt_number=owner_attempt;
					IF actual_count<>expected_count THEN RAISE EXCEPTION 'published curve point count is immutable' USING ERRCODE='23514'; END IF;RETURN NULL;
				END $$
				""");
			for(var table:java.util.List.of("calibration_discharge_result","calibration_discharge_curve_point")) {
				sql.execute("DROP TRIGGER IF EXISTS "+table+"_point_count ON bms."+table);
				sql.execute("CREATE CONSTRAINT TRIGGER "+table+"_point_count AFTER INSERT ON bms."+table+" DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION bms.check_calibration_curve_count()");
			}

		}
	}
}
