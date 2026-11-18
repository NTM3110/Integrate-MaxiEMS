package io.openems.edge.bms.service.calibration.implement.persistence;

import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;

import org.junit.Assume;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;

import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ManualEvidenceCommand;

public class R3RecoveryFloatReviewPostgresTest {

	@Test
	public void onlyTheCurrentCompletedAttemptWithFreshCompleteResistanceCanBeReviewed() throws SQLException {
		var url = System.getenv("BMS_R3_TEST_POSTGRES_URL");
		Assume.assumeTrue("Disposable R3 PostgreSQL fixture required", url != null && !url.isBlank());
		var source = new PGSimpleDataSource();
		source.setUrl(url);
		source.setUser(System.getenv("BMS_R3_TEST_POSTGRES_USER"));
		source.setPassword(System.getenv("BMS_R3_TEST_POSTGRES_PASSWORD"));
		try (var connection = source.getConnection(); var statement = connection.createStatement()) {
			try (var rows = statement.executeQuery("SELECT current_database()")) {
				assertTrue(rows.next());
				assertTrue(rows.getString(1).startsWith("bms_test_r3_"));
			}
			connection.setAutoCommit(false);
			try {
				seed(connection);
				assertThrows(IllegalArgumentException.class, () -> review(connection, null));
				assertThrows(IllegalArgumentException.class, () -> review(connection, 9230L));
				assertThrows(IllegalArgumentException.class, () -> review(connection, 9231L));
				statement.executeUpdate("UPDATE bms.measurement_cell SET measured_at_epoch_ms=1 WHERE measurement_id=9231");
				assertThrows(IllegalArgumentException.class, () -> review(connection, 9231L));
				statement.executeUpdate("""
						UPDATE bms.measurement_cell
						SET measured_at_epoch_ms=(SELECT floor(extract(epoch from measured_at) * 1000) FROM bms.measurement WHERE id=9231),
						    resistance_uohm=575 WHERE measurement_id=9231
						""");
				review(connection, 9231L);
				statement.executeUpdate("UPDATE bms.calibration_run SET state='ACTIVE' WHERE id=9222");
				assertThrows(IllegalArgumentException.class, () -> review(connection, 9231L));
			} finally {
				connection.rollback();
			}
		}
	}

	private static void review(Connection connection, Long sampleId) throws SQLException {
		CalibrationEventStore.requireR3RecoveryFloatSample(connection, 9211, 9220, new ManualEvidenceCommand(
				9201, 9211, 1, "CELL_RESISTANCE_SAMPLE_REVIEWED", "PASS", null, null, null,
				null, null, null, null, null, null, sampleId), 1, 120);
	}

