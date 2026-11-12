package io.openems.edge.bms.service.calibration.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.openems.edge.bms.service.calibration.implement.persistence.CalibrationTypedFields.Field;
import io.openems.edge.bms.service.calibration.implement.persistence.CalibrationTypedFields.Kind;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.SampleWrite;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.WorkerEvent;

/** Latest typed state only; runtime overwrite never creates a measurement history. */
public final class CalibrationRuntimeRepository {
	private static final Gson GSON=new GsonBuilder().serializeNulls().create();
	private static final Field[] CHARGE={
		new Field("maxChargeCurrentA","max_charge_current_a",Kind.NUMERIC),
		new Field("startedAt","started_at",Kind.EPOCH),
		new Field("durationMillis","duration_millis",Kind.BIGINT),
		new Field("snapshotGeneration","snapshot_generation",Kind.UUID),
		new Field("snapshotSequence","snapshot_sequence",Kind.BIGINT),
		new Field("lastMeasurementTime","last_measurement_time",Kind.EPOCH)
	};
	private static final Field[] FLOAT={
		new Field("maxFloatCurrentA","max_float_current_a",Kind.NUMERIC),
		new Field("result","result",Kind.TEXT),
		new Field("sampleCount","sample_count",Kind.INTEGER),
		new Field("invalidWindow","invalid_window",Kind.BOOLEAN),
		new Field("stableSinceMillis","stable_since_millis",Kind.EPOCH),
		new Field("stableDurationMillis","stable_duration_millis",Kind.BIGINT),
		new Field("snapshotGeneration","snapshot_generation",Kind.UUID),
		new Field("snapshotSequence","snapshot_sequence",Kind.BIGINT),
		new Field("lastMeasurementTime","last_measurement_time",Kind.EPOCH)
	};
	private static final Field[] COOLDOWN={
		new Field("ambientTemperatureC","ambient_temperature_c",Kind.NUMERIC),
		new Field("maxCellTemperatureC","max_cell_temperature_c",Kind.NUMERIC),
		new Field("temperatureDeltaC","temperature_delta_c",Kind.NUMERIC),
		new Field("snapshotGeneration","snapshot_generation",Kind.UUID),
		new Field("snapshotSequence","snapshot_sequence",Kind.BIGINT),
		new Field("lastMeasurementTime","last_measurement_time",Kind.EPOCH)
	};
	private static final Field[] INSPECTION={
		new Field("stringVoltageV","string_voltage_v",Kind.NUMERIC),
		new Field("stringSocPct","string_soc_pct",Kind.NUMERIC),
		new Field("resistanceEstimatedStringSohPct","resistance_estimated_string_soh_pct",Kind.NUMERIC),
		new Field("maxFloatCurrentA","max_float_current_a",Kind.NUMERIC),
		new Field("floatCurrentResult","float_current_result",Kind.TEXT),
		new Field("invalidFloatWindow","invalid_float_window",Kind.BOOLEAN),
		new Field("snapshotGeneration","snapshot_generation",Kind.UUID),
		new Field("snapshotSequence","snapshot_sequence",Kind.BIGINT),
		new Field("lastMeasurementTime","last_measurement_time",Kind.EPOCH),
		new Field("midpointVoltageV","midpoint_voltage_v",Kind.NUMERIC),
		new Field("floatCurrentA","float_current_a",Kind.NUMERIC),
		new Field("floatCurrentPass","float_current_pass",Kind.BOOLEAN),
		new Field("previousMonthlyFloatCurrentA","previous_monthly_float_current_a",Kind.NUMERIC),
		new Field("previousMonthlyMeasuredAt","previous_monthly_measured_at",Kind.EPOCH),
		new Field("relativeDeviationPercent","relative_deviation_percent",Kind.NUMERIC),
		new Field("comparisonResult","comparison_result",Kind.TEXT),
		new Field("ambientTemperatureC","ambient_temperature_c",Kind.NUMERIC),
		new Field("ambientTemperaturePass","ambient_temperature_pass",Kind.BOOLEAN)
	};
	private static final Field[] VOC={
		new Field("vocCurrentDeadbandA","voc_current_deadband_a",Kind.NUMERIC),
		new Field("currentMagnitudeA","current_magnitude_a",Kind.NUMERIC),
		new Field("stringVoltageV","string_voltage_v",Kind.NUMERIC),
		new Field("validCellCount","valid_cell_count",Kind.INTEGER),
		new Field("snapshotGeneration","snapshot_generation",Kind.UUID),
		new Field("snapshotSequence","snapshot_sequence",Kind.BIGINT),
		new Field("lastMeasurementTime","last_measurement_time",Kind.EPOCH)
	};
	private static final Field[] DISCHARGE={
		new Field("snapshotGeneration","snapshot_generation",Kind.UUID),
		new Field("snapshotSequence","snapshot_sequence",Kind.BIGINT),
		new Field("lastCapturedAt","last_captured_at",Kind.EPOCH),
		new Field("lastCurrentMeasuredAt","last_current_measured_at",Kind.EPOCH),
		new Field("lastDomainCurrentA","last_domain_current_a",Kind.NUMERIC),
		new Field("lastDeltaAh","last_delta_ah",Kind.NUMERIC),
		new Field("rawUsedAh","raw_used_ah",Kind.NUMERIC),
		new Field("dodPercent","dod_percent",Kind.NUMERIC),
		new Field("lastDodMilestonePercent","last_dod_milestone_percent",Kind.INTEGER),
		new Field("temperatureSum","temperature_sum",Kind.NUMERIC),
		new Field("temperatureSampleCount","temperature_sample_count",Kind.INTEGER),
		new Field("safetyState","safety_state",Kind.TEXT),
		new Field("frozenUsedAh","frozen_used_ah",Kind.NUMERIC),
		new Field("consecutiveWrongCurrentDirectionSamples","consecutive_wrong_current_direction_samples",Kind.INTEGER)
	};
	private static final Field[] MEASUREMENT={
		new Field("snapshotGeneration","snapshot_generation",Kind.UUID),
		new Field("snapshotSequence","snapshot_sequence",Kind.BIGINT),
		new Field("capturedAt","captured_at",Kind.EPOCH),
		new Field("configuredCellCount","configured_cell_count",Kind.INTEGER),
		new Field("ambientTemperatureC","ambient_temperature_c",Kind.NUMERIC),
		new Field("rawCurrentA","raw_current_a",Kind.NUMERIC),
		new Field("domainCurrentA","domain_current_a",Kind.NUMERIC),
		new Field("currentMeasuredAt","current_measured_at",Kind.EPOCH),
		new Field("currentQuality","current_quality",Kind.TEXT),
		new Field("currentWarning","current_warning",Kind.TEXT),
		new Field("currentDirection","current_direction",Kind.TEXT),
		new Field("mappingVersion","mapping_version",Kind.BIGINT),
		new Field("stringSocPct","string_soc_pct",Kind.NUMERIC),
		new Field("stringSohPct","string_soh_pct",Kind.NUMERIC),
		new Field("stringVoltageV","string_voltage_v",Kind.NUMERIC),
		new Field("midpointVoltageV","midpoint_voltage_v",Kind.NUMERIC),
		new Field("averageVoltageV","average_voltage_v",Kind.NUMERIC),
		new Field("averageTemperatureC","average_temperature_c",Kind.NUMERIC),
		new Field("averageResistanceUohm","average_resistance_uohm",Kind.NUMERIC),
		new Field("stringWarning","string_warning",Kind.TEXT),
		new Field("socMethod","soc_method",Kind.TEXT),new Field("sohMethod","soh_method",Kind.TEXT),
		new Field("configVersionId","config_version_id",Kind.BIGINT)
	};
	private static final Field[] TARGETS={
		new Field("averageCellTemperatureC","average_cell_temperature_c",Kind.NUMERIC),
		new Field("floatCellVoltageV","float_cell_voltage_v",Kind.NUMERIC),
		new Field("floatStringVoltageV","float_string_voltage_v",Kind.NUMERIC),
		new Field("boostCellVoltageV","boost_cell_voltage_v",Kind.NUMERIC),
		new Field("boostStringVoltageV","boost_string_voltage_v",Kind.NUMERIC)
	};
	private static final Field[] ENDPOINT={
		new Field("type","type",Kind.TEXT),
		new Field("cellId","cell_id",Kind.INTEGER),
		new Field("cellVoltageV","cell_voltage_v",Kind.NUMERIC),
		new Field("snapshotGeneration","snapshot_generation",Kind.UUID),
		new Field("snapshotSequence","snapshot_sequence",Kind.BIGINT),
		new Field("measurementTime","measurement_time",Kind.EPOCH),
		new Field("rawUsedAh","raw_used_ah",Kind.NUMERIC),
		new Field("representativeTemperatureC","representative_temperature_c",Kind.NUMERIC),
		new Field("kcFactor","kc_factor",Kind.NUMERIC),
		new Field("correctedAh","corrected_ah",Kind.NUMERIC),
		new Field("resultMethod","result_method",Kind.TEXT),
		new Field("capacitySohPercent","capacity_soh_percent",Kind.NUMERIC)
	};
	private static final Field[] CELL_STATE={
		new Field("lastVoltageV","last_voltage_v",Kind.NUMERIC),
		new Field("lastRawUsedAh","last_raw_used_ah",Kind.NUMERIC),
		new Field("cutoffReached","cutoff_reached",Kind.BOOLEAN),
		new Field("cutoffVoltageV","cutoff_voltage_v",Kind.NUMERIC),
		new Field("cellUsableCapacityAh","cell_usable_capacity_ah",Kind.NUMERIC)
	};
	private CalibrationRuntimeRepository() { }

