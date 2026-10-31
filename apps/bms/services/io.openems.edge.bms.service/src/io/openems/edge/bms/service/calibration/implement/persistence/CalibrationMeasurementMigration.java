package io.openems.edge.bms.service.calibration.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.UUID;

import io.openems.edge.bms.service.calibration.model.CalibrationMeasurement;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.CurrentQuality;
import io.openems.edge.bms.service.discharge.model.DischargeCurrentDirection;
import io.openems.edge.bms.service.measurement.implement.persistence.MeasurementSampleStore;

/** Preserve sample business IDs while moving the observation into one canonical location. */
public final class CalibrationMeasurementMigration {
	private static final String[] TELEMETRY={"snapshot_generation","snapshot_sequence","measurement_time","raw_current_a","domain_current_a",
			"current_direction","mapping_version","current_measured_at","current_quality","string_voltage_v","midpoint_voltage_v","average_voltage_v",
			"ambient_temperature_c","average_cell_temperature_c","soc_pct","soc_method"};
	private CalibrationMeasurementMigration(){ }

	public static void migrate(Connection connection)throws SQLException{
		try(var sql=connection.createStatement()){
			sql.execute("ALTER TABLE bms.calibration_sample ADD COLUMN IF NOT EXISTS measurement_sample_id BIGINT REFERENCES bms.measurement_sample(id)");
			sql.execute("ALTER TABLE bms.calibration_sample ADD COLUMN IF NOT EXISTS string_id UUID,ADD COLUMN IF NOT EXISTS stage_attempt_number INTEGER NOT NULL DEFAULT 0");
			sql.execute("DROP TRIGGER IF EXISTS calibration_sample_append_only ON bms.calibration_sample");
			boolean legacy;
			try(var rows=sql.executeQuery("SELECT 1 FROM information_schema.columns WHERE table_schema='bms' AND table_name='calibration_sample' AND column_name='snapshot_generation'")){legacy=rows.next();}
			if(legacy) {
				try(var q=connection.prepareStatement("SELECT 1 FROM bms.calibration_sample sample JOIN bms.calibration_stage_settings settings ON settings.stage_id=sample.calibration_stage_id WHERE sample.calibration_process_id IS NULL AND settings.attempt_number>0 LIMIT 1");var row=q.executeQuery()) {if(row.next())throw new SQLException("Legacy stage-only sample attempts require explicit mapping before cutover","22023");}
				backfill(connection);
			}
			sql.execute("UPDATE bms.calibration_sample sample SET string_id=event.string_id FROM bms.calibration_event event WHERE sample.calibration_event_id=event.id AND sample.string_id IS NULL");
			sql.execute("ALTER TABLE bms.calibration_sample ALTER COLUMN string_id SET NOT NULL,ALTER COLUMN measurement_sample_id SET NOT NULL");
			sql.execute("CREATE UNIQUE INDEX IF NOT EXISTS calibration_sample_event_key ON bms.calibration_sample(id,calibration_event_id)");
			sql.execute("CREATE UNIQUE INDEX IF NOT EXISTS calibration_event_string_key ON bms.calibration_event(id,string_id)");
			sql.execute("""
				DO $$ BEGIN IF NOT EXISTS(SELECT 1 FROM pg_constraint WHERE conname='calibration_sample_canonical_owner' AND conrelid='bms.calibration_sample'::regclass) THEN
					ALTER TABLE bms.calibration_sample ADD CONSTRAINT calibration_sample_canonical_owner
					FOREIGN KEY(measurement_sample_id,string_id) REFERENCES bms.measurement_sample(id,string_id);
					ALTER TABLE bms.calibration_sample ADD CONSTRAINT calibration_sample_event_owner
					FOREIGN KEY(calibration_event_id,string_id) REFERENCES bms.calibration_event(id,string_id);
				END IF; END $$
				""");
			for(var column:TELEMETRY)sql.execute("ALTER TABLE bms.calibration_sample DROP COLUMN IF EXISTS "+column);
			if(legacy)sql.execute("UPDATE bms.calibration_sample sample SET stage_attempt_number=attempt.stage_attempt_number FROM bms.calibration_process_attempt attempt WHERE sample.calibration_process_id=attempt.calibration_process_id AND sample.process_attempt_number=attempt.attempt_number");
			sql.execute("DROP INDEX IF EXISTS bms.calibration_sample_observation_owner");
			sql.execute("CREATE UNIQUE INDEX calibration_sample_observation_owner ON bms.calibration_sample(calibration_event_id,calibration_stage_id,stage_attempt_number,COALESCE(calibration_process_id,0),COALESCE(process_attempt_number,-1),measurement_sample_id)");
			sql.execute("""
			 DO $$ BEGIN IF NOT EXISTS(SELECT 1 FROM pg_constraint WHERE conrelid='bms.calibration_sample'::regclass AND conname='calibration_sample_stage_attempt_owner') THEN
			  ALTER TABLE bms.calibration_sample ADD CONSTRAINT calibration_sample_stage_attempt_owner FOREIGN KEY(calibration_stage_id,stage_attempt_number) REFERENCES bms.calibration_stage_attempt(calibration_stage_id,attempt_number) DEFERRABLE INITIALLY DEFERRED;
			  ALTER TABLE bms.calibration_sample ADD CONSTRAINT calibration_sample_process_attempt_owner FOREIGN KEY(calibration_process_id,process_attempt_number,calibration_stage_id,stage_attempt_number) REFERENCES bms.calibration_process_attempt(calibration_process_id,attempt_number,calibration_stage_id,stage_attempt_number) DEFERRABLE INITIALLY DEFERRED;
			 END IF; END $$
			 """);
			sql.execute("""
				CREATE OR REPLACE VIEW bms.calibration_evidence_sample AS SELECT binding.*,
					m.source_generation AS snapshot_generation,m.source_sequence AS snapshot_sequence,m.measured_at AS measurement_time,
					m.raw_current_a,m.domain_current_a,m.current_direction,m.mapping_version,
					to_timestamp(m.current_measured_at_epoch_ms/1000.0) AS current_measured_at,m.current_quality,
					m.battery_voltage_v AS string_voltage_v,m.midpoint_voltage_v,m.average_cell_voltage_v AS average_voltage_v,
					m.ambient_temperature_c,m.average_cell_temperature_c,m.battery_soc_pct AS soc_pct,m.soc_method
				FROM bms.calibration_sample binding JOIN bms.measurement_sample m ON m.id=binding.measurement_sample_id
				""");
			sql.execute("""
				CREATE OR REPLACE VIEW bms.calibration_evidence_cell AS SELECT binding.id AS calibration_sample_id,
					cell.cell_index,cell.voltage_v,cell.temperature_c,cell.resistance_uohm::integer AS resistance_uohm,
					cell.soc_pct,cell.soc_method,cell.soh_pct,cell.soh_method,cell.quality_code AS quality,cell.availability_warning
				FROM bms.calibration_sample binding JOIN bms.measurement_cell_sample cell ON cell.sample_id=binding.measurement_sample_id
				""");
			sql.execute("DROP TABLE IF EXISTS bms.calibration_cell_sample");
			sql.execute("CREATE TRIGGER calibration_sample_append_only BEFORE UPDATE OR DELETE ON bms.calibration_sample FOR EACH ROW EXECUTE FUNCTION bms.reject_calibration_append_only_mutation()");
		}
	}

