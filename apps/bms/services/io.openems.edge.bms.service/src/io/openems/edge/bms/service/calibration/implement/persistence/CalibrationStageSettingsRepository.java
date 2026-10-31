package io.openems.edge.bms.service.calibration.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.openems.edge.bms.service.calibration.implement.persistence.CalibrationTypedFields.Field;
import io.openems.edge.bms.service.calibration.implement.persistence.CalibrationTypedFields.Kind;

/** Fixed typed stage settings and the last stage projection (which may lag the process checkpoint). */
public final class CalibrationStageSettingsRepository {
	private static final Field[] SETTINGS={
		new Field("attemptNumber","attempt_number",Kind.INTEGER),
		new Field("demoTimeScaleFactor","demo_time_scale_factor",Kind.INTEGER),
		new Field("dischargeSamplingIntervalSeconds","evaluation_interval_seconds",Kind.INTEGER),
		new Field("safetyFloorVoltagePerCell","safety_floor_cell_voltage_v",Kind.NUMERIC),
		new Field("maxWrongCurrentDirectionSamples","max_wrong_current_direction_samples",Kind.INTEGER),
		new Field("acceptedAction","accepted_action",Kind.TEXT),
		new Field("acceptedReason","accepted_reason",Kind.TEXT),
		new Field("manualEvidenceRecorded","manual_evidence_recorded",Kind.BOOLEAN)
	};
	private static final Field[] OBSERVATION={
		new Field("maxChargeCurrentA","max_charge_current_a",Kind.NUMERIC),
		new Field("startedAt","started_at",Kind.EPOCH),
		new Field("durationMillis","duration_millis",Kind.BIGINT),
		new Field("snapshotGeneration","snapshot_generation",Kind.UUID),
		new Field("snapshotSequence","snapshot_sequence",Kind.BIGINT),
		new Field("lastMeasurementTime","last_measurement_time",Kind.EPOCH),
		new Field("maxFloatCurrentA","max_float_current_a",Kind.NUMERIC),
		new Field("result","result",Kind.TEXT),
		new Field("sampleCount","sample_count",Kind.INTEGER),
		new Field("invalidWindow","invalid_window",Kind.BOOLEAN),
		new Field("stableSinceMillis","stable_since_millis",Kind.EPOCH),
		new Field("stableDurationMillis","stable_duration_millis",Kind.BIGINT),
		new Field("ambientTemperatureC","ambient_temperature_c",Kind.NUMERIC),
		new Field("maxCellTemperatureC","max_cell_temperature_c",Kind.NUMERIC),
		new Field("temperatureDeltaC","temperature_delta_c",Kind.NUMERIC),
		new Field("stringVoltageV","string_voltage_v",Kind.NUMERIC),
		new Field("stringSocPct","string_soc_pct",Kind.NUMERIC),
		new Field("resistanceEstimatedStringSohPct","resistance_estimated_string_soh_pct",Kind.NUMERIC),
		new Field("floatCurrentResult","float_current_result",Kind.TEXT),
		new Field("invalidFloatWindow","invalid_float_window",Kind.BOOLEAN),
		new Field("midpointVoltageV","midpoint_voltage_v",Kind.NUMERIC),
		new Field("floatCurrentA","float_current_a",Kind.NUMERIC),
		new Field("floatCurrentPass","float_current_pass",Kind.BOOLEAN),
		new Field("previousMonthlyFloatCurrentA","previous_monthly_float_current_a",Kind.NUMERIC),
		new Field("previousMonthlyMeasuredAt","previous_monthly_measured_at",Kind.EPOCH),
		new Field("relativeDeviationPercent","relative_deviation_percent",Kind.NUMERIC),
		new Field("comparisonResult","comparison_result",Kind.TEXT),
		new Field("ambientTemperaturePass","ambient_temperature_pass",Kind.BOOLEAN),
		new Field("vocCurrentDeadbandA","voc_current_deadband_a",Kind.NUMERIC),
		new Field("currentMagnitudeA","current_magnitude_a",Kind.NUMERIC),
		new Field("validCellCount","valid_cell_count",Kind.INTEGER),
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
		new Field("consecutiveWrongCurrentDirectionSamples","consecutive_wrong_current_direction_samples",Kind.INTEGER),
		new Field("recommendation","recommendation",Kind.TEXT),
		new Field("currentDodPercent","current_dod_percent",Kind.NUMERIC),
		new Field("endpointType","endpoint_type",Kind.TEXT),
		new Field("endpointCellIndex","endpoint_cell_index",Kind.INTEGER),
		new Field("endpointVoltageV","endpoint_voltage_v",Kind.NUMERIC),
		new Field("endpointMeasurementTime","endpoint_measurement_time",Kind.TEXT),
		new Field("representativeDischargeTemperatureC","representative_discharge_temperature_c",Kind.NUMERIC),
		new Field("effectiveKc","effective_kc",Kind.NUMERIC),
		new Field("correctedUsedAh","corrected_used_ah",Kind.NUMERIC),
		new Field("capacityMethod","capacity_method",Kind.TEXT),
		new Field("capacitySohPercent","capacity_soh_percent",Kind.NUMERIC),
		new Field("testResult","test_result",Kind.TEXT)
	};
	private static final Set<String> STRUCTURES=Set.of("targets","endpoint","perCellState","newCutoffEndpoints","safetyTriggers","newSafetyTriggers","manualEvidenceTypes","acknowledgedEvidence");
	private CalibrationStageSettingsRepository(){ }