	private static Field[] fields(String kind) throws SQLException {
		return switch(kind) { case "CHARGE" -> CHARGE;case "FLOAT" -> FLOAT;case "COOLDOWN" -> COOLDOWN;
		case "INSPECTION" -> INSPECTION;case "VOC" -> VOC;case "DISCHARGE" -> DISCHARGE;
		default -> throw new SQLException("Unknown calibration monitor kind","22023"); };
	}

	public static String monitorKind(String stage,String process) throws SQLException {
		if ("FLOAT_SETTLEMENT_TO_VFLOAT".equals(process) || "RECOVERY_FLOAT_STABILIZATION".equals(process)) return "FLOAT";
		return switch(stage) {
		case "INITIAL_CHARGE","RECHARGE" -> "CHARGE";case "PRE_DISCHARGE_FLOAT" -> "COOLDOWN";
		case "POST_RECHARGE_FLOAT" -> "FLOAT";case "BASELINE_CAPTURE" -> "VOC";
		case "DISCHARGE" -> "DISCHARGE";case "PREREQUISITES","MONTHLY_INSPECTION","SIX_MONTH_INSPECTION" -> "INSPECTION";
		default -> throw new SQLException("Stage has no automatic monitor","22023"); };
	}

	public static void createSchema(Connection connection) throws SQLException {
		try(var sql=connection.createStatement()) {
			sql.execute("""
				CREATE TABLE IF NOT EXISTS bms.calibration_stage_attempt (
					calibration_stage_id BIGINT NOT NULL,attempt_number INTEGER NOT NULL CHECK(attempt_number>=0),
					calibration_event_id BIGINT NOT NULL,PRIMARY KEY(calibration_stage_id,attempt_number),
					UNIQUE(calibration_stage_id,attempt_number,calibration_event_id),
					FOREIGN KEY(calibration_stage_id,calibration_event_id) REFERENCES bms.calibration_stage(id,calibration_event_id))
				""");
			sql.execute("""
				CREATE TABLE IF NOT EXISTS bms.calibration_process_attempt (
					calibration_process_id BIGINT NOT NULL,attempt_number INTEGER NOT NULL CHECK(attempt_number>=0),
					calibration_stage_id BIGINT NOT NULL,stage_attempt_number INTEGER NOT NULL,
					calibration_event_id BIGINT NOT NULL,PRIMARY KEY(calibration_process_id,attempt_number),
					UNIQUE(calibration_process_id,attempt_number,calibration_stage_id,stage_attempt_number),
					FOREIGN KEY(calibration_stage_id,stage_attempt_number,calibration_event_id)
						REFERENCES bms.calibration_stage_attempt(calibration_stage_id,attempt_number,calibration_event_id),
					FOREIGN KEY(calibration_process_id,calibration_event_id,calibration_stage_id)
						REFERENCES bms.calibration_process(id,calibration_event_id,calibration_stage_id))
				""");
			sql.execute("""
				CREATE TABLE IF NOT EXISTS bms.calibration_runtime (
					id BIGSERIAL PRIMARY KEY,calibration_stage_id BIGINT NOT NULL,stage_attempt_number INTEGER NOT NULL,
					calibration_process_id BIGINT,attempt_number INTEGER,
					monitor_kind VARCHAR(24) NOT NULL CHECK(monitor_kind IN ('CHARGE','FLOAT','COOLDOWN','INSPECTION','VOC','DISCHARGE')),
					snapshot_generation UUID,snapshot_sequence BIGINT CHECK(snapshot_sequence>=0),last_captured_at TIMESTAMPTZ,
					last_current_measured_at TIMESTAMPTZ,last_domain_current_a NUMERIC,last_periodic_persisted_at TIMESTAMPTZ,next_10ah_milestone NUMERIC NOT NULL DEFAULT 10 CHECK(next_10ah_milestone>0),
					quality_code VARCHAR(32),current_direction VARCHAR(16),recommendation VARCHAR(32),
					checkpoint_present BOOLEAN NOT NULL DEFAULT false,measurement_present BOOLEAN NOT NULL DEFAULT false,
					created_at TIMESTAMPTZ NOT NULL DEFAULT now(),updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
					UNIQUE NULLS NOT DISTINCT(calibration_stage_id,stage_attempt_number,calibration_process_id,attempt_number),
					CHECK((calibration_process_id IS NULL)=(attempt_number IS NULL)),
					FOREIGN KEY(calibration_stage_id,stage_attempt_number)
						REFERENCES bms.calibration_stage_attempt(calibration_stage_id,attempt_number),
					FOREIGN KEY(calibration_process_id,attempt_number,calibration_stage_id,stage_attempt_number)
						REFERENCES bms.calibration_process_attempt(calibration_process_id,attempt_number,calibration_stage_id,stage_attempt_number))
				""");
			sql.execute("ALTER TABLE bms.calibration_runtime ADD COLUMN IF NOT EXISTS next_10ah_milestone NUMERIC NOT NULL DEFAULT 10 CHECK(next_10ah_milestone>0)");
			suspendRuntimeGuards(connection);
			installConsolidatedCheckpointColumns(connection);
			for(var kind:List.of("CHARGE","FLOAT","COOLDOWN","INSPECTION","VOC","DISCHARGE")) {
				var columns=storedFields(kind);
				var table="DISCHARGE".equals(kind)?"calibration_discharge_checkpoint":"calibration_runtime";
				var key="DISCHARGE".equals(kind)?"runtime_id":"id";
				sql.execute("CREATE OR REPLACE FUNCTION bms.calibration_"+kind.toLowerCase()+"_checkpoint_json(owner_runtime_id BIGINT) RETURNS jsonb LANGUAGE sql STABLE AS $$ SELECT "+CalibrationTypedFields.projection(columns,"c")+" FROM bms."+table+" c WHERE c."+key+"=owner_runtime_id $$");
			}
			sql.execute("CREATE TABLE IF NOT EXISTS bms.calibration_runtime_measurement(runtime_id BIGINT PRIMARY KEY REFERENCES bms.calibration_runtime(id) ON DELETE CASCADE,"+CalibrationTypedFields.definitions(MEASUREMENT)+")");
			sql.execute("ALTER TABLE bms.calibration_runtime_measurement ADD COLUMN IF NOT EXISTS soc_method TEXT,ADD COLUMN IF NOT EXISTS soh_method TEXT");
			sql.execute("ALTER TABLE bms.calibration_runtime_measurement ADD COLUMN IF NOT EXISTS config_version_id BIGINT");
			sql.execute("CREATE OR REPLACE FUNCTION bms.calibration_runtime_measurement_json(owner_runtime_id BIGINT) RETURNS jsonb LANGUAGE sql STABLE AS $$ SELECT "+CalibrationTypedFields.projection(MEASUREMENT,"c")+" FROM bms.calibration_runtime_measurement c WHERE c.runtime_id=owner_runtime_id $$");
			sql.execute("CREATE OR REPLACE FUNCTION bms.calibration_runtime_targets_json(owner_runtime_id BIGINT) RETURNS jsonb LANGUAGE sql STABLE AS $$ SELECT "+CalibrationTypedFields.projection(prefixed(TARGETS,"target_"),"c")+" FROM bms.calibration_runtime c WHERE c.id=owner_runtime_id AND c.targets_present $$");
			sql.execute("CREATE OR REPLACE FUNCTION bms.calibration_runtime_endpoint_json(owner_runtime_id BIGINT) RETURNS jsonb LANGUAGE sql STABLE AS $$ SELECT "+CalibrationTypedFields.projection(prefixed(ENDPOINT,"endpoint_"),"c")+" FROM bms.calibration_discharge_checkpoint c WHERE c.runtime_id=owner_runtime_id AND c.endpoint_present $$");
			sql.execute("""
				CREATE TABLE IF NOT EXISTS bms.calibration_runtime_cell (
					runtime_id BIGINT NOT NULL REFERENCES bms.calibration_runtime(id) ON DELETE CASCADE,
					cell_index INTEGER NOT NULL CHECK(cell_index>0),cell_id INTEGER NOT NULL CHECK(cell_id=cell_index),
					voltage_v NUMERIC,temperature_c NUMERIC,internal_resistance_uohm INTEGER,
					soc_pct NUMERIC,soh_pct NUMERIC,ir NUMERIC,availability_warning TEXT,soc_method TEXT,soh_method TEXT,measured_at_epoch_ms BIGINT,quality_code TEXT,PRIMARY KEY(runtime_id,cell_index))
				""");
			sql.execute("ALTER TABLE bms.calibration_runtime_measurement ADD COLUMN IF NOT EXISTS soc_method TEXT,ADD COLUMN IF NOT EXISTS soh_method TEXT");
			sql.execute("ALTER TABLE bms.calibration_runtime_cell ADD COLUMN IF NOT EXISTS soc_method TEXT,ADD COLUMN IF NOT EXISTS soh_method TEXT,ADD COLUMN IF NOT EXISTS measured_at_epoch_ms BIGINT,ADD COLUMN IF NOT EXISTS quality_code TEXT");

			sql.execute("CREATE TABLE IF NOT EXISTS bms.calibration_discharge_cell_state(runtime_id BIGINT NOT NULL REFERENCES bms.calibration_runtime(id) ON DELETE CASCADE,cell_index INTEGER NOT NULL CHECK(cell_index>0),"+CalibrationTypedFields.definitions(CELL_STATE)+",PRIMARY KEY(runtime_id,cell_index))");
			sql.execute("""
				CREATE TABLE IF NOT EXISTS bms.calibration_discharge_safety_trigger (
					runtime_id BIGINT NOT NULL REFERENCES bms.calibration_runtime(id) ON DELETE CASCADE,
					ordinal INTEGER NOT NULL CHECK(ordinal>=0),cell_index INTEGER NOT NULL CHECK(cell_index>0),
					voltage_v NUMERIC NOT NULL,PRIMARY KEY(runtime_id,ordinal))
				""");
			sql.execute("""
				CREATE OR REPLACE FUNCTION bms.calibration_checkpoint_json(owner_runtime_id BIGINT) RETURNS jsonb LANGUAGE plpgsql STABLE AS $$
				DECLARE discriminator TEXT; answer jsonb; BEGIN
					SELECT monitor_kind INTO discriminator FROM bms.calibration_runtime WHERE id=owner_runtime_id AND checkpoint_present;
					IF discriminator IS NULL THEN RETURN NULL; END IF;
					EXECUTE format('SELECT bms.calibration_%s_checkpoint_json($1)',lower(discriminator)) INTO answer USING owner_runtime_id;
					IF discriminator IN ('CHARGE','FLOAT','INSPECTION') THEN answer:=answer||jsonb_build_object('targets',bms.calibration_runtime_targets_json(owner_runtime_id)); END IF;
					IF discriminator='DISCHARGE' THEN
						answer:=answer||jsonb_build_object('endpoint',bms.calibration_runtime_endpoint_json(owner_runtime_id),
						'perCellState',COALESCE((SELECT jsonb_object_agg(cell.cell_index::text,jsonb_build_object(
							'lastVoltageV',cell.last_voltage_v,'lastRawUsedAh',cell.last_raw_used_ah,'cutoffReached',cell.cutoff_reached,
							'cutoffVoltageV',cell.cutoff_voltage_v,'cellUsableCapacityAh',cell.cell_usable_capacity_ah))
							FROM bms.calibration_discharge_cell_state cell WHERE runtime_id=owner_runtime_id),'{}'::jsonb),
						'safetyTriggers',COALESCE((SELECT jsonb_agg(jsonb_build_object('cellIndex',cell_index,'voltageV',voltage_v) ORDER BY ordinal)
							FROM bms.calibration_discharge_safety_trigger WHERE runtime_id=owner_runtime_id),'[]'::jsonb),
						'newCutoffEndpoints','[]'::jsonb,'newSafetyTriggers','[]'::jsonb);
					END IF;
					RETURN answer;
				END $$
				""");
			sql.execute("""
				CREATE OR REPLACE FUNCTION bms.calibration_measurement_json(owner_runtime_id BIGINT) RETURNS jsonb LANGUAGE sql STABLE AS $$
				SELECT bms.calibration_runtime_measurement_json(owner_runtime_id)||jsonb_build_object('cells',COALESCE((
					SELECT jsonb_object_agg(cell_index::text,jsonb_build_object('cellId',cell_id,'voltageV',voltage_v,
					'temperatureC',temperature_c,'internalResistanceUohm',internal_resistance_uohm,'socPct',soc_pct,
					'sohPct',soh_pct,'ir',ir,'availabilityWarning',availability_warning,'socMethod',soc_method,'sohMethod',soh_method,'measuredAt',measured_at_epoch_ms,'quality',quality_code))
					FROM bms.calibration_runtime_cell WHERE runtime_id=owner_runtime_id),'{}'::jsonb)) $$
				""");
		}
	}


