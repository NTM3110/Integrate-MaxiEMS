package io.openems.edge.bms.service.persistence.implement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.Assume;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;

import io.openems.edge.bms.service.calculation.implement.checkpoint.persistence.SocEstimatorCheckpointRepository;
import io.openems.edge.bms.service.calculation.model.SocEstimatorCheckpoint;
import io.openems.edge.bms.service.calculation.model.SocEstimatorCheckpoint.BaselineSelection;
import io.openems.edge.bms.service.calculation.model.SocEstimatorCheckpoint.CellState;
import io.openems.edge.bms.service.discharge.model.DischargeCurrentDirection;
import io.openems.edge.bms.service.strings.implement.persistence.repository.R3StringRepository;
import io.openems.edge.bms.service.strings.model.BmsStringModels.Definition;
import io.openems.edge.bms.service.strings.model.SocCheckpointPolicy;

public class R3SocEstimatorCheckpointPostgresTest {

	private static final Instant MEASURED_AT = Instant.parse("2026-11-15T11:30:00Z");
	private static final UUID GENERATION = UUID.fromString("c76da797-1745-4860-bce2-66f1b213a562");

	@Test
	public void roundTripsAndFencesWritesWithoutTouchingOtherRuntimeBlocks() throws Exception {
		var url = System.getenv("BMS_R3_SOC_TEST_POSTGRES_URL");
		Assume.assumeTrue("Fresh bms_test_r3_soc PostgreSQL fixture required", url != null && !url.isBlank());
		var source = new PGSimpleDataSource();
		source.setUrl(url);
		source.setUser(System.getenv("BMS_R3_TEST_POSTGRES_USER"));
		source.setPassword(System.getenv("BMS_R3_TEST_POSTGRES_PASSWORD"));
		var database = new BmsDatabase() {
			@Override
			public Connection getConnection() throws SQLException {
				return source.getConnection();
			}

			@Override
			public boolean isAvailable() {
				return true;
			}

			@Override
			public boolean usesR3Schema() {
				return true;
			}
		};
		try (var connection = database.getConnection(); var query = connection.createStatement();
				var rows = query.executeQuery("SELECT current_database()")) {
			assertTrue(rows.next());
			assertEquals("bms_test_r3_soc", rows.getString(1));
			SchemaContractGuard.requireR3(connection);
		}

		var strings = new R3StringRepository(database);
		var stringId = strings.synchronize(definition(500)).id();
		long firstVersion = strings.currentConfigVersion(1);
		var baseline = baseline(database, stringId);
		var selection = select(database, stringId, baseline, MEASURED_AT.minusSeconds(60));
		seedOtherCheckpointBlocks(database, stringId);

		var repository = new SocEstimatorCheckpointRepository(database);
		var sample = checkpoint(firstVersion, selection, GENERATION, 12, MEASURED_AT, 80);
		assertTrue(repository.save(sample));
		assertEquals(Map.of("str1", sample), repository.loadAll());
		assertFalse(repository.save(checkpoint(firstVersion, selection, GENERATION, 11, MEASURED_AT.plusSeconds(1), 75)));
		assertFalse(repository.save(checkpoint(firstVersion, selection, UUID.randomUUID(), 13, MEASURED_AT, 75)));
		assertEquals(sample, repository.loadAll().get("str1"));
		assertCheckpoint(database, stringId, true, 2);

		strings.synchronize(definition(550));
		long secondVersion = strings.currentConfigVersion(1);
		assertFalse(repository.save(checkpoint(firstVersion, selection, GENERATION, 13, MEASURED_AT.plusSeconds(1), 75)));
		assertTrue(repository.loadAll().isEmpty());
		assertCheckpoint(database, stringId, false, 0);

		var newer = checkpoint(secondVersion, selection, GENERATION, 13, MEASURED_AT.plusSeconds(1), 75);
		assertTrue(repository.save(newer));
		// Only the selection epoch changes, so the older value is fenced even at the same timestamp.
		var reselection = select(database, stringId, baseline, selection.selectedAt());
		assertFalse(repository.save(newer));
		assertTrue(repository.loadAll().isEmpty());
		var replacement = checkpoint(secondVersion, reselection, UUID.randomUUID(), 1, MEASURED_AT.plusSeconds(3), 70);
		assertTrue(repository.save(replacement));
		assertEquals(replacement, repository.loadAll().get("str1"));
		repository.delete("str1");
		assertCheckpoint(database, stringId, false, 0);
		assertTrue(repository.loadAll().isEmpty());

		assertTrue(repository.save(replacement));
		strings.delete(strings.findByIndex(1).orElseThrow());
		assertCheckpoint(database, stringId, false, 0);
		assertFalse(repository.save(replacement));
	}

	private static Definition definition(double resistance) {
		return new Definition(1, "Checkpoint fixture", 2, "Brand", "Model", 100, 1.8, 2.25, 2.35,
				resistance, 0, 0, 0, 0, "bridge0", 1, SocCheckpointPolicy.PERSIST_DATABASE,
				DischargeCurrentDirection.POSITIVE, 0.1, 0.1);
	}

	private static SocEstimatorCheckpoint checkpoint(long version, BaselineSelection selection, UUID generation,
			long sequence, Instant measuredAt, double soc) {
		long timestamp = measuredAt.toEpochMilli();
		return new SocEstimatorCheckpoint(SocEstimatorCheckpoint.CURRENT_SCHEMA_VERSION, "str1", 2, generation,
				sequence, timestamp, selection, Map.of(1, new CellState(soc, timestamp),
						2, new CellState(soc + 1, timestamp - 1)), version);
	}