	public static void migrate(Connection connection)throws SQLException{
		try(var sql=connection.createStatement()){
			var settingColumns=CalibrationTypedFields.definitions(SETTINGS);
			for(var field:SETTINGS)settingColumns+=",has_"+field.column()+" BOOLEAN NOT NULL DEFAULT false";
			sql.execute("CREATE TABLE IF NOT EXISTS bms.calibration_stage_settings(stage_id BIGINT PRIMARY KEY REFERENCES bms.calibration_stage(id) ON DELETE CASCADE,"+settingColumns+",CHECK(attempt_number>=0),CHECK(demo_time_scale_factor IN(1,60)),CHECK(evaluation_interval_seconds>0))");
			var columns=CalibrationTypedFields.definitions(OBSERVATION);
			for(var field:OBSERVATION)columns+=",has_"+field.column()+" BOOLEAN NOT NULL DEFAULT false";
			sql.execute("CREATE TABLE IF NOT EXISTS bms.calibration_stage_observation(stage_id BIGINT PRIMARY KEY REFERENCES bms.calibration_stage(id) ON DELETE CASCADE,"+columns+")");
			sql.execute("""
				CREATE TABLE IF NOT EXISTS bms.calibration_stage_accepted_evidence (
					stage_id BIGINT NOT NULL REFERENCES bms.calibration_stage(id) ON DELETE CASCADE,
					ordinal INTEGER NOT NULL, evidence_type TEXT NOT NULL,manual_evidence_id BIGINT REFERENCES bms.calibration_manual_evidence(id),PRIMARY KEY(stage_id,ordinal))
				""");
			sql.execute("""
				CREATE TABLE IF NOT EXISTS bms.calibration_stage_acknowledgement (
					stage_id BIGINT NOT NULL REFERENCES bms.calibration_stage(id) ON DELETE CASCADE,
					ordinal INTEGER NOT NULL,evidence_type TEXT NOT NULL,PRIMARY KEY(stage_id,ordinal))
				""");
			createStructureSchema(connection);
			boolean legacy;
			try(var row=sql.executeQuery("SELECT 1 FROM information_schema.columns WHERE table_schema='bms' AND table_name='calibration_stage' AND column_name='properties'")){legacy=row.next();}
			if(legacy)try(var query=connection.prepareStatement("SELECT id,properties FROM bms.calibration_stage ORDER BY id");var row=query.executeQuery()){
				while(row.next())merge(connection,row.getLong(1),JsonParser.parseString(row.getString(2)));
			}
			var projection="'{}'::jsonb";
			for(var field:OBSERVATION)projection+="||CASE WHEN observation.has_"+field.column()+" THEN jsonb_build_object("+field.json("observation")+") ELSE '{}'::jsonb END";
			sql.execute("CREATE OR REPLACE FUNCTION bms.calibration_stage_observation_json(owner_stage_id BIGINT) RETURNS jsonb LANGUAGE sql STABLE AS $$ SELECT "+projection+" FROM bms.calibration_stage_observation observation WHERE stage_id=owner_stage_id $$");
			var settingProjection="'{}'::jsonb";
			for(var field:SETTINGS)settingProjection+="||CASE WHEN settings.has_"+field.column()+" THEN jsonb_build_object("+field.json("settings")+") ELSE '{}'::jsonb END";
			sql.execute("CREATE OR REPLACE FUNCTION bms.calibration_stage_properties(owner_stage_id BIGINT) RETURNS jsonb LANGUAGE sql STABLE AS $$ SELECT COALESCE((SELECT "+settingProjection+" FROM bms.calibration_stage_settings settings WHERE settings.stage_id=owner_stage_id),'{}'::jsonb)||COALESCE(bms.calibration_stage_observation_json(owner_stage_id),'{}'::jsonb)||bms.calibration_stage_structures_json(owner_stage_id) $$");
		}
	}