	private static void suspendRuntimeGuards(Connection connection)throws SQLException {
		try(var query=connection.prepareStatement("SELECT c.relname,t.tgname FROM pg_trigger t JOIN pg_class c ON c.oid=t.tgrelid JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='bms' AND NOT t.tgisinternal AND t.tgname IN (c.relname||'_typed_guard',c.relname||'_subtype','discharge_runtime_owner') AND c.relname IN ('calibration_runtime','calibration_discharge_checkpoint','calibration_runtime_cell','calibration_runtime_measurement')");var rows=query.executeQuery();var sql=connection.createStatement()) {
			while(rows.next())sql.execute("ALTER TABLE bms."+rows.getString(1)+" DISABLE TRIGGER "+rows.getString(2));
		}
	}

	private static Field[] prefixed(Field[] fields,String prefix) {
		return java.util.Arrays.stream(fields).map(field->new Field(field.name(),prefix+field.column(),field.kind())).toArray(Field[]::new);
	}

	private static Field[] storedFields(String kind)throws SQLException {
		if("DISCHARGE".equals(kind))return DISCHARGE;
		return java.util.Arrays.stream(fields(kind)).map(field->new Field(field.name(),
				Set.of("snapshotGeneration","snapshotSequence","lastMeasurementTime").contains(field.name())
						?"checkpoint_"+field.column():kind.toLowerCase()+"_"+field.column(),field.kind())).toArray(Field[]::new);
	}

