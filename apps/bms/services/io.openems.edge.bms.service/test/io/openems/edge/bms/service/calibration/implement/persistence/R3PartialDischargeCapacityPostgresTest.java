package io.openems.edge.bms.service.calibration.implement.persistence;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;

import org.junit.Assume;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;

public class R3PartialDischargeCapacityPostgresTest {

	@Test
	public void publishedReportUsesExactFrozenCurveDespiteDifferentActiveBaseline() throws SQLException {
		var url = System.getenv("BMS_R3_TEST_POSTGRES_URL");
		Assume.assumeTrue("Fresh R3 PostgreSQL fixture required", url != null && !url.isBlank());
		var source = new PGSimpleDataSource();
		source.setUrl(url);
		source.setUser(System.getenv("BMS_R3_TEST_POSTGRES_USER"));
		source.setPassword(System.getenv("BMS_R3_TEST_POSTGRES_PASSWORD"));

		try (var connection = source.getConnection(); var query = connection.createStatement()) {
			try (var rows = query.executeQuery("SELECT current_database()")) {
				assertTrue(rows.next());
				assertTrue("Use a disposable R3 database", rows.getString(1).startsWith("bms_test_r3_"));
			}
			connection.setAutoCommit(false);
			try {
				insertReportFixture(connection);
				var report = CalibrationEventStore.historyR3(connection, 9_103).report().data().getAsJsonObject();
				var result = report.getAsJsonObject("remainingCapacityEstimate");
				assertEquals("ESTIMATED", result.get("status").getAsString());
				assertEquals(9_121, result.get("baselineRunId").getAsLong());
				assertEquals(9_132, result.get("sampleId").getAsLong());
				assertEquals(62.5, result.get("remainingCapacityAh").getAsDouble(), 1e-9);
				assertEquals(112.5, result.get("minimumEstimatedSohPct").getAsDouble(), 1e-9);
				var discharge = report.getAsJsonObject("dischargeResult");
				assertEquals(50.0, discharge.get("rawUsedAh").getAsDouble(), 0);
				assertTrue(discharge.get("correctedUsedAh").isJsonNull());
			} finally {
				connection.rollback();
			}
		}
	}