	public static void merge(Connection connection,long stageId,JsonElement changes)throws SQLException{
		if(changes==null||!changes.isJsonObject())throw new SQLException("Stage properties must be an object","22023");
		var value=changes.getAsJsonObject().deepCopy();
		value.remove("previousMonthlyEventId"); // Retired trace metadata; comparison value/time remain typed.
		var all=new java.util.ArrayList<Field>();all.addAll(Arrays.asList(SETTINGS));all.addAll(Arrays.asList(OBSERVATION));
		CalibrationTypedFields.validate(value,all.toArray(Field[]::new),STRUCTURES);
		writeScalarMerge(connection,"calibration_stage_settings",stageId,value,SETTINGS,true);
		writeScalarMerge(connection,"calibration_stage_observation",stageId,value,OBSERVATION,true);
		for(var list:List.of("manualEvidenceTypes","acknowledgedEvidence"))if(value.has(list))writeList(connection,stageId,list,value.get(list));
		writeStructures(connection,stageId,value);
	}

	/** Writes exactly the fields changed by the existing ABORT_EVENT action. */
	public static void recordAbortAcceptance(Connection connection,long stageId,String reason,JsonElement acknowledgements)throws SQLException{
		if(acknowledgements==null||!acknowledgements.isJsonArray())throw new SQLException("Stage code list must be an array","22023");
		for(var code:acknowledgements.getAsJsonArray())if(!code.isJsonPrimitive()||!code.getAsJsonPrimitive().isString()||code.getAsString().isBlank())throw new SQLException("Invalid stage evidence code","22023");
		try(var update=connection.prepareStatement("UPDATE bms.calibration_stage_settings SET accepted_action='ABORT_EVENT',accepted_reason=?,has_accepted_action=true,has_accepted_reason=true WHERE stage_id=?")){
			update.setString(1,reason);update.setLong(2,stageId);
			if(update.executeUpdate()==0)try(var insert=connection.prepareStatement("INSERT INTO bms.calibration_stage_settings(stage_id,accepted_action,accepted_reason,has_accepted_action,has_accepted_reason) VALUES(?,'ABORT_EVENT',?,true,true)")){insert.setLong(1,stageId);insert.setString(2,reason);insert.executeUpdate();}
		}
		try(var update=connection.prepareStatement("UPDATE bms.calibration_stage_structure_presence SET has_acknowledged_evidence=true WHERE stage_id=?")){
			update.setLong(1,stageId);
			if(update.executeUpdate()==0)try(var insert=connection.prepareStatement("INSERT INTO bms.calibration_stage_structure_presence(stage_id,has_acknowledged_evidence) VALUES(?,true)")){insert.setLong(1,stageId);insert.executeUpdate();}
		}
		try(var delete=connection.prepareStatement("DELETE FROM bms.calibration_stage_acknowledgement WHERE stage_id=?")){delete.setLong(1,stageId);delete.executeUpdate();}
		try(var insert=connection.prepareStatement("INSERT INTO bms.calibration_stage_acknowledgement(stage_id,ordinal,evidence_type) VALUES(?,?,?)")){
			int ordinal=0;for(var code:acknowledgements.getAsJsonArray()){insert.setLong(1,stageId);insert.setInt(2,ordinal++);insert.setString(3,code.getAsString());insert.addBatch();}insert.executeBatch();
		}
	}