	/** Upgrade typed schema 13 without changing monitor checkpoints or selected evidence. */
	private static void installConsolidatedCheckpointColumns(Connection connection)throws SQLException {
		try(var sql=connection.createStatement()) {
			sql.execute("CREATE TABLE IF NOT EXISTS bms.calibration_discharge_checkpoint(runtime_id BIGINT PRIMARY KEY REFERENCES bms.calibration_runtime(id) ON DELETE CASCADE,"+CalibrationTypedFields.definitions(DISCHARGE)+")");
			for(var kind:List.of("CHARGE","FLOAT","COOLDOWN","INSPECTION","VOC")) {
				for(var field:storedFields(kind))sql.execute("ALTER TABLE bms.calibration_runtime ADD COLUMN IF NOT EXISTS "+field.definition());
				String old="calibration_"+kind.toLowerCase()+"_checkpoint";
				if(tableExists(connection,old)) {
					try(var invalid=sql.executeQuery("SELECT 1 FROM bms."+old+" c JOIN bms.calibration_runtime r ON r.id=c.runtime_id WHERE r.monitor_kind<>'"+kind+"' LIMIT 1")) {
						if(invalid.next())throw new SQLException("Checkpoint monitor ownership mismatch: "+old,"22023");
					}
					copyColumns(connection,old,"calibration_runtime","id",fields(kind),storedFields(kind));
				}
			}
			for(var field:prefixed(TARGETS,"target_"))sql.execute("ALTER TABLE bms.calibration_runtime ADD COLUMN IF NOT EXISTS "+field.definition());
			sql.execute("ALTER TABLE bms.calibration_runtime ADD COLUMN IF NOT EXISTS targets_present BOOLEAN NOT NULL DEFAULT false");
			if(tableExists(connection,"calibration_runtime_targets")) {
				copyColumns(connection,"calibration_runtime_targets","calibration_runtime","id",TARGETS,prefixed(TARGETS,"target_"));
				sql.execute("UPDATE bms.calibration_runtime SET targets_present=true WHERE id IN(SELECT runtime_id FROM bms.calibration_runtime_targets)");
			}
			for(var field:prefixed(ENDPOINT,"endpoint_"))sql.execute("ALTER TABLE bms.calibration_discharge_checkpoint ADD COLUMN IF NOT EXISTS "+field.definition());
			sql.execute("ALTER TABLE bms.calibration_discharge_checkpoint ADD COLUMN IF NOT EXISTS endpoint_present BOOLEAN NOT NULL DEFAULT false");
			if(tableExists(connection,"calibration_runtime_endpoint")) {
				try(var invalid=sql.executeQuery("SELECT 1 FROM bms.calibration_runtime_endpoint e LEFT JOIN bms.calibration_discharge_checkpoint d ON d.runtime_id=e.runtime_id WHERE d.runtime_id IS NULL LIMIT 1")) {
					if(invalid.next())throw new SQLException("Endpoint without discharge checkpoint","22023");
				}
				copyColumns(connection,"calibration_runtime_endpoint","calibration_discharge_checkpoint","runtime_id",ENDPOINT,prefixed(ENDPOINT,"endpoint_"));
				sql.execute("UPDATE bms.calibration_discharge_checkpoint SET endpoint_present=true WHERE runtime_id IN(SELECT runtime_id FROM bms.calibration_runtime_endpoint)");
			}
		}
	}

	private static boolean tableExists(Connection connection,String table)throws SQLException {
		try(var query=connection.prepareStatement("SELECT to_regclass(?)")) {
			query.setString(1,"bms."+table);try(var row=query.executeQuery()){row.next();return row.getString(1)!=null;}
		}
	}

	private static void copyColumns(Connection connection,String old,String target,String key,Field[] before,Field[] after)throws SQLException {
		var known=java.util.Arrays.stream(before).map(Field::column).collect(java.util.stream.Collectors.toSet());known.add("runtime_id");
		try(var query=connection.prepareStatement("SELECT column_name FROM information_schema.columns WHERE table_schema='bms' AND table_name=?")) {
			query.setString(1,old);try(var columns=query.executeQuery()) {
				while(columns.next())if(!known.contains(columns.getString(1)))throw new SQLException("Unmapped legacy runtime column: "+old+"."+columns.getString(1),"22023");
			}
		}
		var assignments=new java.util.ArrayList<String>();var differences=new java.util.ArrayList<String>();
		for(int i=0;i<before.length;i++) {
			assignments.add(after[i].column()+"=c."+before[i].column());
			differences.add("r."+after[i].column()+" IS DISTINCT FROM c."+before[i].column());
		}
		try(var sql=connection.createStatement()) {
			sql.execute("UPDATE bms."+target+" r SET "+String.join(",",assignments)+" FROM bms."+old+" c WHERE r."+key+"=c.runtime_id");
			try(var invalid=sql.executeQuery("SELECT 1 FROM bms."+old+" c LEFT JOIN bms."+target+" r ON r."+key+"=c.runtime_id WHERE r."+key+" IS NULL OR "+String.join(" OR ",differences)+" LIMIT 1")) {
				if(invalid.next())throw new SQLException("Runtime migration readback mismatch: "+old,"22023");
			}
		}
	}

