package io.openems.edge.bms.service.calibration.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.openems.edge.bms.service.calibration.implement.persistence.CalibrationTypedFields.Field;
import io.openems.edge.bms.service.calibration.implement.persistence.CalibrationTypedFields.Kind;

/** Immutable policy revisions; callers hold the event/process lock and expected-version gate. */
public final class CalibrationProcessPolicyRepository {
	private static final Field[] FIELDS={
		new Field("boostTargetVoltageV","boost_target_voltage_v",Kind.NUMERIC),
		new Field("floatTargetVoltageV","float_target_voltage_v",Kind.NUMERIC),
		new Field("floatVoltageToleranceV","float_voltage_tolerance_v",Kind.NUMERIC),
		new Field("floatCurrentMinA","float_current_min_a",Kind.NUMERIC),
		new Field("floatCurrentMaxA","float_current_max_a",Kind.NUMERIC),
		new Field("floatStableDurationMinutes","float_stable_duration_minutes",Kind.INTEGER),
		new Field("chargeCurrentLimitA","charge_current_limit_a",Kind.NUMERIC),
		new Field("dischargeSamplingIntervalSeconds","evaluation_interval_seconds",Kind.INTEGER),
		new Field("safetyFloorVoltagePerCell","safety_floor_cell_voltage_v",Kind.NUMERIC),
		new Field("maxWrongCurrentDirectionSamples","max_wrong_current_direction_samples",Kind.INTEGER),
		new Field("vocCurrentDeadbandA","voc_current_deadband_a",Kind.NUMERIC)
	};
	private CalibrationProcessPolicyRepository(){ }

	public static void migrate(Connection connection)throws SQLException{
		try(var sql=connection.createStatement()){
			sql.execute("CREATE TABLE IF NOT EXISTS bms.calibration_process_policy(calibration_process_id BIGINT NOT NULL REFERENCES bms.calibration_process(id),policy_revision BIGINT NOT NULL CHECK(policy_revision>0),"+CalibrationTypedFields.definitions(FIELDS)+",created_at TIMESTAMPTZ NOT NULL DEFAULT now(),created_by UUID REFERENCES bms.auth_user(id),change_reason TEXT,PRIMARY KEY(calibration_process_id,policy_revision),CHECK(float_current_min_a>=0 AND float_current_max_a>=float_current_min_a),CHECK(charge_current_limit_a>0),CHECK(voc_current_deadband_a>=0),CHECK(evaluation_interval_seconds>0),CHECK(safety_floor_cell_voltage_v>0))");
			sql.execute("ALTER TABLE bms.calibration_process ADD COLUMN IF NOT EXISTS current_policy_revision BIGINT NOT NULL DEFAULT 1,ADD COLUMN IF NOT EXISTS completion_reason TEXT");
			boolean legacy;
			try(var row=sql.executeQuery("SELECT 1 FROM information_schema.columns WHERE table_schema='bms' AND table_name='calibration_process' AND column_name='properties'")){legacy=row.next();}
			if(legacy)try(var query=connection.prepareStatement("SELECT id,properties FROM bms.calibration_process ORDER BY id");var row=query.executeQuery()){
				while(row.next()){
					var object=JsonParser.parseString(row.getString(2)).getAsJsonObject().deepCopy();
					if(object.has("completionReason")&&!object.get("completionReason").isJsonNull()) {
						var reason=object.get("completionReason");if(!reason.isJsonPrimitive()||!reason.getAsJsonPrimitive().isString())throw new SQLException("Invalid process completion reason","22023");
						try(var update=connection.prepareStatement("UPDATE bms.calibration_process SET completion_reason=? WHERE id=? AND (completion_reason IS NULL OR completion_reason=?)")){update.setString(1,reason.getAsString());update.setLong(2,row.getLong(1));update.setString(3,reason.getAsString());if(update.executeUpdate()!=1)throw new SQLException("Conflicting process completion reason","22023");}
					}
					for(var key:Set.of("checkpoint","latestMeasurement","blockers","recommendation","completionReason"))object.remove(key);
					long revision=object.has("policyRevision")?object.get("policyRevision").getAsLong():1;
					importPolicy(connection,row.getLong(1),revision,object);
					try(var update=connection.prepareStatement("UPDATE bms.calibration_process SET current_policy_revision=? WHERE id=?")){update.setLong(1,revision);update.setLong(2,row.getLong(1));update.executeUpdate();}
				}
			}
			sql.execute("CREATE OR REPLACE FUNCTION bms.calibration_process_properties(owner_process_id BIGINT) RETURNS jsonb LANGUAGE sql STABLE AS $$ SELECT jsonb_strip_nulls("+CalibrationTypedFields.projection(FIELDS,"policy")+"||jsonb_build_object('policyRevision',policy.policy_revision,'completionReason',process.completion_reason)) FROM bms.calibration_process process JOIN bms.calibration_process_policy policy ON policy.calibration_process_id=process.id AND policy.policy_revision=process.current_policy_revision WHERE process.id=owner_process_id $$");
			sql.execute("""
				CREATE OR REPLACE FUNCTION bms.reject_calibration_policy_mutation() RETURNS trigger AS $$
				BEGIN
					IF TG_OP='DELETE' AND EXISTS(SELECT 1 FROM bms.calibration_process p JOIN bms.calibration_event e ON e.id=p.calibration_event_id
						WHERE p.id=OLD.calibration_process_id AND e.status='DRAFT'
						AND COALESCE(current_setting('bms.calibration.delete_draft_event_id',true)=e.id::text,false)) THEN RETURN OLD; END IF;
					RAISE EXCEPTION 'calibration policy revisions are immutable' USING ERRCODE='55000';
				END $$ LANGUAGE plpgsql
				""");
			sql.execute("DROP TRIGGER IF EXISTS calibration_process_policy_immutable ON bms.calibration_process_policy");
			sql.execute("CREATE TRIGGER calibration_process_policy_immutable BEFORE UPDATE OR DELETE ON bms.calibration_process_policy FOR EACH ROW EXECUTE FUNCTION bms.reject_calibration_policy_mutation()");
		}
	}