	private static void seed(Connection connection) throws SQLException {
		try (var statement = connection.createStatement()) {
			statement.execute("""
					INSERT INTO bms.battery_string (id,string_key,alarm_mode,alarm_low_cell_deviation_fraction,
					    alarm_high_cell_deviation_fraction,alarm_battery_voltage_low_v,alarm_battery_voltage_high_v,
					    alarm_resistance_baseline_multiplier,alarm_cell_temperature_above_average_c,
					    alarm_cell_temperature_above_ambient_c,alarm_float_current_baseline_multiplier,
					    alarm_charge_overcurrent_capacity_fraction,alarm_low_soc_pct,alarm_high_ambient_temperature_c,
					    alarm_midpoint_imbalance_v,baseline_selection_epoch,config_epoch,alarm_policy_epoch,config_present)
					VALUES ('00000000-0000-0000-0000-000000009200','recovery-review-fixture','DEFAULT',
					    0.15,0.15,2,3,1.3,10,10,2,0.2,30,50,1,0,1,1,false);
					INSERT INTO bms.audit_action (id,recorded_at,actor_kind,actor_name_at_action,command_code,outcome)
					VALUES (9200,now(),'SYSTEM','Test','CREATE_STRING','SUCCESS');
					INSERT INTO bms.battery_string_config_version (id,string_id,version_number,created_at,action_id,
					    display_name,cell_count,string_index,soc_checkpoint_policy,float_voltage_tolerance_v,
					    boost_voltage_tolerance_v,source_config_epoch)
					VALUES (9200,'00000000-0000-0000-0000-000000009200',1,now(),9200,'Test',1,9200,'NONE',0,0,1);
					INSERT INTO bms.calibration_event (id,string_id,event_type,status,event_version,measurement_revision,
					    created_at,string_key_at_create,cell_count,rated_capacity_ah,capacity_reference_ah,
					    cutoff_cell_v,float_cell_v,boost_cell_v,float_temp_coefficient_mv,boost_temp_coefficient_mv,
					    current_direction,mapping_version,deadband_a,initial_float_limit_a,periodic_float_limit_a,
					    float_overcurrent_reference_a,charge_current_limit_a,sample_interval_s,freshness_s,discharge_method,
					    endpoint_mode,voltage_floor_policy,float_stable_minutes,float_tolerance_string_v,
					    float_current_min_a,float_current_max_a,safety_floor_cell_v)
					VALUES (9201,'00000000-0000-0000-0000-000000009200','INITIAL_BASELINE','ACTIVE',1,2,
					    now(),'recovery-review-fixture',1,100,100,1.8,2.3,2.5,-3.3,-5,'POSITIVE',1,0.2,0.1,0.2,
					    0.3,20,10,120,'C10','FULL_CUTOFF','MANUFACTURER_APPROVED_FLOOR_V1',60,1,0,0.1,1.7);
					INSERT INTO bms.calibration_step (id,step_kind,event_id,parent_stage_id,step_type,step_order)
					VALUES (9211,'STAGE',9201,null,'POST_RECHARGE_FLOAT',0),
					    (9212,'PROCESS',null,9211,'RECOVERY_FLOAT_STABILIZATION',0);
					INSERT INTO bms.calibration_run (id,step_id,parent_stage_run_id,attempt_number,state,execution_epoch,
					    started_at,finished_at,included_in_report)
					VALUES (9220,9211,null,1,'ACTIVE',1,now()-interval '10 min',null,false),
					    (9221,9212,9220,1,'COMPLETED',1,now()-interval '5 min',now()-interval '4 min',false),
					    (9222,9212,9220,2,'COMPLETED',1,now()-interval '3 min',now()-interval '1 min',true);
					UPDATE bms.calibration_step SET current_run_id=9222 WHERE id=9212;
					INSERT INTO bms.measurement (id,string_id,source_generation,source_sequence,measured_at,
					    mapping_version,quality_code,stale,current_quality,domain_current_a,config_version_id)
					VALUES (9230,'00000000-0000-0000-0000-000000009200','00000000-0000-0000-0000-000000009200',
					        1,now()-interval '4 min 30 sec',1,'VALID',false,'FRESH',-0.05,9200),
					    (9231,'00000000-0000-0000-0000-000000009200','00000000-0000-0000-0000-000000009200',
					        2,now()-interval '2 min',1,'VALID',false,'FRESH',-0.05,9200);
					INSERT INTO bms.measurement_cell (measurement_id,cell_index,quality_code,voltage_v,measured_at_epoch_ms)
					SELECT id,1,'FRESH',2.3,floor(extract(epoch from measured_at) * 1000)
					FROM bms.measurement WHERE id=9231;
					INSERT INTO bms.measurement_use (id,run_id,measurement_id,measurement_revision,selected_at,quality,purpose)
					VALUES (9230,9221,9230,1,now(),'VALID','CALIBRATION'),
					    (9231,9222,9231,2,now(),'VALID','CALIBRATION');
					INSERT INTO bms.measurement_reason (use_id,ordinal,reason_code)
					VALUES (9230,1,'FINAL_SNAPSHOT'),(9231,1,'FINAL_SNAPSHOT');
					""");
		}
	}
}