	public static void finishConsolidation(Connection connection)throws SQLException {
		try(var sql=connection.createStatement()) {
			for(var kind:List.of("CHARGE","FLOAT","COOLDOWN","INSPECTION","VOC")) {
				var checks=java.util.Arrays.stream(storedFields(kind)).filter(field->!field.column().startsWith("checkpoint_")).map(field->field.column()+" IS NULL").collect(java.util.stream.Collectors.joining(" AND "));
				String constraint="runtime_"+kind.toLowerCase()+"_fields";
				sql.execute("ALTER TABLE bms.calibration_runtime DROP CONSTRAINT IF EXISTS "+constraint);
				sql.execute("ALTER TABLE bms.calibration_runtime ADD CONSTRAINT "+constraint+" CHECK(monitor_kind='"+kind+"' OR ("+checks+"))");
			}
			// Only transient last-value caches are removed. Evidence/report/sample tables are untouched.
			for(var table:List.of("calibration_runtime_cell","calibration_runtime_measurement"))
				sql.execute("DELETE FROM bms."+table+" c USING bms.calibration_runtime r WHERE c.runtime_id=r.id AND r.monitor_kind<>'DISCHARGE'");
			sql.execute("UPDATE bms.calibration_runtime SET measurement_present=false WHERE monitor_kind<>'DISCHARGE'");
			for(var table:List.of("calibration_charge_checkpoint","calibration_float_checkpoint","calibration_cooldown_checkpoint","calibration_inspection_checkpoint","calibration_voc_checkpoint","calibration_runtime_targets","calibration_runtime_endpoint"))
				sql.execute("DROP TABLE IF EXISTS bms."+table);
			sql.execute("""
				CREATE OR REPLACE FUNCTION bms.calibration_discharge_child_owner() RETURNS trigger LANGUAGE plpgsql AS $$
				BEGIN
				 IF NOT EXISTS(SELECT 1 FROM bms.calibration_runtime WHERE id=NEW.runtime_id AND monitor_kind='DISCHARGE') THEN
				  RAISE EXCEPTION 'Discharge extension requires DISCHARGE runtime' USING ERRCODE='23514';
				 END IF;
				 RETURN NEW;
				END $$
				""");
			for(var table:List.of("calibration_runtime_cell","calibration_runtime_measurement","calibration_discharge_checkpoint","calibration_discharge_cell_state","calibration_discharge_safety_trigger")) {
				sql.execute("DROP TRIGGER IF EXISTS discharge_runtime_owner ON bms."+table);
				sql.execute("CREATE TRIGGER discharge_runtime_owner BEFORE INSERT OR UPDATE ON bms."+table+" FOR EACH ROW EXECUTE FUNCTION bms.calibration_discharge_child_owner()");
			}
		}
	}

	private static void updateFields(Connection connection,String table,String key,long id,JsonElement value,Field[] fields,Set<String> structures)throws SQLException {
		if(value!=null&&!value.isJsonNull()&&!value.isJsonObject())throw new SQLException("Expected typed calibration object","22023");
		var object=value==null||value.isJsonNull()?new JsonObject():value.getAsJsonObject();
		CalibrationTypedFields.validate(object,fields,structures);
		String assignments=java.util.Arrays.stream(fields).map(field->field.column()+"=?").collect(java.util.stream.Collectors.joining(","));
		try(var update=connection.prepareStatement("UPDATE bms."+table+" SET "+assignments+" WHERE "+key+"=?")) {
			for(int i=0;i<fields.length;i++)CalibrationTypedFields.bind(update,i+1,object.get(fields[i].name()),fields[i].kind());
			update.setLong(fields.length+1,id);update.executeUpdate();
		}
	}

	private static void setPresent(Connection connection,String table,String key,long id,String column,JsonElement value)throws SQLException {
		try(var update=connection.prepareStatement("UPDATE bms."+table+" SET "+column+"=? WHERE "+key+"=?")) {
			update.setBoolean(1,value!=null&&!value.isJsonNull());update.setLong(2,id);update.executeUpdate();
		}
	}

	public static void migrateLegacy(Connection connection) throws SQLException {
		try(var sql=connection.createStatement()) {
			sql.execute("INSERT INTO bms.calibration_stage_attempt(calibration_stage_id,attempt_number,calibration_event_id) SELECT s.id,COALESCE(settings.attempt_number,0),s.calibration_event_id FROM bms.calibration_stage s LEFT JOIN bms.calibration_stage_settings settings ON settings.stage_id=s.id ON CONFLICT DO NOTHING");
			sql.execute("INSERT INTO bms.calibration_process_attempt(calibration_process_id,attempt_number,calibration_stage_id,stage_attempt_number,calibration_event_id) SELECT p.id,p.attempt_number,p.calibration_stage_id,COALESCE(settings.attempt_number,0),p.calibration_event_id FROM bms.calibration_process p LEFT JOIN bms.calibration_stage_settings settings ON settings.stage_id=p.calibration_stage_id ON CONFLICT DO NOTHING");
		}

		migrateCommonRuntime(connection);
		migrateEmbeddedRuntime(connection);
		migrateStageOnlyRuntime(connection);
	}

	private static void migrateCommonRuntime(Connection connection)throws SQLException {
		boolean legacy;
		try(var query=connection.prepareStatement("SELECT 1 FROM information_schema.columns WHERE table_schema='bms' AND table_name='calibration_process_runtime' AND column_name='checkpoint_data'");var row=query.executeQuery()){legacy=row.next();}
		if(!legacy)return;
		String perCell="NULL AS per_cell_state",safety="NULL AS safety_trigger_cells";
		try(var columns=connection.prepareStatement("SELECT column_name FROM information_schema.columns WHERE table_schema='bms' AND table_name='calibration_discharge_runtime'");var col=columns.executeQuery()){
			while(col.next()){if("per_cell_state".equals(col.getString(1)))perCell="dr.per_cell_state";if("safety_trigger_cells".equals(col.getString(1)))safety="dr.safety_trigger_cells";}
		}
		var legacySql="""
			SELECT rt.*,p.calibration_event_id,p.calibration_stage_id,p.process_type,s.stage_type,s.properties AS stage_properties,p.attempt_number AS current_process_attempt,
			 %s,dr.safety_state,dr.frozen_used_ah,%s
			FROM bms.calibration_process_runtime rt JOIN bms.calibration_process p ON p.id=rt.calibration_process_id
			JOIN bms.calibration_stage s ON s.id=p.calibration_stage_id
			LEFT JOIN bms.calibration_discharge_runtime dr ON dr.calibration_process_id=p.id AND dr.attempt_number=rt.attempt_number
			ORDER BY rt.calibration_process_id,rt.attempt_number
			""".formatted(perCell,safety);
		try(var query=connection.prepareStatement(legacySql);var row=query.executeQuery()) {
			while(row.next()) {
				if(row.getInt("attempt_number")!=row.getInt("current_process_attempt"))throw new SQLException("Historical stage-attempt mapping requires explicit review for process "+row.getLong("calibration_process_id"),"22023");
				var checkpoint=JsonParser.parseString(row.getString("checkpoint_data"));
				if(checkpoint.isJsonObject())checkpoint.getAsJsonObject().remove("previousMonthlyEventId");
				var kind=monitorKind(row.getString("stage_type"),row.getString("process_type"));
				if("DISCHARGE".equals(kind)&&checkpoint.isJsonObject()) {
					var object=checkpoint.getAsJsonObject();
					for(var field:List.of("perCellState","safetyTriggers")) {
						var raw=row.getString(field.equals("perCellState")?"per_cell_state":"safety_trigger_cells");
						if(raw!=null)object.add(field,JsonParser.parseString(raw));
					}
					if(row.getString("safety_state")!=null)object.addProperty("safetyState",row.getString("safety_state"));
					if(row.getObject("frozen_used_ah")!=null)object.addProperty("frozenUsedAh",row.getBigDecimal("frozen_used_ah"));
				}
				var latest=JsonParser.parseString(row.getString("latest_measurement"));
				var signature=row.getString("quality_signature");
				String quality=null,direction=null;
				if(signature!=null&&!signature.isBlank()) {
					var categorical=JsonParser.parseString(signature).getAsJsonObject();
					if(!Set.of("quality","blockers","currentDirection").containsAll(categorical.keySet()))throw new SQLException("Unmapped runtime quality signature","22023");
					for(var scalar:List.of("quality","currentDirection"))if(categorical.has(scalar)&&!categorical.get(scalar).isJsonNull()&&(!categorical.get(scalar).isJsonPrimitive()||!categorical.get(scalar).getAsJsonPrimitive().isString()))throw new SQLException("Invalid runtime quality signature field type: "+scalar,"22023");
					quality=categorical.has("quality")&&!categorical.get("quality").isJsonNull()?categorical.get("quality").getAsString():null;
					direction=categorical.has("currentDirection")&&!categorical.get("currentDirection").isJsonNull()?categorical.get("currentDirection").getAsString():null;
					if(categorical.has("blockers")&&!categorical.get("blockers").equals(JsonParser.parseString(row.getString("blockers"))))throw new SQLException("Conflicting runtime blocker signature","22023");
				}
				var stage=JsonParser.parseString(row.getString("stage_properties")).getAsJsonObject();
				int stageAttempt=stage.has("attemptNumber")?stage.get("attemptNumber").getAsInt():0;
				var id=saveRaw(connection,row.getLong("calibration_event_id"),row.getLong("calibration_stage_id"),stageAttempt,
						row.getLong("calibration_process_id"),row.getInt("attempt_number"),kind,row.getObject("snapshot_generation",java.util.UUID.class),
						row.getObject("snapshot_sequence",Long.class),millis(row,"last_captured_at"),millis(row,"last_current_measured_at"),
						number(row,"last_domain_current_a"),millis(row,"last_periodic_persisted_at"),quality,direction,
						row.getString("recommendation"),checkpoint,latest,row.getString("blockers"));
				try(var time=connection.prepareStatement("UPDATE bms.calibration_runtime SET created_at=?,updated_at=? WHERE id=?")) {
					time.setTimestamp(1,row.getTimestamp("created_at"));time.setTimestamp(2,row.getTimestamp("updated_at"));time.setLong(3,id);time.executeUpdate();
				}
			}
		}
	}

