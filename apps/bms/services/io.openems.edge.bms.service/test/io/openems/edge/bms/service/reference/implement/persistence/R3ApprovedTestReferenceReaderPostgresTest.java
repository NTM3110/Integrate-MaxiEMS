package io.openems.edge.bms.service.reference.implement.persistence;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;

import org.junit.Assume;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;

public class R3ApprovedTestReferenceReaderPostgresTest {

	private static final UUID STRING_ID = UUID.fromString("00000000-0000-0000-0000-000000009500");

	@Test
	public void latestApprovalWinsAndMissingEvidenceNeverFallsBackToSelectedCapacityBaseline() throws SQLException {
		var url = System.getenv("BMS_R3_TEST_POSTGRES_URL");
		Assume.assumeTrue("Fresh R3 PostgreSQL fixture required", url != null && !url.isBlank());
		var source = new PGSimpleDataSource();
		source.setUrl(url);
		source.setUser(System.getenv("BMS_R3_TEST_POSTGRES_USER"));
		source.setPassword(System.getenv("BMS_R3_TEST_POSTGRES_PASSWORD"));
		try (var connection = source.getConnection(); var query = connection.createStatement()) {
			try (var rows = query.executeQuery("SELECT current_database()")) {
				assertTrue(rows.next());
				assertTrue("Requires isolated R3 database", rows.getString(1).startsWith("bms_test_r3_"));
			}
			connection.setAutoCommit(false);
			try {
				insertFixture(connection);
				var initial = R3ApprovedTestReferenceReader.read(connection, STRING_ID);
				assertEquals(9510, initial.identity().calibrationEventId());
				assertEquals(9551L, initial.identity().floatSampleId().longValue());
				assertEquals(0.1, initial.floatCurrentA().doubleValue(), 0);
				assertEquals(Map.of(1, 500.0), initial.cellResistancesUohm());

				query.execute("""
						INSERT INTO bms.calibration_action (action_id,event_id,run_id,event_action_order,
						    resulting_event_version,scope_order,step_id,scope_kind,effect_kind)
						VALUES (9502,9511,9533,0,1,0,9523,'EVENT','BASELINE_APPROVAL');
						UPDATE bms.battery_string SET active_baseline_run_id=9531
						    WHERE id='00000000-0000-0000-0000-000000009500';
						""");
				var sixMonth = R3ApprovedTestReferenceReader.read(connection, STRING_ID);
				assertEquals(9511, sixMonth.identity().calibrationEventId());
				assertEquals(9553L, sixMonth.identity().floatSampleId().longValue());
				assertEquals(0.24, sixMonth.floatCurrentA().doubleValue(), 0);
				assertEquals(Map.of(1, 640.0), sixMonth.cellResistancesUohm());

				query.execute("""
						INSERT INTO bms.calibration_action (action_id,event_id,run_id,event_action_order,
						    resulting_event_version,scope_order,step_id,scope_kind,effect_kind)
						VALUES (9503,9512,9534,0,1,0,9524,'EVENT','BASELINE_APPROVAL');
						""");
				var absent = R3ApprovedTestReferenceReader.read(connection, STRING_ID);
				assertEquals(9512, absent.identity().calibrationEventId());
				assertNull(absent.identity().floatSampleId());
				assertNull(absent.floatCurrentA());
				assertTrue(absent.cellResistancesUohm().isEmpty());
			} finally {
				connection.rollback();
			}
		}
	}