	private record Baseline(long eventId, long processId, long runId) {
	}

	private static Baseline baseline(BmsDatabase database, UUID stringId) throws SQLException {
		try (var connection = database.getConnection(); var insert = connection.prepareStatement("""
				WITH event AS (
				    INSERT INTO bms.calibration_event (string_id,event_type,status,event_version,measurement_revision,
				        created_at,closed_at,string_key_at_create,cell_count,rated_capacity_ah,capacity_reference_ah,
				        cutoff_cell_v,float_cell_v,boost_cell_v,float_temp_coefficient_mv,boost_temp_coefficient_mv,
				        current_direction,mapping_version,deadband_a,initial_float_limit_a,periodic_float_limit_a,
				        float_overcurrent_reference_a,charge_current_limit_a,sample_interval_s,freshness_s,
				        voltage_floor_policy,float_stable_minutes,float_tolerance_string_v,float_current_min_a,
				        float_current_max_a,safety_floor_cell_v)
				    VALUES (?,'INITIAL_BASELINE','COMPLETED',2,1,now(),now(),'str1',2,100,100,1.8,2.25,2.35,
				        -3.0,-5.0,'POSITIVE',1,0.1,0.2,0.2,0.2,15,60,60,'ANY',60,0.1,0.0,0.2,1.7)
				    RETURNING id
				), stage AS (
				    INSERT INTO bms.calibration_step (step_kind,event_id,step_type,step_order)
				    SELECT 'STAGE',id,'DISCHARGE',0 FROM event RETURNING id
				), process AS (
				    INSERT INTO bms.calibration_step (step_kind,parent_stage_id,step_type,step_order)
				    SELECT 'PROCESS',id,'CONTROLLED_DISCHARGE',0 FROM stage RETURNING id
				), run AS (
				    INSERT INTO bms.calibration_run (step_id,attempt_number,state,execution_epoch,included_in_report,
				        result_published_at,approved_at)
				    SELECT id,1,'COMPLETED',1,true,now(),now() FROM process RETURNING id
				)
				SELECT event.id,process.id,run.id FROM event CROSS JOIN process CROSS JOIN run
				""")) {
			insert.setObject(1, stringId);
			try (var rows = insert.executeQuery()) {
				assertTrue(rows.next());
				return new Baseline(rows.getLong(1), rows.getLong(2), rows.getLong(3));
			}
		}
	}

	private static BaselineSelection select(BmsDatabase database, UUID stringId, Baseline baseline, Instant at)
			throws SQLException {
		try (var connection = database.getConnection(); var insert = connection.prepareStatement("""
				WITH selected AS (
				    UPDATE bms.battery_string SET active_baseline_run_id=?,baseline_selection_epoch=baseline_selection_epoch+1
				    WHERE id=? RETURNING id,baseline_selection_epoch
				), audit AS (
				    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_name_at_action,command_code,outcome)
				    VALUES (?,'SYSTEM','Fixture','SELECT_BASELINE','SUCCESS') RETURNING id
				)
				INSERT INTO bms.string_change (action_id,string_id,change_kind,observation_state,
				    after_baseline_run_id,before_selection_epoch,after_selection_epoch)
				SELECT audit.id,selected.id,'BASELINE','KNOWN',?,baseline_selection_epoch-1,baseline_selection_epoch
				FROM selected CROSS JOIN audit RETURNING after_selection_epoch
				""")) {
			insert.setLong(1, baseline.runId());
			insert.setObject(2, stringId);
			insert.setTimestamp(3, Timestamp.from(at));
			insert.setLong(4, baseline.runId());
			try (var rows = insert.executeQuery()) {
				assertTrue(rows.next());
				return new BaselineSelection(baseline.eventId(), baseline.processId(), 1, at, rows.getLong(1));
			}
		}
	}

	private static void seedOtherCheckpointBlocks(BmsDatabase database, UUID stringId) throws SQLException {
		try (var connection = database.getConnection(); var insert = connection.prepareStatement("""
				INSERT INTO bms.string_runtime (string_id,soc_initialized,alarm_initialized,history_initialized,
				    alarm_last_sequence,history_last_source_sequence) VALUES (?,false,true,true,77,88)
				""")) {
			insert.setObject(1, stringId);
			insert.executeUpdate();
		}
	}

	private static void assertCheckpoint(BmsDatabase database, UUID stringId, boolean initialized, int cellCount)
			throws SQLException {
		try (var connection = database.getConnection(); var query = connection.prepareStatement("""
				SELECT rt.soc_initialized,rt.alarm_initialized,rt.history_initialized,rt.alarm_last_sequence,
				    rt.history_last_source_sequence,(SELECT count(*) FROM bms.string_cell_runtime c WHERE c.string_id=rt.string_id)
				FROM bms.string_runtime rt WHERE rt.string_id=?
				""")) {
			query.setObject(1, stringId);
			try (var rows = query.executeQuery()) {
				assertTrue(rows.next());
				assertEquals(initialized, rows.getBoolean(1));
				assertTrue(rows.getBoolean(2));
				assertTrue(rows.getBoolean(3));
				assertEquals(77, rows.getLong(4));
				assertEquals(88, rows.getLong(5));
				assertEquals(cellCount, rows.getInt(6));
			}
		}
	}
}