	private static void migrateEmbeddedRuntime(Connection connection)throws SQLException {
		if(!legacyColumn(connection,"calibration_process","properties"))return;
		try(var query=connection.prepareStatement("SELECT p.*,s.stage_type,bms.calibration_stage_properties(s.id) AS stage_properties FROM bms.calibration_process p JOIN bms.calibration_stage s ON s.id=p.calibration_stage_id ORDER BY p.id");var row=query.executeQuery()) {
			while(row.next()) {
				var properties=JsonParser.parseString(row.getString("properties")).getAsJsonObject();
				if(!properties.has("checkpoint")&&!properties.has("latestMeasurement"))continue;
				var checkpoint=properties.get("checkpoint");if(checkpoint!=null)checkpoint=checkpoint.deepCopy();
				if(checkpoint!=null&&checkpoint.isJsonObject())checkpoint.getAsJsonObject().remove("previousMonthlyEventId");
				var latest=properties.get("latestMeasurement");
				var stage=JsonParser.parseString(row.getString("stage_properties")).getAsJsonObject();
				int stageAttempt=stage.has("attemptNumber")?stage.get("attemptNumber").getAsInt():0;
				Long existing=null;
				try(var find=connection.prepareStatement("SELECT id FROM bms.calibration_runtime WHERE calibration_process_id=? AND attempt_number=?")){find.setLong(1,row.getLong("id"));find.setInt(2,row.getInt("attempt_number"));try(var found=find.executeQuery()){if(found.next())existing=found.getLong(1);}}
				if(existing!=null) {
					try(var find=connection.prepareStatement("SELECT bms.calibration_checkpoint_json(?),bms.calibration_measurement_json(?)")){find.setLong(1,existing);find.setLong(2,existing);try(var found=find.executeQuery()){found.next();compareSubset(checkpoint,parseNullable(found.getString(1)));if("DISCHARGE".equals(monitorKind(row.getString("stage_type"),row.getString("process_type"))))compareSubset(latest,parseNullable(found.getString(2)));}}
					if(properties.has("blockers"))compareSubset(properties.get("blockers"),GSON.toJsonTree(CalibrationListsRepository.readRuntimeBlockers(connection,existing)));
					continue;
				}
				var source=latest!=null&&latest.isJsonObject()?latest.getAsJsonObject():checkpoint!=null&&checkpoint.isJsonObject()?checkpoint.getAsJsonObject():new JsonObject();
				var id=saveRaw(connection,row.getLong("calibration_event_id"),row.getLong("calibration_stage_id"),stageAttempt,row.getLong("id"),row.getInt("attempt_number"),monitorKind(row.getString("stage_type"),row.getString("process_type")),
						uuid(source,"snapshotGeneration"),longValue(source,"snapshotSequence"),firstLong(source,"capturedAt","lastCapturedAt","lastMeasurementTime"),firstLong(source,"currentMeasuredAt","lastCurrentMeasuredAt"),doubleValue(source,"domainCurrentA"),null,null,text(source,"currentDirection"),text(properties,"recommendation"),checkpoint,latest,properties.has("blockers")?properties.get("blockers").toString():"[]");
				try(var update=connection.prepareStatement("UPDATE bms.calibration_runtime SET created_at=?,updated_at=? WHERE id=?")){update.setTimestamp(1,row.getTimestamp("created_at"));update.setTimestamp(2,row.getTimestamp("updated_at"));update.setLong(3,id);update.executeUpdate();}
			}
		}
	}

	private static void migrateStageOnlyRuntime(Connection connection)throws SQLException {
		if(!legacyColumn(connection,"calibration_stage","properties"))return;
		try(var query=connection.prepareStatement("SELECT s.* FROM bms.calibration_stage s WHERE NOT EXISTS(SELECT 1 FROM bms.calibration_process p WHERE p.calibration_stage_id=s.id) ORDER BY s.id");var row=query.executeQuery()) {
			while(row.next()) {
				var original=JsonParser.parseString(row.getString("properties")).getAsJsonObject();
				if(!original.has("snapshotGeneration"))continue;
				var kind=monitorKind(row.getString("stage_type"),null);var checkpoint=new JsonObject();
				for(var field:fields(kind))if(original.has(field.name()))checkpoint.add(field.name(),original.get(field.name()).deepCopy());
				for(var nested:List.of("targets","endpoint","perCellState","safetyTriggers","newCutoffEndpoints","newSafetyTriggers"))if(original.has(nested))checkpoint.add(nested,original.get(nested).deepCopy());
				var id=saveRaw(connection,row.getLong("calibration_event_id"),row.getLong("id"),original.has("attemptNumber")?original.get("attemptNumber").getAsInt():0,null,null,kind,
						uuid(checkpoint,"snapshotGeneration"),longValue(checkpoint,"snapshotSequence"),firstLong(checkpoint,"lastCapturedAt","lastMeasurementTime"),longValue(checkpoint,"lastCurrentMeasuredAt"),doubleValue(checkpoint,"lastDomainCurrentA"),null,null,null,text(original,"recommendation"),checkpoint,null,"[]");
				if("DISCHARGE".equals(kind)&&checkpoint.has("rawUsedAh")&&!checkpoint.get("rawUsedAh").isJsonNull())
					try(var cursor=connection.prepareStatement("UPDATE bms.calibration_runtime SET next_10ah_milestone=? WHERE id=?")){cursor.setDouble(1,(Math.floor(checkpoint.get("rawUsedAh").getAsDouble()/10)+1)*10);cursor.setLong(2,id);cursor.executeUpdate();}
				CalibrationListsRepository.writeRuntimeBlockers(connection,id,CalibrationListsRepository.readStageBlockers(connection,row.getLong("id"))==null?List.of():CalibrationListsRepository.readStageBlockers(connection,row.getLong("id")));
				try(var update=connection.prepareStatement("UPDATE bms.calibration_runtime SET created_at=?,updated_at=? WHERE id=?")){update.setTimestamp(1,row.getTimestamp("created_at"));update.setTimestamp(2,row.getTimestamp("updated_at"));update.setLong(3,id);update.executeUpdate();}
			}
		}
	}
	private static boolean legacyColumn(Connection connection,String table,String column)throws SQLException {
		try(var query=connection.prepareStatement("SELECT 1 FROM information_schema.columns WHERE table_schema='bms' AND table_name=? AND column_name=?")){query.setString(1,table);query.setString(2,column);try(var row=query.executeQuery()){return row.next();}}
	}
	private static JsonElement parseNullable(String value){return value==null?com.google.gson.JsonNull.INSTANCE:JsonParser.parseString(value);}
	private static void compareSubset(JsonElement expected,JsonElement actual)throws SQLException {
		if(expected==null)return;
		if(expected.isJsonObject()&&actual!=null&&actual.isJsonObject()) {
			for(var entry:expected.getAsJsonObject().entrySet())compareSubset(entry.getValue(),actual.getAsJsonObject().get(entry.getKey()));return;
		}
		if(actual==null||!expected.equals(actual))throw new SQLException("Conflicting embedded calibration runtime","22023");
	}
	private static Long firstLong(JsonObject value,String...fields){for(var field:fields){var result=longValue(value,field);if(result!=null)return result;}return null;}
	private static Long longValue(JsonObject value,String field){var item=value.get(field);return item==null||item.isJsonNull()?null:item.getAsLong();}
	private static Double doubleValue(JsonObject value,String field){var item=value.get(field);return item==null||item.isJsonNull()?null:item.getAsDouble();}
	private static String text(JsonObject value,String field){var item=value.get(field);return item==null||item.isJsonNull()?null:item.getAsString();}
	private static java.util.UUID uuid(JsonObject value,String field){var result=text(value,field);return result==null?null:java.util.UUID.fromString(result);}