	private static void writeScalarMerge(Connection connection,String table,long stageId,JsonObject value,Field[] fields,boolean presence)throws SQLException{
		var selected=Arrays.stream(fields).filter(field->value.has(field.name())).toList();
		try(var insert=connection.prepareStatement("INSERT INTO bms."+table+"(stage_id) VALUES(?) ON CONFLICT DO NOTHING")){insert.setLong(1,stageId);insert.executeUpdate();}
		if(selected.isEmpty())return;
		var assignments=selected.stream().map(field->field.column()+"=?"+(presence?",has_"+field.column()+"=true":"")).collect(Collectors.joining(","));
		try(var update=connection.prepareStatement("UPDATE bms."+table+" SET "+assignments+" WHERE stage_id=?")){
			for(var i=0;i<selected.size();i++)CalibrationTypedFields.bind(update,i+1,value.get(selected.get(i).name()),selected.get(i).kind());
			update.setLong(selected.size()+1,stageId);update.executeUpdate();
		}
	}

	private static void writeList(Connection connection,long stageId,String name,JsonElement list)throws SQLException{
		if(list==null||!list.isJsonArray())throw new SQLException("Stage code list must be an array","22023");
		try(var presence=connection.prepareStatement("INSERT INTO bms.calibration_stage_structure_presence(stage_id) VALUES(?) ON CONFLICT DO NOTHING")){presence.setLong(1,stageId);presence.executeUpdate();}
		var flag=name.equals("manualEvidenceTypes")?"has_manual_evidence_types":"has_acknowledged_evidence";
		try(var presence=connection.prepareStatement("UPDATE bms.calibration_stage_structure_presence SET "+flag+"=true WHERE stage_id=?")){presence.setLong(1,stageId);presence.executeUpdate();}
		var table=name.equals("manualEvidenceTypes")?"calibration_stage_accepted_evidence":"calibration_stage_acknowledgement";
		try(var delete=connection.prepareStatement("DELETE FROM bms."+table+" WHERE stage_id=?")){delete.setLong(1,stageId);delete.executeUpdate();}
		try(var insert=connection.prepareStatement("INSERT INTO bms."+table+"(stage_id,ordinal,evidence_type) VALUES(?,?,?)")){
			int ordinal=0;for(var code:list.getAsJsonArray()){
				if(!code.isJsonPrimitive()||!code.getAsJsonPrimitive().isString()||code.getAsString().isBlank())throw new SQLException("Invalid stage evidence code","22023");
				insert.setLong(1,stageId);insert.setInt(2,ordinal++);insert.setString(3,code.getAsString());insert.addBatch();
			}insert.executeBatch();
		}
	}

	public static void reset(Connection connection,long stageId,int attempt)throws SQLException{
		for(var table:List.of("calibration_stage_settings","calibration_stage_observation","calibration_stage_accepted_evidence","calibration_stage_acknowledgement","calibration_stage_structure_presence","calibration_stage_target","calibration_stage_endpoint","calibration_stage_cell_state","calibration_stage_safety_trigger","calibration_stage_cutoff_delta","calibration_stage_safety_delta"))
			try(var delete=connection.prepareStatement("DELETE FROM bms."+table+" WHERE stage_id=?")){delete.setLong(1,stageId);delete.executeUpdate();}
		var object=new JsonObject();object.addProperty("attemptNumber",attempt);merge(connection,stageId,object);
	}

	private static final Field[] TARGET={new Field("averageCellTemperatureC","average_cell_temperature_c",Kind.NUMERIC),new Field("floatCellVoltageV","float_cell_voltage_v",Kind.NUMERIC),new Field("floatStringVoltageV","float_string_voltage_v",Kind.NUMERIC),new Field("boostCellVoltageV","boost_cell_voltage_v",Kind.NUMERIC),new Field("boostStringVoltageV","boost_string_voltage_v",Kind.NUMERIC)};

	private static final Field[] ENDPOINT={new Field("type","endpoint_type",Kind.TEXT),new Field("cellId","cell_index",Kind.INTEGER),new Field("cellVoltageV","cell_voltage_v",Kind.NUMERIC),new Field("snapshotGeneration","snapshot_generation",Kind.UUID),new Field("snapshotSequence","snapshot_sequence",Kind.BIGINT),new Field("measurementTime","measurement_time",Kind.EPOCH),new Field("rawUsedAh","raw_used_ah",Kind.NUMERIC),new Field("representativeTemperatureC","representative_temperature_c",Kind.NUMERIC),new Field("kcFactor","kc_factor",Kind.NUMERIC),new Field("correctedAh","corrected_ah",Kind.NUMERIC),new Field("resultMethod","result_method",Kind.TEXT),new Field("capacitySohPercent","capacity_soh_percent",Kind.NUMERIC)};