	private static void insertFixture(Connection connection) throws SQLException {
		try (var query = connection.createStatement()) {
			query.execute("""
					INSERT INTO bms.battery_string (id,string_key,alarm_mode,
					    alarm_low_cell_deviation_fraction,alarm_high_cell_deviation_fraction,alarm_battery_voltage_low_v,
					    alarm_battery_voltage_high_v,alarm_resistance_baseline_multiplier,alarm_cell_temperature_above_average_c,
					    alarm_cell_temperature_above_ambient_c,alarm_float_current_baseline_multiplier,
					    alarm_charge_overcurrent_capacity_fraction,alarm_low_soc_pct,alarm_high_ambient_temperature_c,
					    alarm_midpoint_imbalance_v,baseline_selection_epoch,config_epoch,alarm_policy_epoch,config_present)
					VALUES ('00000000-0000-0000-0000-000000009500','approved-alarm-fixture','DEFAULT',
					    0.15,0.15,2,3,1.25,4,6,3,0.2,70,40,2,0,1,1,false);
					INSERT INTO bms.audit_action (id,recorded_at,actor_kind,actor_name_at_action,command_code,outcome)
					VALUES (9500,'2026-01-01T00:00Z','SYSTEM','Test','CREATE_STRING','SUCCESS'),
					    (9501,'2026-02-01T00:00Z','SYSTEM','Test','CLOSE_EVENT','SUCCESS'),
					    (9502,'2026-03-01T00:00Z','SYSTEM','Test','CLOSE_EVENT','SUCCESS'),
					    (9503,'2026-04-01T00:00Z','SYSTEM','Test','CLOSE_EVENT','SUCCESS');
					INSERT INTO bms.battery_string_config_version (id,string_id,version_number,created_at,action_id,
					    display_name,cell_count,string_index,soc_checkpoint_policy,float_voltage_tolerance_v,
					    boost_voltage_tolerance_v,source_config_epoch)
					VALUES (9500,'00000000-0000-0000-0000-000000009500',1,now(),9500,'Alarm test',2,9500,'NONE',0,0,1);
					INSERT INTO bms.calibration_event (id,string_id,event_type,status,event_version,measurement_revision,
					    created_at,closed_at,string_key_at_create,cell_count,rated_capacity_ah,capacity_reference_ah,
					    cutoff_cell_v,float_cell_v,boost_cell_v,float_temp_coefficient_mv,boost_temp_coefficient_mv,
					    current_direction,mapping_version,deadband_a,initial_float_limit_a,periodic_float_limit_a,
					    float_overcurrent_reference_a,charge_current_limit_a,sample_interval_s,freshness_s,discharge_method,
					    endpoint_mode,target_dod_pct,voltage_floor_policy,float_stable_minutes,float_tolerance_string_v,
					    float_current_min_a,float_current_max_a,safety_floor_cell_v)
					SELECT id,'00000000-0000-0000-0000-000000009500',kind,'COMPLETED',1,1,now(),now(),
					    'approved-alarm-fixture',2,100,100,1.8,2.3,2.5,-3.3,-5,'POSITIVE',1,0.2,0.1,0.2,
					    0.3,20,10,60,method,mode,target,'MANUFACTURER_APPROVED_FLOOR_V1',60,1,0,0.1,1.7
					FROM (VALUES (9510,'INITIAL_BASELINE','C10','FULL_CUTOFF',null),
					    (9511,'SIX_MONTH_INSPECTION','PERIODIC','PARTIAL_DOD',50),
					    (9512,'SIX_MONTH_INSPECTION','PERIODIC','PARTIAL_DOD',50)) fixture(id,kind,method,mode,target);
					INSERT INTO bms.calibration_step (id,step_kind,event_id,parent_stage_id,step_type,step_order)
					VALUES (9520,'STAGE',9510,null,'POST_RECHARGE_FLOAT',0),
					    (9521,'PROCESS',null,9520,'RECOVERY_FLOAT_STABILIZATION',0),
					    (9522,'STAGE',9511,null,'POST_RECHARGE_FLOAT',0),
					    (9523,'PROCESS',null,9522,'RECOVERY_FLOAT_STABILIZATION',0),
					    (9524,'STAGE',9512,null,'COMPLETION',0);
					INSERT INTO bms.calibration_run (id,step_id,parent_stage_run_id,attempt_number,state,execution_epoch,included_in_report)
					VALUES (9530,9520,null,1,'COMPLETED',1,false),(9531,9521,9530,1,'COMPLETED',1,false),
					    (9532,9522,null,1,'COMPLETED',1,false),(9533,9523,9532,2,'COMPLETED',1,false),
					    (9534,9524,null,1,'COMPLETED',1,true),(9535,9523,9532,1,'COMPLETED',1,false);
					UPDATE bms.calibration_step SET current_run_id=CASE id
					    WHEN 9520 THEN 9530 WHEN 9521 THEN 9531 WHEN 9522 THEN 9532 WHEN 9523 THEN 9533 ELSE 9534 END
					    WHERE id BETWEEN 9520 AND 9524;
					INSERT INTO bms.measurement (id,string_id,source_generation,source_sequence,measured_at,mapping_version,
					    quality_code,stale,current_measured_at_epoch_ms,current_quality,current_direction,
					    domain_current_a,config_version_id)
					SELECT id,'00000000-0000-0000-0000-000000009500','00000000-0000-0000-0000-000000009500',
					    id,now()+age,1,'VALID',false,1,'FRESH','POSITIVE',current,9500
					FROM (VALUES (9541,-0.1,interval '1 second'),(9543,-0.24,interval '2 seconds'),
					    (9545,-0.9,interval '3 seconds')) fixture(id,current,age);
					INSERT INTO bms.measurement_cell (measurement_id,cell_index,quality_code,resistance_uohm)
					VALUES (9541,1,'FRESH',500),(9543,1,'VALID',640),(9543,2,'RETAINED',700),(9545,1,'FRESH',999);
					INSERT INTO bms.measurement_use (id,run_id,measurement_id,selected_at,quality,purpose)
					VALUES (9551,9531,9541,now(),'VALID','CALIBRATION'),(9553,9533,9543,now(),'VALID','CALIBRATION'),
					    (9555,9535,9545,now(),'VALID','CALIBRATION');
					INSERT INTO bms.measurement_reason (use_id,ordinal,reason_code)
					VALUES (9551,1,'FINAL_SNAPSHOT'),(9553,1,'FINAL_SNAPSHOT'),(9555,1,'FINAL_SNAPSHOT');
					INSERT INTO bms.calibration_action (action_id,event_id,run_id,event_action_order,
					    resulting_event_version,scope_order,step_id,scope_kind,effect_kind)
					VALUES (9501,9510,9531,0,1,0,9521,'EVENT','BASELINE_APPROVAL');
					""");
		}
	}
}