	private static Double number(java.sql.ResultSet row,String field)throws SQLException {var value=row.getObject(field);return value==null?null:((Number)value).doubleValue();}

	private static Long millis(java.sql.ResultSet row,String name)throws SQLException{var value=row.getTimestamp(name);return value==null?null:value.toInstant().toEpochMilli();}


	public static void retireLegacy(Connection connection)throws SQLException {
		try(var sql=connection.createStatement()){
			// Replace the old runtime relationship with the actual process-attempt business FK.
			sql.execute("""
				DO $$ DECLARE old_fk RECORD; BEGIN
					FOR old_fk IN SELECT conname FROM pg_constraint WHERE conrelid='bms.calibration_discharge_runtime'::regclass
					AND contype='f' LOOP EXECUTE format('ALTER TABLE bms.calibration_discharge_runtime DROP CONSTRAINT %I',old_fk.conname); END LOOP;
				END $$
				""");
			sql.execute("ALTER TABLE bms.calibration_discharge_runtime ADD CONSTRAINT calibration_discharge_attempt_fk FOREIGN KEY(calibration_process_id,attempt_number) REFERENCES bms.calibration_process_attempt(calibration_process_id,attempt_number)");
			sql.execute("ALTER TABLE bms.calibration_discharge_runtime DROP COLUMN IF EXISTS per_cell_state,DROP COLUMN IF EXISTS safety_trigger_cells");
			sql.execute("DROP TABLE IF EXISTS bms.calibration_process_runtime");
		}
	}

	public static long save(Connection connection,WorkerEvent owner,SampleWrite write,Long lastPeriodicAt) throws SQLException {
		var checkpoint=GSON.toJsonTree(write.evaluation().checkpoint());
		if(checkpoint.isJsonObject())checkpoint.getAsJsonObject().remove("previousMonthlyEventId");
		var latest=owner.stageType()==io.openems.edge.bms.service.calibration.model.CalibrationStageType.DISCHARGE
				?GSON.toJsonTree(write.measurement()):com.google.gson.JsonNull.INSTANCE;
		var stageAttempt=0;
		if(owner.checkpoint()!=null && owner.checkpoint().isJsonObject()) {
			var item=owner.checkpoint().getAsJsonObject().get("attemptNumber");if(item!=null&&!item.isJsonNull())stageAttempt=item.getAsInt();
		}
		return saveRaw(connection,owner.eventId(),owner.stageId(),stageAttempt,owner.processId(),owner.processAttemptNumber(),
				monitorKind(owner.stageType().name(),owner.processType()),write.measurement().snapshotGeneration(),
				write.measurement().snapshotSequence(),write.measurement().capturedAt(),write.measurement().currentMeasuredAt(),
				write.measurement().domainCurrentA(),lastPeriodicAt,write.quality(),write.measurement().currentDirection().name(),
				write.evaluation().recommendation().name(),checkpoint,latest,GSON.toJsonTree(write.evaluation().blockers()).toString());
	}

	public static long saveRaw(Connection connection,long eventId,long stageId,int stageAttempt,Long processId,Integer attempt,
			String kind,java.util.UUID generation,Long sequence,Long capturedAt,Long currentAt,Double current,Long lastPeriodicAt,
			String quality,String direction,String recommendation,JsonElement checkpoint,JsonElement latest,String blockers) throws SQLException {
		if(!"DISCHARGE".equals(kind))latest=com.google.gson.JsonNull.INSTANCE;
		try(var insert=connection.prepareStatement("INSERT INTO bms.calibration_stage_attempt(calibration_stage_id,attempt_number,calibration_event_id) VALUES(?,?,?) ON CONFLICT DO NOTHING")) {
			insert.setLong(1,stageId);insert.setInt(2,stageAttempt);insert.setLong(3,eventId);insert.executeUpdate();
		}
		if(processId!=null)try(var insert=connection.prepareStatement("INSERT INTO bms.calibration_process_attempt(calibration_process_id,attempt_number,calibration_stage_id,stage_attempt_number,calibration_event_id) VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING")) {
			insert.setLong(1,processId);insert.setInt(2,attempt);insert.setLong(3,stageId);insert.setInt(4,stageAttempt);insert.setLong(5,eventId);insert.executeUpdate();
		}
		long runtimeId;
		try(var insert=connection.prepareStatement("""
			INSERT INTO bms.calibration_runtime(calibration_stage_id,stage_attempt_number,calibration_process_id,attempt_number,monitor_kind,
			 snapshot_generation,snapshot_sequence,last_captured_at,last_current_measured_at,last_domain_current_a,last_periodic_persisted_at,
			 quality_code,current_direction,recommendation,checkpoint_present,measurement_present)
			VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(calibration_stage_id,stage_attempt_number,calibration_process_id,attempt_number) DO UPDATE SET
			 monitor_kind=EXCLUDED.monitor_kind,snapshot_generation=EXCLUDED.snapshot_generation,snapshot_sequence=EXCLUDED.snapshot_sequence,
			 last_captured_at=EXCLUDED.last_captured_at,last_current_measured_at=EXCLUDED.last_current_measured_at,last_domain_current_a=EXCLUDED.last_domain_current_a,
			 last_periodic_persisted_at=EXCLUDED.last_periodic_persisted_at,quality_code=EXCLUDED.quality_code,current_direction=EXCLUDED.current_direction,
			 recommendation=EXCLUDED.recommendation,checkpoint_present=EXCLUDED.checkpoint_present,measurement_present=EXCLUDED.measurement_present,updated_at=now() RETURNING id
			""")) {
			insert.setLong(1,stageId);insert.setInt(2,stageAttempt);insert.setObject(3,processId);insert.setObject(4,attempt);insert.setString(5,kind);
			insert.setObject(6,generation);insert.setObject(7,sequence);timestamp(insert,8,capturedAt);timestamp(insert,9,currentAt);insert.setObject(10,current);
			timestamp(insert,11,lastPeriodicAt);insert.setString(12,quality);insert.setString(13,direction);insert.setString(14,recommendation);
			insert.setBoolean(15,checkpoint!=null&&!checkpoint.isJsonNull());insert.setBoolean(16,latest!=null&&!latest.isJsonNull());
			try(var row=insert.executeQuery()){row.next();runtimeId=row.getLong(1);}
		}
		if("DISCHARGE".equals(kind) && checkpoint!=null && checkpoint.isJsonObject()) {
			checkpoint=checkpoint.deepCopy();
			try(var previous=connection.prepareStatement("SELECT bms.calibration_checkpoint_json(?)")) {
				previous.setLong(1,runtimeId);try(var row=previous.executeQuery()) {
					if(row.next() && row.getString(1)!=null) {
						var before=JsonParser.parseString(row.getString(1)).getAsJsonObject();
						var safety=before.get("safetyState");
						if(safety!=null && !safety.isJsonNull() && !"CLEAR".equals(safety.getAsString())) {
							// The first latch is evidence. New readings may update current, never its trigger subjects/Ah.
							for(var frozen:List.of("safetyState","frozenUsedAh","safetyTriggers","perCellState","rawUsedAh"))
								if(before.has(frozen))checkpoint.getAsJsonObject().add(frozen,before.get(frozen).deepCopy());
						}
					}
				}
			}
		}
		var structures=Set.of("targets","endpoint","perCellState","newCutoffEndpoints","safetyTriggers","newSafetyTriggers");
		if("DISCHARGE".equals(kind))
			CalibrationTypedFields.replace(connection,"calibration_discharge_checkpoint",runtimeId,checkpoint,DISCHARGE,structures);
		else updateFields(connection,"calibration_runtime","id",runtimeId,checkpoint,storedFields(kind),structures);
		var object=checkpoint!=null&&checkpoint.isJsonObject()?checkpoint.getAsJsonObject():new JsonObject();
		updateFields(connection,"calibration_runtime","id",runtimeId,object.get("targets"),prefixed(TARGETS,"target_"),Set.of());
		setPresent(connection,"calibration_runtime","id",runtimeId,"targets_present",object.get("targets"));
		if("DISCHARGE".equals(kind)) {
			updateFields(connection,"calibration_discharge_checkpoint","runtime_id",runtimeId,object.get("endpoint"),prefixed(ENDPOINT,"endpoint_"),Set.of());
			setPresent(connection,"calibration_discharge_checkpoint","runtime_id",runtimeId,"endpoint_present",object.get("endpoint"));
		}
		CalibrationTypedFields.replace(connection,"calibration_runtime_measurement",runtimeId,latest,MEASUREMENT,Set.of("cells"));
		replaceCells(connection,runtimeId,latest!=null&&latest.isJsonObject()?latest.getAsJsonObject().get("cells"):null);
		if("DISCHARGE".equals(kind)) {
			replaceDischargeCells(connection,runtimeId,object.get("perCellState"));
			replaceSafety(connection,runtimeId,object.get("safetyTriggers"));
		}
		CalibrationListsRepository.writeRuntimeBlockers(connection,runtimeId,CalibrationListsSchemaMigration.decodeLegacy(blockers,false));
		return runtimeId;
	}