	private static final Field[] CELL_STATE={new Field("lastVoltageV","last_voltage_v",Kind.NUMERIC),new Field("lastRawUsedAh","last_raw_used_ah",Kind.NUMERIC),new Field("cutoffReached","cutoff_reached",Kind.BOOLEAN),new Field("cutoffVoltageV","cutoff_voltage_v",Kind.NUMERIC),new Field("cellUsableCapacityAh","cell_usable_capacity_ah",Kind.NUMERIC)};

	private static final Field[] SAFETY_TRIGGER={new Field("cellIndex","cell_index",Kind.INTEGER),new Field("voltageV","voltage_v",Kind.NUMERIC)};

	private static final Field[] CUTOFF_DELTA={new Field("cellIndex","cell_index",Kind.INTEGER),new Field("cutoffVoltageV","cutoff_voltage_v",Kind.NUMERIC),new Field("cellUsableCapacityAh","cell_usable_capacity_ah",Kind.NUMERIC)};

	private static final Field[] SAFETY_DELTA={new Field("cellIndex","cell_index",Kind.INTEGER),new Field("voltageV","voltage_v",Kind.NUMERIC)};

	private static void createStructureSchema(Connection connection)throws SQLException{
		try(var sql=connection.createStatement()){
			sql.execute("CREATE TABLE IF NOT EXISTS bms.calibration_stage_structure_presence(stage_id BIGINT PRIMARY KEY REFERENCES bms.calibration_stage(id) ON DELETE CASCADE" +",has_target BOOLEAN NOT NULL DEFAULT false,target_null BOOLEAN NOT NULL DEFAULT false" +",has_endpoint BOOLEAN NOT NULL DEFAULT false,endpoint_null BOOLEAN NOT NULL DEFAULT false" +",has_cell_state BOOLEAN NOT NULL DEFAULT false,cell_state_null BOOLEAN NOT NULL DEFAULT false" +",has_safety_trigger BOOLEAN NOT NULL DEFAULT false,safety_trigger_null BOOLEAN NOT NULL DEFAULT false" +",has_cutoff_delta BOOLEAN NOT NULL DEFAULT false,cutoff_delta_null BOOLEAN NOT NULL DEFAULT false" +",has_safety_delta BOOLEAN NOT NULL DEFAULT false,safety_delta_null BOOLEAN NOT NULL DEFAULT false,has_manual_evidence_types BOOLEAN NOT NULL DEFAULT false,has_acknowledged_evidence BOOLEAN NOT NULL DEFAULT false" +")");
			sql.execute("CREATE TABLE IF NOT EXISTS bms.calibration_stage_target(stage_id BIGINT NOT NULL REFERENCES bms.calibration_stage(id) ON DELETE CASCADE,"+CalibrationTypedFields.definitions(TARGET)+",PRIMARY KEY(stage_id))");
			sql.execute("CREATE TABLE IF NOT EXISTS bms.calibration_stage_endpoint(stage_id BIGINT NOT NULL REFERENCES bms.calibration_stage(id) ON DELETE CASCADE,"+CalibrationTypedFields.definitions(ENDPOINT)+",PRIMARY KEY(stage_id))");
			sql.execute("CREATE TABLE IF NOT EXISTS bms.calibration_stage_cell_state(stage_id BIGINT NOT NULL REFERENCES bms.calibration_stage(id) ON DELETE CASCADE,cell_index INTEGER NOT NULL,"+CalibrationTypedFields.definitions(CELL_STATE)+",PRIMARY KEY(stage_id,cell_index))");
			sql.execute("CREATE TABLE IF NOT EXISTS bms.calibration_stage_safety_trigger(stage_id BIGINT NOT NULL REFERENCES bms.calibration_stage(id) ON DELETE CASCADE,ordinal INTEGER NOT NULL,"+CalibrationTypedFields.definitions(SAFETY_TRIGGER)+",PRIMARY KEY(stage_id,ordinal))");
			sql.execute("CREATE TABLE IF NOT EXISTS bms.calibration_stage_cutoff_delta(stage_id BIGINT NOT NULL REFERENCES bms.calibration_stage(id) ON DELETE CASCADE,ordinal INTEGER NOT NULL,"+CalibrationTypedFields.definitions(CUTOFF_DELTA)+",PRIMARY KEY(stage_id,ordinal))");
			sql.execute("CREATE TABLE IF NOT EXISTS bms.calibration_stage_safety_delta(stage_id BIGINT NOT NULL REFERENCES bms.calibration_stage(id) ON DELETE CASCADE,ordinal INTEGER NOT NULL,"+CalibrationTypedFields.definitions(SAFETY_DELTA)+",PRIMARY KEY(stage_id,ordinal))");
			sql.execute("CREATE OR REPLACE FUNCTION bms.calibration_stage_structures_json(owner_stage_id BIGINT) RETURNS jsonb LANGUAGE sql STABLE AS $$ SELECT COALESCE((SELECT '{}'::jsonb||CASE WHEN p.has_target THEN jsonb_build_object('targets',CASE WHEN p.target_null THEN NULL ELSE (SELECT jsonb_build_object('averageCellTemperatureC',c.average_cell_temperature_c,'floatCellVoltageV',c.float_cell_voltage_v,'floatStringVoltageV',c.float_string_voltage_v,'boostCellVoltageV',c.boost_cell_voltage_v,'boostStringVoltageV',c.boost_string_voltage_v) FROM bms.calibration_stage_target c WHERE stage_id=owner_stage_id) END) ELSE '{}'::jsonb END||CASE WHEN p.has_endpoint THEN jsonb_build_object('endpoint',CASE WHEN p.endpoint_null THEN NULL ELSE (SELECT jsonb_build_object('type',c.endpoint_type,'cellId',c.cell_index,'cellVoltageV',c.cell_voltage_v,'snapshotGeneration',c.snapshot_generation,'snapshotSequence',c.snapshot_sequence,'measurementTime',(extract(epoch from c.measurement_time)*1000)::bigint,'rawUsedAh',c.raw_used_ah,'representativeTemperatureC',c.representative_temperature_c,'kcFactor',c.kc_factor,'correctedAh',c.corrected_ah,'resultMethod',c.result_method,'capacitySohPercent',c.capacity_soh_percent) FROM bms.calibration_stage_endpoint c WHERE stage_id=owner_stage_id) END) ELSE '{}'::jsonb END||CASE WHEN p.has_cell_state THEN jsonb_build_object('perCellState',CASE WHEN p.cell_state_null THEN NULL ELSE COALESCE((SELECT jsonb_object_agg(c.cell_index::text,jsonb_build_object('lastVoltageV',c.last_voltage_v,'lastRawUsedAh',c.last_raw_used_ah,'cutoffReached',c.cutoff_reached,'cutoffVoltageV',c.cutoff_voltage_v,'cellUsableCapacityAh',c.cell_usable_capacity_ah)) FROM bms.calibration_stage_cell_state c WHERE stage_id=owner_stage_id),'{}'::jsonb) END) ELSE '{}'::jsonb END||CASE WHEN p.has_safety_trigger THEN jsonb_build_object('safetyTriggers',CASE WHEN p.safety_trigger_null THEN NULL ELSE COALESCE((SELECT jsonb_agg(jsonb_build_object('cellIndex',c.cell_index,'voltageV',c.voltage_v) ORDER BY ordinal) FROM bms.calibration_stage_safety_trigger c WHERE stage_id=owner_stage_id),'[]'::jsonb) END) ELSE '{}'::jsonb END||CASE WHEN p.has_cutoff_delta THEN jsonb_build_object('newCutoffEndpoints',CASE WHEN p.cutoff_delta_null THEN NULL ELSE COALESCE((SELECT jsonb_agg(jsonb_build_object('cellIndex',c.cell_index,'cutoffVoltageV',c.cutoff_voltage_v,'cellUsableCapacityAh',c.cell_usable_capacity_ah) ORDER BY ordinal) FROM bms.calibration_stage_cutoff_delta c WHERE stage_id=owner_stage_id),'[]'::jsonb) END) ELSE '{}'::jsonb END||CASE WHEN p.has_safety_delta THEN jsonb_build_object('newSafetyTriggers',CASE WHEN p.safety_delta_null THEN NULL ELSE COALESCE((SELECT jsonb_agg(jsonb_build_object('cellIndex',c.cell_index,'voltageV',c.voltage_v) ORDER BY ordinal) FROM bms.calibration_stage_safety_delta c WHERE stage_id=owner_stage_id),'[]'::jsonb) END) ELSE '{}'::jsonb END ||CASE WHEN p.has_manual_evidence_types THEN jsonb_build_object('manualEvidenceTypes',COALESCE((SELECT jsonb_agg(evidence_type ORDER BY ordinal) FROM bms.calibration_stage_accepted_evidence WHERE stage_id=owner_stage_id),'[]'::jsonb)) ELSE '{}'::jsonb END||CASE WHEN p.has_acknowledged_evidence THEN jsonb_build_object('acknowledgedEvidence',COALESCE((SELECT jsonb_agg(evidence_type ORDER BY ordinal) FROM bms.calibration_stage_acknowledgement WHERE stage_id=owner_stage_id),'[]'::jsonb)) ELSE '{}'::jsonb END FROM bms.calibration_stage_structure_presence p WHERE p.stage_id=owner_stage_id),'{}'::jsonb) $$");
		}
	}