	private static void insertReportFixture(Connection connection) throws SQLException {
		try (var query = connection.createStatement()) {
			query.execute("""
					INSERT INTO bms.battery_string (id,string_key,alarm_mode,
					    alarm_low_cell_deviation_fraction,alarm_high_cell_deviation_fraction,alarm_battery_voltage_low_v,
					    alarm_battery_voltage_high_v,alarm_resistance_baseline_multiplier,alarm_cell_temperature_above_average_c,
					    alarm_cell_temperature_above_ambient_c,alarm_float_current_baseline_multiplier,
					    alarm_charge_overcurrent_capacity_fraction,alarm_low_soc_pct,alarm_high_ambient_temperature_c,
					    alarm_midpoint_imbalance_v,baseline_selection_epoch,config_epoch,alarm_policy_epoch,config_present)
					VALUES ('00000000-0000-0000-0000-000000009100','partial-discharge-fixture','DEFAULT',
					    0.15,0.15,2,3,1.3,10,10,2,0.2,30,50,1,0,1,1,false);
					INSERT INTO bms.audit_action (id,recorded_at,actor_kind,actor_name_at_action,command_code,outcome)
					VALUES (9100,now(),'SYSTEM','Test','CREATE_STRING','SUCCESS'),
					    (9101,now(),'SYSTEM','Test','CLOSE_EVENT','SUCCESS');
					INSERT INTO bms.battery_string_config_version (id,string_id,version_number,created_at,action_id,
					    display_name,cell_count,string_index,soc_checkpoint_policy,float_voltage_tolerance_v,
					    boost_voltage_tolerance_v,source_config_epoch)
					VALUES (9100,'00000000-0000-0000-0000-000000009100',1,now(),9100,'Test',1,9100,'NONE',0,0,1);
					INSERT INTO bms.calibration_event (id,string_id,event_type,status,event_version,measurement_revision,
					    created_at,closed_at,string_key_at_create,cell_count,rated_capacity_ah,capacity_reference_ah,
					    cutoff_cell_v,float_cell_v,boost_cell_v,float_temp_coefficient_mv,boost_temp_coefficient_mv,
					    current_direction,mapping_version,deadband_a,initial_float_limit_a,periodic_float_limit_a,
					    float_overcurrent_reference_a,charge_current_limit_a,sample_interval_s,freshness_s,discharge_method,
					    endpoint_mode,target_dod_pct,voltage_floor_policy,float_stable_minutes,float_tolerance_string_v,
					    float_current_min_a,float_current_max_a,safety_floor_cell_v)
					SELECT id,'00000000-0000-0000-0000-000000009100',kind,'COMPLETED',1,1,now(),now(),
					    'partial-discharge-fixture',1,100,100,1.8,2.3,2.5,-3.3,-5,'POSITIVE',1,0.2,0.1,0.2,
					    0.3,20,10,60,method,mode,target,'MANUFACTURER_APPROVED_FLOOR_V1',60,1,0,0.1,1.7
					FROM (VALUES (9101,'INITIAL_BASELINE','C10','FULL_CUTOFF',null),
					    (9102,'INITIAL_BASELINE','C10','FULL_CUTOFF',null),
					    (9103,'SIX_MONTH_INSPECTION','PERIODIC','PARTIAL_DOD',50)) fixture(id,kind,method,mode,target);
					INSERT INTO bms.calibration_step (id,step_kind,event_id,parent_stage_id,step_type,step_order)
					VALUES (9111,'STAGE',9101,null,'DISCHARGE',0),(9112,'STAGE',9102,null,'DISCHARGE',0),
					    (9113,'STAGE',9103,null,'DISCHARGE',0),
					    (9114,'PROCESS',null,9111,'CONTROLLED_DISCHARGE',0),
					    (9115,'PROCESS',null,9112,'CONTROLLED_DISCHARGE',0),
					    (9116,'PROCESS',null,9113,'CONTROLLED_DISCHARGE',0);
					INSERT INTO bms.calibration_run (id,step_id,attempt_number,state,execution_epoch,included_in_report,
					    approved_at,result_published_at,result_integrity_status)
					VALUES (9121,9114,1,'COMPLETED',1,true,now(),now(),'VALID'),
					    (9122,9115,1,'COMPLETED',1,true,now(),now(),'VALID'),
					    (9123,9116,1,'COMPLETED',1,true,now(),null,null);
					UPDATE bms.calibration_event SET frozen_reference_run_id=9121 WHERE id=9103;
					UPDATE bms.battery_string SET active_baseline_run_id=9122 WHERE id='00000000-0000-0000-0000-000000009100';
					INSERT INTO bms.measurement (id,string_id,source_generation,source_sequence,measured_at,mapping_version,
					    quality_code,stale,current_measured_at_epoch_ms,current_quality,current_direction,
					    domain_current_a,config_version_id)
					VALUES (9130,'00000000-0000-0000-0000-000000009100','00000000-0000-0000-0000-000000009100',
					    1,now(),1,'VALID',false,1,'FRESH','POSITIVE',10,9100);
					INSERT INTO bms.measurement_cell (measurement_id,cell_index,quality_code,voltage_v)
					VALUES (9130,1,'FRESH',2.3);
					INSERT INTO bms.measurement_use (id,run_id,measurement_id,selected_at,quality,raw_used_ah,purpose)
					VALUES (9130,9121,9130,now(),'VALID',0,'CALIBRATION'),
					    (9131,9122,9130,now(),'VALID',0,'CALIBRATION'),
					    (9132,9123,9130,now(),'VALID',50,'CALIBRATION');
					INSERT INTO bms.calibration_curve_point (run_id,cell_index,point_order,sample_id,milestone_pct,
					    discharged_ah,normalized_actual_dod_pct,cell_voltage_v)
					VALUES (9121,1,0,9130,0,0,0,2.6),(9121,1,1,9130,100,100,100,1.8),
					    (9122,1,0,9131,0,0,0,2.3),(9122,1,1,9131,100,80,100,1.8);
					INSERT INTO bms.measurement_reason (use_id,ordinal,reason_code,milestone_type,milestone_value)
					VALUES (9132,1,'TARGET_DOD','TARGET_DOD',50);
					UPDATE bms.calibration_run SET report_selected_sample_id=9132 WHERE id=9123;
					INSERT INTO bms.calibration_action (action_id,event_id,run_id,event_action_order,resulting_event_version,
					    scope_order,step_id,scope_kind,effect_kind)
					VALUES (9101,9103,9123,0,1,0,9116,'EVENT','BASELINE_APPROVAL');
					""");
		}
	}
}