	private static void timestamp(java.sql.PreparedStatement statement,int parameter,Long epoch) throws SQLException {
		statement.setTimestamp(parameter,epoch==null?null:Timestamp.from(Instant.ofEpochMilli(epoch)));
	}

	private static void replaceCells(Connection connection,long runtimeId,JsonElement value) throws SQLException {
		try(var delete=connection.prepareStatement("DELETE FROM bms.calibration_runtime_cell WHERE runtime_id=?")){delete.setLong(1,runtimeId);delete.executeUpdate();}
		if(value==null||value.isJsonNull())return;
		if(!value.isJsonObject())throw new SQLException("Invalid runtime cell map","22023");
		try(var insert=connection.prepareStatement("INSERT INTO bms.calibration_runtime_cell(runtime_id,cell_index,cell_id,voltage_v,temperature_c,internal_resistance_uohm,soc_pct,soh_pct,ir,availability_warning,soc_method,soh_method,measured_at_epoch_ms,quality_code) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)")){
			for(var entry:value.getAsJsonObject().entrySet()){
				int index=Integer.parseInt(entry.getKey());var cell=entry.getValue().getAsJsonObject();
				if(index!=cell.get("cellId").getAsInt())throw new SQLException("Runtime cell map/ID mismatch","22023");
				var keys=List.of("cellId","voltageV","temperatureC","internalResistanceUohm","socPct","sohPct","ir","availabilityWarning","socMethod","sohMethod","measuredAt","quality");
				if(!keys.containsAll(cell.keySet()))throw new SQLException("Unmapped runtime cell field","22023");
				insert.setLong(1,runtimeId);insert.setInt(2,index);
				for(var i=0;i<keys.size();i++)CalibrationTypedFields.bind(insert,i+3,cell.get(keys.get(i)),i==0||i==3?Kind.INTEGER:i==10?Kind.BIGINT:(i==7||i==8||i==9||i==11)?Kind.TEXT:Kind.NUMERIC);
				insert.addBatch();
			}insert.executeBatch();
		}
	}

	private static void replaceDischargeCells(Connection connection,long runtimeId,JsonElement value)throws SQLException{
		try(var delete=connection.prepareStatement("DELETE FROM bms.calibration_discharge_cell_state WHERE runtime_id=?")){delete.setLong(1,runtimeId);delete.executeUpdate();}
		if(value==null||value.isJsonNull())return;
		if(!value.isJsonObject())throw new SQLException("Invalid discharge cell map","22023");
		try(var insert=connection.prepareStatement("INSERT INTO bms.calibration_discharge_cell_state(runtime_id,cell_index,last_voltage_v,last_raw_used_ah,cutoff_reached,cutoff_voltage_v,cell_usable_capacity_ah) VALUES(?,?,?,?,?,?,?)")){
			for(var entry:value.getAsJsonObject().entrySet()){
				var cell=entry.getValue().getAsJsonObject();CalibrationTypedFields.validate(cell,CELL_STATE,Set.of());
				insert.setLong(1,runtimeId);insert.setInt(2,Integer.parseInt(entry.getKey()));
				for(var i=0;i<CELL_STATE.length;i++)CalibrationTypedFields.bind(insert,i+3,cell.get(CELL_STATE[i].name()),CELL_STATE[i].kind());insert.addBatch();
			}insert.executeBatch();
		}
	}

	private static void replaceSafety(Connection connection,long runtimeId,JsonElement value)throws SQLException{
		try(var delete=connection.prepareStatement("DELETE FROM bms.calibration_discharge_safety_trigger WHERE runtime_id=?")){delete.setLong(1,runtimeId);delete.executeUpdate();}
		if(value==null||value.isJsonNull())return;
		if(!value.isJsonArray())throw new SQLException("Invalid safety trigger list","22023");
		try(var insert=connection.prepareStatement("INSERT INTO bms.calibration_discharge_safety_trigger(runtime_id,ordinal,cell_index,voltage_v) VALUES(?,?,?,?)")){
			int ordinal=0;for(var item:value.getAsJsonArray()){
				var cell=item.getAsJsonObject();CalibrationTypedFields.validate(cell,new Field[]{new Field("cellIndex","cell_index",Kind.INTEGER),new Field("voltageV","voltage_v",Kind.NUMERIC)},Set.of());
				insert.setLong(1,runtimeId);insert.setInt(2,ordinal++);CalibrationTypedFields.bind(insert,3,cell.get("cellIndex"),Kind.INTEGER);CalibrationTypedFields.bind(insert,4,cell.get("voltageV"),Kind.NUMERIC);insert.addBatch();
			}insert.executeBatch();
		}
	}
}