	private static void writeStructures(Connection connection,long stageId,JsonObject value)throws SQLException{
		try(var insert=connection.prepareStatement("INSERT INTO bms.calibration_stage_structure_presence(stage_id) VALUES(?) ON CONFLICT DO NOTHING")){insert.setLong(1,stageId);insert.executeUpdate();}
		if(value.has("targets"))writeStructure(connection,stageId,"target",value.get("targets"),TARGET,false,false);
		if(value.has("endpoint"))writeStructure(connection,stageId,"endpoint",value.get("endpoint"),ENDPOINT,false,false);
		if(value.has("perCellState"))writeStructure(connection,stageId,"cell_state",value.get("perCellState"),CELL_STATE,true,true);
		if(value.has("safetyTriggers"))writeStructure(connection,stageId,"safety_trigger",value.get("safetyTriggers"),SAFETY_TRIGGER,true,false);
		if(value.has("newCutoffEndpoints"))writeStructure(connection,stageId,"cutoff_delta",value.get("newCutoffEndpoints"),CUTOFF_DELTA,true,false);
		if(value.has("newSafetyTriggers"))writeStructure(connection,stageId,"safety_delta",value.get("newSafetyTriggers"),SAFETY_DELTA,true,false);

	}
	private static void writeStructure(Connection connection,long stageId,String name,JsonElement value,Field[] fields,boolean many,boolean map)throws SQLException{
		try(var update=connection.prepareStatement("UPDATE bms.calibration_stage_structure_presence SET has_"+name+"=true,"+name+"_null=? WHERE stage_id=?")){update.setBoolean(1,value.isJsonNull());update.setLong(2,stageId);update.executeUpdate();}
		try(var delete=connection.prepareStatement("DELETE FROM bms.calibration_stage_"+name+" WHERE stage_id=?")){delete.setLong(1,stageId);delete.executeUpdate();}
		if(value.isJsonNull())return;
		var entries=new java.util.ArrayList<java.util.Map.Entry<Integer,JsonElement>>();
		if(!many)entries.add(java.util.Map.entry(0,value));
		else if(map){if(!value.isJsonObject())throw new SQLException("Invalid stage cell state","22023");for(var item:value.getAsJsonObject().entrySet())entries.add(java.util.Map.entry(Integer.parseInt(item.getKey()),item.getValue()));}
		else{if(!value.isJsonArray())throw new SQLException("Invalid stage delta list","22023");int index=0;for(var item:value.getAsJsonArray())entries.add(java.util.Map.entry(index++,item));}
		var columns=Arrays.stream(fields).map(Field::column).collect(Collectors.joining(","));var params=Arrays.stream(fields).map(field->"?").collect(Collectors.joining(","));
		try(var insert=connection.prepareStatement("INSERT INTO bms.calibration_stage_"+name+"(stage_id,"+(many?(map?"cell_index,":"ordinal,"):"")+columns+") VALUES(?,"+(many?"?,":"")+params+")")){
			for(var entry:entries){var object=entry.getValue().getAsJsonObject();CalibrationTypedFields.validate(object,fields,Set.of());insert.setLong(1,stageId);int offset=2;if(many)insert.setInt(offset++,entry.getKey());
				for(var i=0;i<fields.length;i++)CalibrationTypedFields.bind(insert,offset+i,object.get(fields[i].name()),fields[i].kind());insert.addBatch();}insert.executeBatch();
		}
	}
}
