package io.openems.edge.bms.service.persistence.implement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;

import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.CurrentQuality;
import io.openems.edge.bms.service.monitoring.model.ActiveCalibrationContext;
import io.openems.edge.bms.service.monitoring.model.BmsCurrentDirectionMapping;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.Alarm;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.AlarmDetail;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.ModeEvidence;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.ModeQuality;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.ModeSource;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.OperatingMode;
import io.openems.edge.bms.service.alarms.implement.AlarmLifecyclePolicy;
import io.openems.edge.bms.service.alarms.implement.persistence.MonitoringAlarmStore;
import io.openems.edge.bms.service.alarms.implement.persistence.MonitoringAlarmStore.ProcessResult;
import io.openems.edge.bms.service.monitoring.contracts.MonitoringAlarmService.AcknowledgeResult;

/** Destructive fixture; enabled only for an explicitly disposable database. */
public class MonitoringAlarmSchemaPostgresTest {

	private PGSimpleDataSource dataSource;
	private boolean disposableValidated;
	private MonitoringAlarmStore store;
	private UUID generation;
	private Instant start;

	@Before
	public void setUp() throws Exception {
		var url = System.getenv("BMS_TEST_POSTGRES_URL");
		Assume.assumeTrue("BMS_TEST_POSTGRES_URL is not configured", url != null && !url.isBlank());
		this.dataSource = new PGSimpleDataSource();
		this.dataSource.setUrl(url);
		this.dataSource.setUser(environment("BMS_TEST_POSTGRES_USER", "postgres"));
		this.dataSource.setPassword(environment("BMS_TEST_POSTGRES_PASSWORD", "postgres"));
		try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement();
				var result = statement.executeQuery("SELECT current_database()")) {
			result.next();
            if(!result.getString(1).startsWith("bms_test_")) throw new IllegalStateException("Refusing destructive fixture outside bms_test_* database");
			this.disposableValidated = true;
		}
		try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement()) {
			statement.execute("DROP SCHEMA IF EXISTS bms CASCADE");
		}
		BmsSchema.migrate(this.dataSource);
		var database = new TestDatabase(this.dataSource);
		FeatureSchemaMigration.migrate(database);
		try (var connection = this.dataSource.getConnection(); var statement = connection.prepareStatement("""
			INSERT INTO bms.bms_string(id,string_key,display_name,cell_count) VALUES (?,'str1','String 1',110)
			""")) {
			statement.setObject(1, UUID.randomUUID());
			statement.executeUpdate();
		}
		this.store = new MonitoringAlarmStore(database);
		this.generation = UUID.randomUUID();
		this.start = Instant.parse("2026-09-07T00:00:00Z");
	}

	@After
	public void tearDown() throws Exception {
		if (this.dataSource == null || !this.disposableValidated) return;
		try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement()) {
			statement.execute("DROP SCHEMA IF EXISTS bms CASCADE");
		}
	}

	@Test
	public void migrationIsIdempotentAndCreatesAlarmTables() throws Exception {
		FeatureSchemaMigration.migrate(new TestDatabase(this.dataSource));
		try (var connection = this.dataSource.getConnection()) {
			for (var table : new String[] { "monitoring_alarm_processor_state", "monitoring_alarm_state",
					"monitoring_alarm_occurrence", "monitoring_alarm_transition" }) {
				assertTrue(hasTable(connection, table));
			}
			assertEquals(1, scalarLong(connection, "SELECT count(*) FROM bms.schema_version WHERE version=6"));
		}
	}

	@Test
	public void listCheckpointDistinguishesUnprocessedFromProcessedWithoutAlarmsPerString() throws Exception {
		var before = this.store.listWithCheckpoint("str1", false, 0, 100);
		assertTrue(before.alarms().isEmpty());
		assertEquals(null, before.processorCheckpoint().publicationGeneration());
		assertEquals(null, before.processorCheckpoint().publicationRevision());
		assertEquals(null, before.processorCheckpoint().processedAt());

		var publication = UUID.randomUUID();
		var frame = frame(1, false, OperatingMode.IDLE, 0.0, 90.0, List.of())
				.withPublication(publication, 3);
		assertEquals(ProcessResult.PROCESSED,
				this.store.process(frame, AlarmLifecyclePolicy.defaults(), this.start.plusSeconds(2)));
		for (var includeCleared : List.of(false, true)) {
			var result = this.store.listWithCheckpoint("str1", includeCleared, 0, 100);
			assertTrue(result.alarms().isEmpty());
			assertEquals(publication, result.processorCheckpoint().publicationGeneration());
			assertEquals(Long.valueOf(3), result.processorCheckpoint().publicationRevision());
			assertTrue(result.processorCheckpoint().processedAt() != null);
		}
		var secondStringId = UUID.randomUUID();
		var secondPublication = UUID.randomUUID();
		try (var connection = this.dataSource.getConnection(); var stringInsert = connection.prepareStatement("""
			INSERT INTO bms.bms_string(id,string_key,display_name,cell_count)
			VALUES (?,'str2','String 2',110)
			"""); var checkpointInsert = connection.prepareStatement("""
			INSERT INTO bms.monitoring_alarm_processor_state
			(string_id,last_publication_generation,last_publication_revision) VALUES (?,?,?)
			""")) {
			stringInsert.setObject(1, secondStringId);
			stringInsert.executeUpdate();
			checkpointInsert.setObject(1, secondStringId);
			checkpointInsert.setObject(2, secondPublication);
			checkpointInsert.setLong(3, 12);
			checkpointInsert.executeUpdate();
		}
		var second = this.store.listWithCheckpoint("str2", true, 0, 100);
		assertEquals(secondPublication, second.processorCheckpoint().publicationGeneration());
		assertEquals(Long.valueOf(12), second.processorCheckpoint().publicationRevision());
		assertEquals(publication, this.store.listWithCheckpoint("str1", true, 0, 100)
				.processorCheckpoint().publicationGeneration());
		assertEquals(null, this.store.listWithCheckpoint(null, true, 0, 100)
				.processorCheckpoint().publicationRevision());
	}

	@Test
	public void publicationReevaluationDoesNotCountAsMeasurementAndStaleRaisesSensorWithoutReference() throws Exception {
		var policy = AlarmLifecyclePolicy.defaults();
		var publication = UUID.randomUUID();
		var detail = new AlarmDetail(Alarm.CHARGE_OVERCURRENT, null, 45.0, 40.0, "Charge overcurrent");
		var first = frame(1, false, OperatingMode.CHARGING, -45.0, 90.0, List.of(detail));
		for (int revision = 1; revision <= 5; revision++) {
			assertEquals(ProcessResult.PROCESSED,
					this.store.process(first.withPublication(publication, revision), policy, this.start.plusSeconds(revision)));
		}
		assertTrue(this.store.list("str1", true, 0, 200).isEmpty());
		var stale = withoutReference(frame(1, true, OperatingMode.UNKNOWN, null, 90.0, List.of()))
				.withPublication(publication, 6);
		assertEquals(ProcessResult.PROCESSED, this.store.process(stale, policy, this.start.plusSeconds(60)));
		assertEquals(ProcessResult.DUPLICATE, this.store.process(stale, policy, this.start.plusSeconds(61)));
		var occurrences = this.store.list("str1", true, 0, 200);
		assertEquals(1, occurrences.size());
		assertEquals(Alarm.SENSOR_MODULE_FAILURE, occurrences.get(0).alarm());
		assertEquals(null, occurrences.get(0).reference());
		assertEquals(null, occurrences.get(0).transitions().get(0).reference());
	}

	@Test
	public void startupWithoutMeasurementRaisesSensorAndFirstRealFramesCanClearIt() throws Exception {
		var policy = AlarmLifecyclePolicy.defaults();
		var previous = frame(100, false, OperatingMode.IDLE, 0.0, 90.0, List.of());
		assertEquals(ProcessResult.PROCESSED, this.store.process(previous, policy, this.start.plusSeconds(100)));
		var missing = new BmsMonitoringSnapshot("str1", BmsMonitoringSnapshot.NO_SOURCE_GENERATION, 0,
				this.start.plusSeconds(200), null, CurrentQuality.MISSING, true, null,
				new BmsMonitoringSnapshot.StringMeasurements(null, null, null, null, null, null, null,
						null, null, null, null, null, null, null, null, null, null), Map.of(),
				previous.thresholds(), ActiveCalibrationContext.none(),
				ModeEvidence.unknown(BmsMonitoringSnapshot.NO_SOURCE_GENERATION, 0,
						this.start.plusSeconds(200), "No calculation snapshot"),
				BmsCurrentDirectionMapping.NEGATIVE, Set.of(Alarm.SENSOR_MODULE_FAILURE),
				Alarm.SENSOR_MODULE_FAILURE.mask(),
				List.of(new AlarmDetail(Alarm.SENSOR_MODULE_FAILURE, null, null, null,
						"No calculation snapshot")), "No calculation snapshot")
				.withPublication(UUID.randomUUID(), 1);
		assertEquals(ProcessResult.PROCESSED, this.store.process(missing, policy, this.start.plusSeconds(200)));
		assertEquals(MonitoringAlarmStore.SensorOutputState.ACTIVE, this.store.sensorOutputState("str1"));
		assertEquals(ProcessResult.DUPLICATE, this.store.process(missing, policy, this.start.plusSeconds(201)));
		assertEquals(ProcessResult.PROCESSED, this.store.process(
				frame(101, false, OperatingMode.IDLE, 0.0, 90.0, List.of()), policy,
				this.start.plusSeconds(201)));
		assertEquals(MonitoringAlarmStore.SensorOutputState.INACTIVE, this.store.sensorOutputState("str1"));
	}

	@Test
	public void unavailableReferenceDoesNotClearExistingFloatAlarm() throws Exception {
		var policy = AlarmLifecyclePolicy.defaults();
		var detail = new AlarmDetail(Alarm.FLOAT_CHARGE_OVERCURRENT, null, 1.0, 0.3, "Float current high");
		for (int sequence = 1; sequence <= 3; sequence++) {
			this.store.process(frame(sequence, false, OperatingMode.FLOAT, -1.0, 90.0, List.of(detail)),
					policy, this.start.plusSeconds(sequence));
		}
		for (int sequence = 4; sequence <= 10; sequence++) {
			this.store.process(withoutReference(frame(sequence, false, OperatingMode.FLOAT, 0.0, 90.0, List.of())),
					policy, this.start.plusSeconds(sequence));
		}
		var occurrence = this.store.list("str1", true, 0, 200).stream()
				.filter(value -> value.alarm() == Alarm.FLOAT_CHARGE_OVERCURRENT).findFirst().orElseThrow();
		assertTrue(occurrence.conditionActive());
		assertEquals(null, occurrence.clearedAt());
	}

	private static BmsMonitoringSnapshot withoutReference(BmsMonitoringSnapshot value) {
		var evaluations = new java.util.EnumMap<Alarm, BmsMonitoringSnapshot.AlarmEvaluation>(Alarm.class);
		evaluations.putAll(value.alarmEvaluations());
		evaluations.put(Alarm.FLOAT_CHARGE_OVERCURRENT, BmsMonitoringSnapshot.AlarmEvaluation.UNAVAILABLE);
		evaluations.put(Alarm.CELL_RESISTANCE, BmsMonitoringSnapshot.AlarmEvaluation.UNAVAILABLE);
		return new BmsMonitoringSnapshot(value.stringKey(), value.snapshotGeneration(), value.snapshotSequence(),
				value.capturedAt(), value.currentMeasuredAt(), value.currentQuality(), value.stale(), null,
				value.string(), value.cells(), value.thresholds(), value.activeCalibration(), value.operatingMode(),
				value.currentDirectionMapping(), value.activeAlarms(), value.alarmMask(), value.alarmDetails(),
				value.qualityWarning(), value.calculationSnapshot(), value.publicationGeneration(),
				value.publicationRevision(), evaluations);
	}

	@Test
	public void debounceIsIdempotentAndPersistsTypedFactsAndBusinessCalibrationContext() throws Exception {
		var policy = AlarmLifecyclePolicy.defaults();
		var detail = new AlarmDetail(Alarm.FLOAT_CHARGE_OVERCURRENT, null, 1.0, 0.3,
				"Float current exceeds Initial Baseline multiplier");
		for (int sequence = 1; sequence <= 3; sequence++) {
			assertEquals(ProcessResult.PROCESSED, this.store.process(frame(sequence, false, OperatingMode.FLOAT,
					-1.0, 90.0, List.of(detail)), policy, this.start.plusSeconds(sequence)));
		}
		assertEquals(ProcessResult.DUPLICATE, this.store.process(frame(3, false, OperatingMode.FLOAT,
				-1.0, 90.0, List.of(detail)), policy, this.start.plusSeconds(4)));

		try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement();
				var row = statement.executeQuery("""
				SELECT alarm_type,status,trigger_observed_value,trigger_threshold_value,
                    trigger_reference_kind,trigger_reference_value,trigger_unit,
                    active_calibration_event_id,active_calibration_stage_id,active_calibration_process_id,
                    active_process_type,policy_version,raise_samples,clear_samples,hysteresis_value,latching
                FROM bms.monitoring_alarm_occurrence
                """)) {
            assertTrue(row.next());assertEquals("FLOAT_CHARGE_OVERCURRENT",row.getString(1));assertEquals("ACTIVE",row.getString(2));
            assertEquals(1.,row.getDouble(3),.0001);assertEquals(.3,row.getDouble(4),.0001);
            assertEquals("INITIAL_BASELINE_FLOAT_CURRENT",row.getString(5));assertEquals(.1,row.getDouble(6),.0001);assertEquals("A",row.getString(7));
            assertEquals(77,row.getLong(8));assertEquals(78,row.getLong(9));assertEquals(79,row.getLong(10));
            assertEquals("RECOVERY_FLOAT_STABILIZATION",row.getString(11));assertEquals(AlarmLifecyclePolicy.VERSION,row.getInt(12));
            assertEquals(3,row.getInt(13));assertEquals(1,row.getInt(14));assertEquals(0,row.getDouble(15),.0001);assertFalse(row.getBoolean(16));
        }

	}

	@Test
	public void staleAndUnknownFramesCannotFalselyClearCurrentAlarm() throws Exception {
		var policy = AlarmLifecyclePolicy.defaults();
		var detail = new AlarmDetail(Alarm.CHARGE_OVERCURRENT, null, 45.0, 40.0,
				"Charge current exceeds applied limit");
		for (int sequence = 1; sequence <= 3; sequence++) {
			this.store.process(frame(sequence, false, OperatingMode.CHARGING, -45.0, 90.0, List.of(detail)),
					policy, this.start.plusSeconds(sequence));
		}
		this.store.process(frame(4, true, OperatingMode.UNKNOWN, null, 90.0,
				List.of(new AlarmDetail(Alarm.SENSOR_MODULE_FAILURE, null, null, null, "stale"))), policy,
				this.start.plusSeconds(4));
		this.store.process(frame(5, false, OperatingMode.UNKNOWN, 0.0, 90.0, List.of()), policy,
				this.start.plusSeconds(5));
		try (var connection = this.dataSource.getConnection()) {
			assertEquals("ACTIVE", scalarString(connection, """
				SELECT lifecycle_status FROM bms.monitoring_alarm_state
				WHERE alarm_type='CHARGE_OVERCURRENT' AND subject_key='STRING'
				"""));
			assertEquals(0, scalarLong(connection, """
				SELECT clear_count FROM bms.monitoring_alarm_state
				WHERE alarm_type='CHARGE_OVERCURRENT' AND subject_key='STRING'
				"""));
		}
	}

	@Test
	public void acknowledgeRemainsCompatibleButRecoveryClearsAutomatically() throws Exception {
		var policy = AlarmLifecyclePolicy.defaults();
		var detail = new AlarmDetail(Alarm.CHARGE_OVERCURRENT, null, 45.0, 40.0, "over current");
		for (int sequence = 1; sequence <= 3; sequence++) {
			this.store.process(frame(sequence, false, OperatingMode.CHARGING, -45.0, 90.0, List.of(detail)),
					policy, this.start.plusSeconds(sequence));
		}
		long occurrenceId;
		try (var connection = this.dataSource.getConnection()) {
			occurrenceId = scalarLong(connection, "SELECT id FROM bms.monitoring_alarm_occurrence");
		}
		assertEquals(AcknowledgeResult.ACKNOWLEDGED_ACTIVE,
				this.store.acknowledge(occurrenceId, "operator", this.start.plusSeconds(4)));
		try (var connection = this.dataSource.getConnection()) {
			assertEquals("ACTIVE", scalarString(connection,
					"SELECT status FROM bms.monitoring_alarm_occurrence WHERE id=" + occurrenceId));
		}
		for (int sequence = 4; sequence <= 6; sequence++) {
			this.store.process(frame(sequence, false, OperatingMode.CHARGING, 0.0, 90.0, List.of()), policy,
					this.start.plusSeconds(sequence + 1));
		}
		try (var connection = this.dataSource.getConnection()) {
			assertEquals("CLEARED", scalarString(connection,
					"SELECT status FROM bms.monitoring_alarm_occurrence WHERE id=" + occurrenceId));
			assertEquals(4, scalarLong(connection,
					"SELECT count(*) FROM bms.monitoring_alarm_transition WHERE occurrence_id=" + occurrenceId));
			assertEquals("INACTIVE", scalarString(connection, """
				SELECT lifecycle_status FROM bms.monitoring_alarm_state
				WHERE alarm_type='CHARGE_OVERCURRENT' AND subject_key='STRING'
				"""));
		}
	}

	@Test
	public void floatCurrentAlarmsClearAutomaticallyAfterRecovery() throws Exception {
		var policy = AlarmLifecyclePolicy.defaults();
		var details = List.of(
				new AlarmDetail(Alarm.FLOAT_CHARGE_OVERCURRENT, null, 45.0, 0.3, "float over current"),
				new AlarmDetail(Alarm.CHARGE_OVERCURRENT, null, 45.0, 40.0, "charge over current"));
		for (int sequence = 1; sequence <= 3; sequence++) {
			this.store.process(frame(sequence, false, OperatingMode.FLOAT, -45.0, 90.0, details), policy,
					this.start.plusSeconds(sequence));
		}
		for (int sequence = 4; sequence <= 6; sequence++) {
			this.store.process(frame(sequence, false, OperatingMode.IDLE, 0.0, 90.0, List.of()), policy,
					this.start.plusSeconds(sequence));
		}
		try (var connection = this.dataSource.getConnection()) {
			assertEquals(2, scalarLong(connection,
					"SELECT count(*) FROM bms.monitoring_alarm_occurrence WHERE status='CLEARED'"));
			assertEquals("INACTIVE", scalarString(connection, """
				SELECT lifecycle_status FROM bms.monitoring_alarm_state
				WHERE alarm_type='FLOAT_CHARGE_OVERCURRENT'
				"""));
			assertEquals("INACTIVE", scalarString(connection, """
				SELECT lifecycle_status FROM bms.monitoring_alarm_state
				WHERE alarm_type='CHARGE_OVERCURRENT'
				"""));
			assertEquals(0, scalarLong(connection, """
				SELECT count(*) FROM bms.monitoring_alarm_transition
				WHERE transition_type='ACKNOWLEDGED'
				"""));
		}
	}

	@Test
	public void cellAlarmUsesIndependentCellSubject() throws Exception {
		var policy = AlarmLifecyclePolicy.defaults();
		var detail = new AlarmDetail(Alarm.CELL_RESISTANCE, 7, 2_600.0, 2_250.0,
				"Cell resistance exceeds its Initial Baseline");
		for (int sequence = 1; sequence <= 3; sequence++) {
			this.store.process(frame(sequence, false, OperatingMode.IDLE, 0.0, 90.0, List.of(detail)), policy,
					this.start.plusSeconds(sequence));
		}
		try (var connection = this.dataSource.getConnection()) {
			assertEquals("CELL:7", scalarString(connection,
					"SELECT subject_key FROM bms.monitoring_alarm_occurrence"));
			assertEquals(7, scalarLong(connection,
					"SELECT cell_index FROM bms.monitoring_alarm_occurrence"));
		}
	}

	@Test
	public void alarmReadbackIncludesReferenceContextPolicyAndTransitionIdentity() throws Exception {
		var policy = AlarmLifecyclePolicy.defaults();
		var detail = new AlarmDetail(Alarm.CELL_RESISTANCE, 7, 2_600.0, 2_250.0,
				"Cell resistance exceeds its Initial Baseline");
		for (int sequence = 1; sequence <= 3; sequence++) {
			this.store.process(frame(sequence, false, OperatingMode.IDLE, 0.0, 90.0, List.of(detail)), policy,
					this.start.plusSeconds(sequence));
		}

		var values = this.store.list("str1", false, 0, 100);
		assertEquals(1, values.size());
		var occurrence = values.get(0);
		assertEquals("str1", occurrence.stringKey());
		assertEquals(Alarm.CELL_RESISTANCE, occurrence.alarm());
		assertEquals("CELL:7", occurrence.subjectKey());
		assertEquals(null, occurrence.reference());
		assertEquals(77L, occurrence.activeCalibration().calibrationEventId().longValue());
		assertEquals(AlarmLifecyclePolicy.VERSION, occurrence.policyVersion());
		assertEquals(this.generation, occurrence.triggerGeneration());
		assertEquals(3, occurrence.triggerSequence());
		assertEquals(1, occurrence.transitions().size());
		assertEquals("RAISED", occurrence.transitions().get(0).type());
		assertEquals(this.generation, occurrence.transitions().get(0).sourceGeneration());
		assertEquals(3, occurrence.transitions().get(0).sourceSequence());
		assertEquals(0, this.store.list("str1", true, 1, 100).size());
	}

	@Test
	public void durableCheckpointRejectsSequenceRollbackAndDegradedFrameRaisesSensorWithoutDetail()
			throws Exception {
		var policy = AlarmLifecyclePolicy.defaults();
		assertEquals(ProcessResult.PROCESSED, this.store.process(
				frame(10, true, OperatingMode.UNKNOWN, null, 90.0, List.of()), policy,
				this.start.plusSeconds(10)));
		// A new store instance models process restart; the database checkpoint remains
		// authoritative and a lower sequence in the same generation is late.
		var restarted = new MonitoringAlarmStore(new TestDatabase(this.dataSource));
		assertEquals(ProcessResult.LATE, restarted.process(
				frame(9, true, OperatingMode.UNKNOWN, null, 90.0, List.of()), policy,
				this.start.plusSeconds(11)));
		try (var connection = this.dataSource.getConnection()) {
			assertEquals(1, scalarLong(connection, """
				SELECT count(*) FROM bms.monitoring_alarm_occurrence
				WHERE alarm_type='SENSOR_MODULE_FAILURE' AND status='ACTIVE'
				"""));
			assertEquals(10, scalarLong(connection, """
				SELECT last_sequence FROM bms.monitoring_alarm_processor_state
				"""));
		}
	}

	@Test
	public void automaticClearPersistsConditionAndClosureTransitions() throws Exception {
		var policy = AlarmLifecyclePolicy.defaults();
		var detail = new AlarmDetail(Alarm.CHARGE_OVERCURRENT, null, 45.0, 40.0, "over current");
		for (int sequence = 1; sequence <= 3; sequence++) {
			this.store.process(frame(sequence, false, OperatingMode.CHARGING, -45.0, 90.0, List.of(detail)),
					policy, this.start.plusSeconds(sequence));
		}
		long occurrenceId;
		try (var connection = this.dataSource.getConnection()) {
			occurrenceId = scalarLong(connection, "SELECT id FROM bms.monitoring_alarm_occurrence");
		}

		assertEquals(ProcessResult.PROCESSED,
				this.store.process(frame(4, false, OperatingMode.CHARGING, -39.0, 90.0, List.of()), policy,
						this.start.plusSeconds(4)));

		try (var connection = this.dataSource.getConnection()) {
			assertEquals("CLEARED", scalarString(connection,
					"SELECT status FROM bms.monitoring_alarm_occurrence WHERE id=" + occurrenceId));
			assertEquals(0, scalarLong(connection, """
				SELECT count(*) FROM bms.monitoring_alarm_transition
				WHERE occurrence_id=%d AND transition_type='ACKNOWLEDGED'
				""".formatted(occurrenceId)));
			assertEquals(1, scalarLong(connection, """
				SELECT count(*) FROM bms.monitoring_alarm_transition
				WHERE occurrence_id=%d AND transition_type='CONDITION_CLEARED'
				""".formatted(occurrenceId)));
			assertEquals(1, scalarLong(connection, """
				SELECT count(*) FROM bms.monitoring_alarm_transition
				WHERE occurrence_id=%d AND transition_type='CLEARED'
				""".formatted(occurrenceId)));
		}
	}

	@Test
	public void changedVoltageThresholdImmediatelyClearsAndPreservesBothThresholds() throws Exception {
		var policy = AlarmLifecyclePolicy.defaults();
		var publication = UUID.randomUUID();
		this.store.process(highVoltageFrame(1, 242, 0).withPublication(publication, 1), policy,
				this.start.plusSeconds(1));
		assertTrue(this.store.list("str1", false, 0, 100).isEmpty());

		for (int sequence = 2; sequence <= 4; sequence++) {
			this.store.process(highVoltageFrame(sequence, 210, 1).withPublication(publication, sequence), policy,
					this.start.plusSeconds(sequence));
		}
		var raised = this.store.list("str1", false, 0, 100).getFirst();
		assertEquals(Alarm.BATTERY_VOLTAGE_HIGH, raised.alarm());
		assertEquals(210.0, raised.triggerThresholdValue(), 0.001);

		// The new policy republishes the still-current physical sample.
		var recovered = highVoltageFrame(4, 242, 2).withPublication(publication, 5);
		assertEquals(ProcessResult.PROCESSED, this.store.process(recovered, policy, this.start.plusSeconds(5)));
		assertEquals(ProcessResult.DUPLICATE, this.store.process(recovered, policy, this.start.plusSeconds(6)));
		assertTrue(this.store.list("str1", false, 0, 100).isEmpty());

		var closed = this.store.list("str1", true, 0, 100).getFirst();
		assertEquals(raised.id(), closed.id());
		assertEquals(this.start.plusSeconds(5), closed.clearedAt());
		assertEquals(210.0, closed.triggerThresholdValue(), 0.001);
		assertEquals(List.of("RAISED", "CONDITION_CLEARED", "CLEARED"),
				closed.transitions().stream().map(transition -> transition.type()).toList());
		assertEquals(List.of(210.0, 242.0, 242.0),
				closed.transitions().stream().map(transition -> transition.thresholdValue()).toList());
		assertEquals(240.8, closed.transitions().getLast().observedValue(), 0.001);
	}

	private BmsMonitoringSnapshot highVoltageFrame(long sequence, double highThreshold, long policyVersion) {
		double voltage = 240.8;
		boolean active = voltage > highThreshold;
		var alarm = Alarm.BATTERY_VOLTAGE_HIGH;
		var details = active ? List.of(new AlarmDetail(alarm, null, voltage, highThreshold, "Battery voltage is high"))
				: List.<AlarmDetail>of();
		var original = frame(sequence, false, OperatingMode.IDLE, 0.0, 90.0, details);
		var string = new BmsMonitoringSnapshot.StringMeasurements(voltage, voltage / 2, 0.0, 0.0, null,
				2.2, 2.4, 2.3, 2_600, 1_800.0, 25.0, 27.0, 25.5, 90.0, null, 88.0, 85.0);
		var thresholds = new BmsMonitoringSnapshot.AppliedThresholds(0.15, 0.15, 200, highThreshold, 1.25,
				4, 6, 3, 0.3, 40.0, 70, 40, 2, policyVersion);
		return new BmsMonitoringSnapshot(original.stringKey(), original.snapshotGeneration(),
				original.snapshotSequence(), original.capturedAt(), original.currentMeasuredAt(),
				original.currentQuality(), original.stale(), original.reference(), string, original.cells(), thresholds,
				original.activeCalibration(), original.operatingMode(), original.currentDirectionMapping(),
				original.activeAlarms(), original.alarmMask(), details, original.qualityWarning());
	}

	private BmsMonitoringSnapshot frame(long sequence, boolean stale, OperatingMode mode, Double current,
			double soc, List<AlarmDetail> details) {
		var at = this.start.plusSeconds(sequence);
		var alarms = java.util.EnumSet.noneOf(Alarm.class);
		for (var detail : details) alarms.add(detail.alarm());
		int mask = alarms.stream().mapToInt(Alarm::mask).reduce(0, (left, right) -> left | right);
		var reference = new BmsMonitoringSnapshot.ReferenceIdentity(42, 2, 100, 0, 200, 201, "hash-42");
		var string = new BmsMonitoringSnapshot.StringMeasurements(253.0, 126.5, current,
				current == null ? null : 253.0 * current,
				mode == OperatingMode.FLOAT && current != null && current < 0 ? -current : null,
				2.2, 2.4, 2.3, 2_600, 1_800.0, 25.0, 27.0, 25.5, soc, null, 88.0, 85.0);
		var cells = Map.of(7, new BmsMonitoringSnapshot.CellMeasurements(7, 2.3, 2_600.0, 25.0, soc, 85.0,
				null, 2_250.0));
		var thresholds = new BmsMonitoringSnapshot.AppliedThresholds(0.15, 0.15, 200, 242, 1.25,
				4, 6, 3, 0.3, 40, 70, 40, 2);
		var context = new ActiveCalibrationContext(77L, 78L, 79L, "INITIAL_BASELINE", "RECOVERY_CHARGE",
				"RECOVERY_FLOAT_STABILIZATION", 40.0);
		var modeEvidence = new ModeEvidence(mode, ModeSource.ACTIVE_CALIBRATION, at, this.generation, sequence,
				mode == OperatingMode.UNKNOWN ? ModeQuality.UNAVAILABLE : ModeQuality.VALID, "fixture");
		return new BmsMonitoringSnapshot("str1", this.generation, sequence, at, at.toEpochMilli(),
				stale ? CurrentQuality.RETAINED : CurrentQuality.FRESH, stale, reference, string, cells, thresholds,
				context, modeEvidence, BmsCurrentDirectionMapping.NEGATIVE, Set.copyOf(alarms), mask, details,
				stale ? "stale" : null);
	}

	private static boolean hasTable(Connection connection, String table) throws SQLException {
		try (var statement = connection.prepareStatement("""
			SELECT EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema='bms' AND table_name=?)
			""")) {
			statement.setString(1, table);
			try (var result = statement.executeQuery()) {
				result.next();
				return result.getBoolean(1);
			}
		}
	}

	private static long scalarLong(Connection connection, String sql) throws SQLException {
		try (var statement = connection.createStatement(); var result = statement.executeQuery(sql)) {
			result.next();
			return result.getLong(1);
		}
	}

	private static String scalarString(Connection connection, String sql) throws SQLException {
		try (var statement = connection.createStatement(); var result = statement.executeQuery(sql)) {
			result.next();
			return result.getString(1);
		}
	}

	private static String environment(String key, String fallback) {
		var value = System.getenv(key);
		return value == null || value.isBlank() ? fallback : value;
	}

	private record TestDatabase(PGSimpleDataSource dataSource) implements BmsDatabase {
		@Override
		public Connection getConnection() throws SQLException {
			return this.dataSource.getConnection();
		}

		@Override
		public boolean isAvailable() {
			return true;
		}
	}
}