	private static void backfill(Connection connection)throws SQLException{
		try(var query=connection.prepareStatement("""
			SELECT sample.*,event.string_id AS owner_string_id,config.cell_count
			FROM bms.calibration_sample sample JOIN bms.calibration_event event ON event.id=sample.calibration_event_id
			JOIN bms.calibration_event_configuration config ON config.event_id=event.id ORDER BY event.string_id,sample.id
			""");var row=query.executeQuery()){
			while(row.next()){
				var cells=new LinkedHashMap<Integer,CalibrationMeasurement.Cell>();
				var typedCells=new java.util.ArrayList<io.openems.edge.bms.service.measurement.model.CanonicalMeasurement.Cell>();
				try(var cellQuery=connection.prepareStatement("SELECT * FROM bms.calibration_cell_sample WHERE calibration_sample_id=? ORDER BY cell_index")){
					cellQuery.setLong(1,row.getLong("id"));try(var cell=cellQuery.executeQuery()){
						while(cell.next()) {
							cells.put(cell.getInt("cell_index"),new CalibrationMeasurement.Cell(cell.getInt("cell_index"),
									number(cell,"voltage_v"),number(cell,"temperature_c"),cell.getObject("resistance_uohm",Integer.class),
									number(cell,"soc_pct"),number(cell,"soh_pct"),null,cell.getString("availability_warning")));
							typedCells.add(new io.openems.edge.bms.service.measurement.model.CanonicalMeasurement.Cell(cell.getInt("cell_index"),
									number(cell,"voltage_v"),number(cell,"resistance_uohm"),number(cell,"temperature_c"),number(cell,"soc_pct"),number(cell,"soh_pct"),null,
									cell.getString("quality"),cell.getString("availability_warning"),null,cell.getString("soc_method"),cell.getString("soh_method")));
						}
					}
				}
				var direction=row.getString("current_direction");
				if(direction==null)throw new SQLException("Unknown legacy calibration current mapping for sample "+row.getLong("id"),"22023");
				var currentQuality=row.getString("current_quality");
				var measurement=new CalibrationMeasurement(row.getObject("snapshot_generation",UUID.class),row.getLong("snapshot_sequence"),
						row.getTimestamp("measurement_time").toInstant().toEpochMilli(),row.getInt("cell_count"),number(row,"ambient_temperature_c"),number(row,"raw_current_a"),number(row,"domain_current_a"),
						row.getTimestamp("current_measured_at")==null?null:row.getTimestamp("current_measured_at").toInstant().toEpochMilli(),
						currentQuality==null?null:CurrentQuality.valueOf(currentQuality),null,DischargeCurrentDirection.valueOf(direction),row.getLong("mapping_version"),number(row,"soc_pct"),null,
						number(row,"string_voltage_v"),number(row,"midpoint_voltage_v"),number(row,"average_voltage_v"),number(row,"average_cell_temperature_c"),null,cells,null);
				var stringId=row.getObject("owner_string_id",UUID.class);
				var projected=CalibrationMeasurementAdapter.from(stringId,measurement,row.getString("quality"),true);
				var context=projected.context();
				var originalContext=new io.openems.edge.bms.service.measurement.model.CanonicalMeasurement.Context(context.configuredCellCount(),context.currentMeasuredAt(),context.currentQuality(),context.currentDirection(),context.mappingVersion(),context.qualityCode(),context.currentWarning(),context.stringWarning(),row.getString("soc_method"),null,context.rawCurrentA(),context.domainCurrentA(),context.stale());
				var canonical=MeasurementSampleStore.findOrInsert(connection,new io.openems.edge.bms.service.measurement.model.CanonicalMeasurement(
						stringId,projected.source(),originalContext,CalibrationMeasurementAdapter.values(measurement,typedCells,true),typedCells));
				try(var update=connection.prepareStatement("UPDATE bms.calibration_sample SET measurement_sample_id=?,string_id=? WHERE id=?")){
					update.setLong(1,canonical);update.setObject(2,stringId);update.setLong(3,row.getLong("id"));update.executeUpdate();
				}
			}
		}
	}
	private static Double number(java.sql.ResultSet row,String field)throws SQLException{var value=row.getObject(field);return value==null?null:((Number)value).doubleValue();}
}
