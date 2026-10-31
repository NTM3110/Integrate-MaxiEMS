package io.openems.edge.bms.service.calibration.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/** Protects typed children as rigorously as the historical event/stage parents. */
public final class CalibrationTypedGuards {
	private CalibrationTypedGuards() { }

	/** Install only after all legacy backfills have been validated, before committing cutover. */
	public static void install(Connection connection) throws SQLException {
		if (connection.getAutoCommit()) throw new SQLException("Typed calibration guards require a transaction");
		try (var sql = connection.createStatement()) {
			sql.execute("""
				CREATE OR REPLACE FUNCTION bms.calibration_abort_is_authorized(owner_stage BIGINT) RETURNS boolean LANGUAGE sql STABLE AS $$
				 SELECT EXISTS(SELECT 1 FROM bms.calibration_stage s JOIN bms.calibration_event e ON e.id=s.calibration_event_id
				 WHERE s.id=owner_stage AND e.current_stage_id=s.id AND e.closed_at IS NULL AND e.status<>'DRAFT'
				 AND current_setting('bms.calibration.abort_event_id',true)=e.id::text
				 AND current_setting('bms.calibration.abort_stage_id',true)=s.id::text
				 AND NULLIF(current_setting('bms.calibration.abort_actor_id',true),'') IS NOT NULL)
				$$
				""");
			sql.execute("""
				CREATE OR REPLACE FUNCTION bms.assert_calibration_stage_mutable(owner_stage BIGINT) RETURNS void LANGUAGE plpgsql AS $$
				DECLARE event_id BIGINT; stage_state TEXT; stage_order INTEGER; event_status TEXT; event_closed TIMESTAMPTZ;
				BEGIN
					SELECT s.calibration_event_id INTO event_id FROM bms.calibration_stage s WHERE s.id=owner_stage;
					IF event_id IS NULL THEN RAISE EXCEPTION 'calibration stage owner is missing' USING ERRCODE='23503'; END IF;
					SELECT e.status,e.closed_at INTO event_status,event_closed FROM bms.calibration_event e WHERE e.id=event_id FOR UPDATE;
					SELECT s.state,s.stage_order INTO stage_state,stage_order FROM bms.calibration_stage s WHERE s.id=owner_stage FOR UPDATE;
					IF event_closed IS NOT NULL THEN RAISE EXCEPTION 'closed calibration children are immutable' USING ERRCODE='55000'; END IF;
					IF stage_state IN ('COMPLETED','SKIPPED','FAILED') AND NOT COALESCE(
						current_setting('bms.calibration.redo_event_id',true)=event_id::text
						AND stage_order>=NULLIF(current_setting('bms.calibration.redo_stage_order',true),'')::integer,false) THEN
						RAISE EXCEPTION 'terminal calibration children are immutable' USING ERRCODE='55000';
					END IF;
				END $$
				""");
			sql.execute("""
				CREATE OR REPLACE FUNCTION bms.guard_calibration_typed_stage_child() RETURNS trigger LANGUAGE plpgsql AS $$
				DECLARE owner_id BIGINT; BEGIN
					owner_id:=CASE WHEN TG_OP='DELETE' THEN OLD.stage_id ELSE NEW.stage_id END;
					PERFORM bms.assert_calibration_stage_mutable(owner_id);
					IF TG_OP='UPDATE' AND OLD.stage_id<>NEW.stage_id THEN RAISE EXCEPTION 'calibration child owner cannot change' USING ERRCODE='55000'; END IF;
					IF TG_OP='DELETE' THEN RETURN OLD; END IF; RETURN NEW;
				END $$
				""");
			for (var table : List.of("calibration_stage_observation", "calibration_stage_blocker",
					"calibration_stage_accepted_evidence", "calibration_stage_target", "calibration_stage_endpoint",
					"calibration_stage_cell_state", "calibration_stage_safety_trigger", "calibration_stage_cutoff_delta",
					"calibration_stage_safety_delta")) {
				trigger(sql, table, "bms.guard_calibration_typed_stage_child()", "INSERT OR UPDATE OR DELETE");
			}
			// ABORT changes the current stage's acceptance fields even when the stage
			// was already terminal. It never authorizes rewriting its observations.
			sql.execute("""
				CREATE OR REPLACE FUNCTION bms.guard_calibration_stage_acceptance() RETURNS trigger LANGUAGE plpgsql AS $$
				DECLARE owner_id BIGINT; permitted BOOLEAN:=false;
				BEGIN
				 owner_id:=CASE WHEN TG_OP='DELETE' THEN OLD.stage_id ELSE NEW.stage_id END;
				 IF TG_OP='UPDATE' AND OLD.stage_id<>NEW.stage_id THEN RAISE EXCEPTION 'calibration child owner cannot change' USING ERRCODE='55000'; END IF;
				 IF bms.calibration_abort_is_authorized(owner_id) THEN
				  IF TG_TABLE_NAME='calibration_stage_settings' AND TG_OP<>'DELETE' THEN
				   permitted:=NEW.accepted_action='ABORT_EVENT' AND NEW.has_accepted_action AND NEW.has_accepted_reason;
				   IF TG_OP='UPDATE' THEN
				    permitted:=permitted AND (to_jsonb(NEW)-ARRAY['accepted_action','accepted_reason','has_accepted_action','has_accepted_reason'])
				     IS NOT DISTINCT FROM (to_jsonb(OLD)-ARRAY['accepted_action','accepted_reason','has_accepted_action','has_accepted_reason']);
				   ELSE
				    permitted:=permitted AND NEW.attempt_number IS NULL AND NEW.demo_time_scale_factor IS NULL
				     AND NEW.evaluation_interval_seconds IS NULL AND NEW.safety_floor_cell_voltage_v IS NULL
				     AND NEW.max_wrong_current_direction_samples IS NULL AND NEW.manual_evidence_recorded IS NULL
				     AND NOT(NEW.has_attempt_number OR NEW.has_demo_time_scale_factor OR NEW.has_evaluation_interval_seconds
				      OR NEW.has_safety_floor_cell_voltage_v OR NEW.has_max_wrong_current_direction_samples OR NEW.has_manual_evidence_recorded);
				   END IF;
				  ELSIF TG_TABLE_NAME='calibration_stage_structure_presence' AND TG_OP<>'DELETE' THEN
				   permitted:=NEW.has_acknowledged_evidence;
				   IF TG_OP='UPDATE' THEN
				    permitted:=permitted AND (to_jsonb(NEW)-'has_acknowledged_evidence') IS NOT DISTINCT FROM (to_jsonb(OLD)-'has_acknowledged_evidence');
				   ELSE
				    permitted:=permitted AND NOT(NEW.has_target OR NEW.target_null OR NEW.has_endpoint OR NEW.endpoint_null
				     OR NEW.has_cell_state OR NEW.cell_state_null OR NEW.has_safety_trigger OR NEW.safety_trigger_null
				     OR NEW.has_cutoff_delta OR NEW.cutoff_delta_null OR NEW.has_safety_delta OR NEW.safety_delta_null OR NEW.has_manual_evidence_types);
				   END IF;
				  ELSIF TG_TABLE_NAME='calibration_stage_acknowledgement' THEN
				   permitted:=TG_OP IN('INSERT','DELETE');
				  END IF;
				 END IF;
				 IF NOT COALESCE(permitted,false) THEN PERFORM bms.assert_calibration_stage_mutable(owner_id); END IF;
				 IF TG_OP='DELETE' THEN RETURN OLD; END IF; RETURN NEW;
				END $$
				""");
			for(var table:List.of("calibration_stage_settings","calibration_stage_structure_presence","calibration_stage_acknowledgement"))
				trigger(sql,table,"bms.guard_calibration_stage_acceptance()","INSERT OR UPDATE OR DELETE");
			sql.execute("""
				CREATE OR REPLACE FUNCTION bms.assert_calibration_runtime_mutable(owner_runtime BIGINT) RETURNS void LANGUAGE plpgsql AS $$
				DECLARE owner_stage BIGINT; runtime_attempt INTEGER; current_attempt INTEGER;
				BEGIN
					SELECT calibration_stage_id,stage_attempt_number INTO owner_stage,runtime_attempt FROM bms.calibration_runtime WHERE id=owner_runtime;
					IF owner_stage IS NULL THEN RAISE EXCEPTION 'calibration runtime owner missing' USING ERRCODE='23503'; END IF;
					PERFORM bms.assert_calibration_stage_mutable(owner_stage);
					SELECT attempt_number INTO current_attempt FROM bms.calibration_stage_settings WHERE stage_id=owner_stage;
					IF runtime_attempt<>COALESCE(current_attempt,0) THEN RAISE EXCEPTION 'historical runtime attempt is immutable' USING ERRCODE='55000'; END IF;
				END $$
				""");
			sql.execute("""
				CREATE OR REPLACE FUNCTION bms.guard_calibration_runtime_child() RETURNS trigger LANGUAGE plpgsql AS $$
				BEGIN
					PERFORM bms.assert_calibration_runtime_mutable(CASE WHEN TG_OP='DELETE' THEN OLD.runtime_id ELSE NEW.runtime_id END);
					IF TG_OP='UPDATE' AND OLD.runtime_id<>NEW.runtime_id THEN RAISE EXCEPTION 'runtime child owner cannot change' USING ERRCODE='55000'; END IF;
					IF TG_OP='DELETE' THEN RETURN OLD; END IF; RETURN NEW;
				END $$
				""");
			for (var table : List.of("calibration_discharge_checkpoint", "calibration_runtime_measurement",
					"calibration_runtime_cell", "calibration_discharge_cell_state",
					"calibration_discharge_safety_trigger", "calibration_runtime_blocker")) {
				trigger(sql, table, "bms.guard_calibration_runtime_child()", "INSERT OR UPDATE OR DELETE");
			}
			sql.execute("""
				CREATE OR REPLACE FUNCTION bms.guard_calibration_runtime_parent() RETURNS trigger LANGUAGE plpgsql AS $$
				DECLARE owner_stage BIGINT; actual_attempt INTEGER; BEGIN
					owner_stage:=CASE WHEN TG_OP='DELETE' THEN OLD.calibration_stage_id ELSE NEW.calibration_stage_id END;
					PERFORM bms.assert_calibration_stage_mutable(owner_stage);
					IF TG_OP='UPDATE' AND (OLD.calibration_stage_id,OLD.stage_attempt_number,OLD.calibration_process_id,OLD.attempt_number,OLD.monitor_kind)
						IS DISTINCT FROM (NEW.calibration_stage_id,NEW.stage_attempt_number,NEW.calibration_process_id,NEW.attempt_number,NEW.monitor_kind) THEN
						RAISE EXCEPTION 'runtime ownership and monitor kind are immutable' USING ERRCODE='55000'; END IF;
					SELECT attempt_number INTO actual_attempt FROM bms.calibration_stage_settings WHERE stage_id=owner_stage;
					IF TG_OP<>'DELETE' AND NEW.stage_attempt_number<>COALESCE(actual_attempt,0) THEN RAISE EXCEPTION 'stale runtime stage attempt' USING ERRCODE='55000'; END IF;
					IF TG_OP='DELETE' THEN RETURN OLD; END IF; RETURN NEW;
				END $$
				""");
			trigger(sql,"calibration_runtime","bms.guard_calibration_runtime_parent()","INSERT OR UPDATE OR DELETE");
			sql.execute("""
				CREATE OR REPLACE FUNCTION bms.guard_calibration_policy_insert() RETURNS trigger LANGUAGE plpgsql AS $$
				DECLARE owner_stage BIGINT; BEGIN
					SELECT calibration_stage_id INTO owner_stage FROM bms.calibration_process WHERE id=NEW.calibration_process_id;
					PERFORM bms.assert_calibration_stage_mutable(owner_stage); RETURN NEW;
				END $$
				""");
			trigger(sql,"calibration_process_policy","bms.guard_calibration_policy_insert()","INSERT");
			sql.execute("""
				CREATE OR REPLACE FUNCTION bms.guard_calibration_configuration_insert() RETURNS trigger LANGUAGE plpgsql AS $$
				BEGIN
					IF NOT EXISTS(SELECT 1 FROM bms.calibration_event e WHERE e.id=NEW.event_id AND e.closed_at IS NULL AND e.status='DRAFT') THEN
						RAISE EXCEPTION 'configuration can only be created for a draft event' USING ERRCODE='55000'; END IF; RETURN NEW;
				END $$
				""");
			trigger(sql,"calibration_event_configuration","bms.guard_calibration_configuration_insert()","INSERT");
			sql.execute("""
				CREATE OR REPLACE FUNCTION bms.guard_calibration_process_parent() RETURNS trigger LANGUAGE plpgsql AS $$
				DECLARE owner_stage BIGINT; owner_event BIGINT; order_number INTEGER;
				BEGIN
					owner_stage:=CASE WHEN TG_OP='DELETE' THEN OLD.calibration_stage_id ELSE NEW.calibration_stage_id END;
					PERFORM bms.assert_calibration_stage_mutable(owner_stage);
					IF TG_OP='UPDATE' AND (OLD.calibration_event_id,OLD.calibration_stage_id,OLD.process_type,OLD.process_order)
					 IS DISTINCT FROM (NEW.calibration_event_id,NEW.calibration_stage_id,NEW.process_type,NEW.process_order) THEN
					 RAISE EXCEPTION 'calibration process identity cannot change' USING ERRCODE='55000'; END IF;
					IF TG_OP='UPDATE' AND OLD.state IN ('COMPLETED','FAILED') THEN
					 SELECT calibration_event_id,stage_order INTO owner_event,order_number FROM bms.calibration_stage WHERE id=owner_stage;
					 IF NOT COALESCE(current_setting('bms.calibration.redo_event_id',true)=owner_event::text AND order_number>=NULLIF(current_setting('bms.calibration.redo_stage_order',true),'')::integer,false) THEN
					  RAISE EXCEPTION 'completed process is immutable' USING ERRCODE='55000'; END IF;
					END IF;
					IF TG_OP='DELETE' THEN RETURN OLD; END IF;RETURN NEW;
				END $$
				""");
			trigger(sql,"calibration_process","bms.guard_calibration_process_parent()","INSERT OR UPDATE OR DELETE");
			sql.execute("""
				CREATE OR REPLACE FUNCTION bms.guard_calibration_discharge_scalar() RETURNS trigger LANGUAGE plpgsql AS $$
				DECLARE process_key BIGINT; row_attempt INTEGER; current_attempt INTEGER; owner_stage BIGINT; process_state TEXT;
				BEGIN
					process_key:=CASE WHEN TG_OP='DELETE' THEN OLD.calibration_process_id ELSE NEW.calibration_process_id END;
					row_attempt:=CASE WHEN TG_OP='DELETE' THEN OLD.attempt_number ELSE NEW.attempt_number END;
					SELECT calibration_stage_id,attempt_number,state INTO owner_stage,current_attempt,process_state FROM bms.calibration_process WHERE id=process_key;
					PERFORM bms.assert_calibration_stage_mutable(owner_stage);
					IF row_attempt<>current_attempt OR process_state IN ('COMPLETED','FAILED') THEN RAISE EXCEPTION 'historical discharge runtime is immutable' USING ERRCODE='55000'; END IF;
					IF TG_OP='UPDATE' AND (OLD.calibration_process_id,OLD.attempt_number) IS DISTINCT FROM (NEW.calibration_process_id,NEW.attempt_number) THEN RAISE EXCEPTION 'discharge runtime owner cannot change' USING ERRCODE='55000'; END IF;
					IF TG_OP='UPDATE' AND OLD.safety_state<>'CLEAR' THEN
					 IF (OLD.raw_used_ah,OLD.official_used_ah,OLD.frozen_used_ah,OLD.safety_triggered_at) IS DISTINCT FROM (NEW.raw_used_ah,NEW.official_used_ah,NEW.frozen_used_ah,NEW.safety_triggered_at)
					  OR NOT(NEW.safety_state=OLD.safety_state OR OLD.safety_state='LATCHED' AND NEW.safety_state='STOP_CONFIRMED') THEN
					  RAISE EXCEPTION 'latched discharge evidence cannot change' USING ERRCODE='55000'; END IF;
					END IF;
					IF TG_OP='DELETE' THEN RETURN OLD; END IF;RETURN NEW;
				END $$
				""");
			trigger(sql,"calibration_discharge_runtime","bms.guard_calibration_discharge_scalar()","INSERT OR UPDATE OR DELETE");

			// A deferred check sees the complete replacement, not a half-written subtype.
			sql.execute("""
				CREATE OR REPLACE FUNCTION bms.check_calibration_runtime_subtype() RETURNS trigger LANGUAGE plpgsql AS $$
				DECLARE runtime_key BIGINT; owner bms.calibration_runtime%ROWTYPE; subtype_count INTEGER;
				BEGIN
					IF TG_TABLE_NAME='calibration_runtime' THEN runtime_key:=CASE WHEN TG_OP='DELETE' THEN OLD.id ELSE NEW.id END;
					ELSE runtime_key:=CASE WHEN TG_OP='DELETE' THEN OLD.runtime_id ELSE NEW.runtime_id END; END IF;
					SELECT * INTO owner FROM bms.calibration_runtime WHERE id=runtime_key; IF NOT FOUND THEN RETURN NULL; END IF;
					IF (EXISTS(SELECT 1 FROM bms.calibration_discharge_checkpoint WHERE runtime_id=runtime_key))
					 IS DISTINCT FROM (owner.monitor_kind='DISCHARGE' AND owner.checkpoint_present) THEN
					 RAISE EXCEPTION 'runtime discharge checkpoint mismatch' USING ERRCODE='23514'; END IF; RETURN NULL;
				END $$
				""");
			for(var table:List.of("calibration_runtime","calibration_discharge_checkpoint")) {
				sql.execute("DROP TRIGGER IF EXISTS "+table+"_subtype ON bms."+table);
				sql.execute("CREATE CONSTRAINT TRIGGER "+table+"_subtype AFTER INSERT OR UPDATE OR DELETE ON bms."+table+" DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION bms.check_calibration_runtime_subtype()");
			}
		}
	}

	private static void trigger(java.sql.Statement sql,String table,String function,String events)throws SQLException {
		sql.execute("DROP TRIGGER IF EXISTS "+table+"_typed_guard ON bms."+table);
		sql.execute("CREATE TRIGGER "+table+"_typed_guard BEFORE "+events+" ON bms."+table+" FOR EACH ROW EXECUTE FUNCTION "+function);
	}
}