	public static void importPolicy(Connection connection,long processId,long revision,JsonObject value)throws SQLException{
		CalibrationTypedFields.validate(value,FIELDS,Set.of("policyRevision","completionReason"));
		if(revision<1)throw new SQLException("Invalid policy revision","22023");
		var columns=Arrays.stream(FIELDS).map(Field::column).collect(Collectors.joining(","));
		var parameters=Arrays.stream(FIELDS).map(field->"?").collect(Collectors.joining(","));
		try(var insert=connection.prepareStatement("INSERT INTO bms.calibration_process_policy(calibration_process_id,policy_revision,"+columns+") VALUES(?,?,"+parameters+") ON CONFLICT DO NOTHING")){
			insert.setLong(1,processId);insert.setLong(2,revision);
			for(var i=0;i<FIELDS.length;i++)CalibrationTypedFields.bind(insert,i+3,value.get(FIELDS[i].name()),FIELDS[i].kind());
			if(insert.executeUpdate()==0){
				try(var query=connection.prepareStatement("SELECT "+CalibrationTypedFields.projection(FIELDS,"policy")+" FROM bms.calibration_process_policy policy WHERE calibration_process_id=? AND policy_revision=?")){
					query.setLong(1,processId);query.setLong(2,revision);try(var row=query.executeQuery()){
						row.next();var existing=JsonParser.parseString(row.getString(1)).getAsJsonObject();
						for(var field:FIELDS){var expected=value.get(field.name());var actual=existing.get(field.name());
							if(expected==null)expected=com.google.gson.JsonNull.INSTANCE;
							if(!expected.equals(actual))throw new SQLException("Conflicting calibration policy revision "+processId+":"+revision,"22023");}
					}
				}
			}
		}
	}

	public static long replaceCurrent(Connection connection,long processId,JsonObject value)throws SQLException{
		long current;
		try(var query=connection.prepareStatement("SELECT current_policy_revision FROM bms.calibration_process WHERE id=? FOR UPDATE")){
			query.setLong(1,processId);try(var row=query.executeQuery()){if(!row.next())throw new SQLException("Calibration process not found");current=row.getLong(1);}
		}
		boolean exists;
		try(var query=connection.prepareStatement("SELECT 1 FROM bms.calibration_process_policy WHERE calibration_process_id=? AND policy_revision=?")){
			query.setLong(1,processId);query.setLong(2,current);try(var row=query.executeQuery()){exists=row.next();}
		}
		long requested=value.has("policyRevision")?value.get("policyRevision").getAsLong():current;
		long next=exists?Math.max(current+1,requested):Math.max(current,requested);
		importPolicy(connection,processId,next,value);
		try(var update=connection.prepareStatement("UPDATE bms.calibration_process SET current_policy_revision=?,updated_at=now() WHERE id=?")){update.setLong(1,next);update.setLong(2,processId);update.executeUpdate();}
		value.addProperty("policyRevision",next);return next;
	}

	public static void mergeCurrent(Connection connection,long processId,JsonObject changes)throws SQLException{
		JsonObject merged;
		try(var query=connection.prepareStatement("SELECT bms.calibration_process_properties(?)")){query.setLong(1,processId);try(var row=query.executeQuery()){row.next();merged=JsonParser.parseString(row.getString(1)).getAsJsonObject();}}
		changes.entrySet().forEach(entry->merged.add(entry.getKey(),entry.getValue()));replaceCurrent(connection,processId,merged);
	}
}
