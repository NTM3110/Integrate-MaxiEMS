package io.openems.edge.bms.service.persistence.implement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.Assume;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;

import io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.CompletedBatch;
import io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.Outcome;
import io.openems.edge.bms.service.alarms.implement.persistence.MonitoringAlarmStore;
import io.openems.edge.bms.service.alarms.implement.AlarmLifecyclePolicy;
import io.openems.edge.bms.service.auth.implement.platform.PlatformAuthenticationServiceImpl;
import io.openems.edge.bms.service.auth.model.PlatformRole;
import io.openems.edge.bms.service.calibration.implement.CalibrationTestFixtures;
import io.openems.edge.bms.service.calibration.implement.CalibrationActionPolicy;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ExecuteActionCommand;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ActionCode;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.StartProcessCommand;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ProcessState;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.RedoStageCommand;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.StageState;
import io.openems.edge.bms.service.calibration.implement.persistence.CalibrationEventStore;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.CreateCommand;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.EventStatus;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ManualEvidenceCommand;
import io.openems.edge.bms.service.discharge.model.DischargeCurrentDirection;
import io.openems.edge.bms.service.monitoring.contracts.MonitoringAlarmService.AlarmFilter;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Filter;
import io.openems.edge.bms.service.history.implement.persistence.R3HistoryReader;
import io.openems.edge.bms.service.history.implement.persistence.R3HistoryCheckpointStore;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.CurrentQuality;
import io.openems.edge.bms.service.monitoring.model.ActiveCalibrationContext;
import io.openems.edge.bms.service.monitoring.model.BmsCurrentDirectionMapping;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;
import io.openems.edge.bms.service.history.implement.persistence.R3HistoryStore;
import io.openems.edge.bms.service.history.implement.persistence.OperatingHistoryRetentionStore;
import io.openems.edge.bms.service.history.model.Section14Selection.Code;
import io.openems.edge.bms.service.history.model.Section14Selection.Reason;
import io.openems.edge.bms.service.measurement.implement.persistence.MeasurementSampleStore;
import io.openems.edge.bms.service.measurement.implement.persistence.MeasurementSampleStore.R3Context;
import io.openems.edge.bms.service.strings.implement.persistence.repository.PostgresStringRepository;
import io.openems.edge.bms.service.strings.model.BmsStringModels.Definition;

public class R3StringRepositoryPostgresTest {

	@Test
	public void versionsAndAuditSurviveDeleteAndLegacyInitializerCannotChangeR3() throws Exception {
		var url = System.getenv("BMS_R3_TEST_POSTGRES_URL");
		Assume.assumeTrue("Fresh R3 PostgreSQL fixture required", url != null && !url.isBlank());
		var source = new PGSimpleDataSource();
		source.setUrl(url);
		source.setUser(System.getenv("BMS_R3_TEST_POSTGRES_USER"));
		source.setPassword(System.getenv("BMS_R3_TEST_POSTGRES_PASSWORD"));
		try (var connection = source.getConnection(); var query = connection.createStatement();
				var rows = query.executeQuery("SELECT current_database()")) {
			assertTrue(rows.next());
			assertTrue("Use a disposable R3 database", rows.getString(1).startsWith("bms_test_r3_"));
		}
		assertEquals("55000", assertThrows(SQLException.class, () -> BmsSchema.migrate(source)).getSQLState());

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
		try (var connection = source.getConnection()) {
			SchemaContractGuard.requireR3(connection);
		}
		var store = new PostgresStringRepository();
		var repositoryDatabase = PostgresStringRepository.class.getDeclaredField("database");
		repositoryDatabase.setAccessible(true);
		repositoryDatabase.set(store, database);
		assertEquals("55000", assertThrows(SQLException.class, () -> FeatureSchemaMigration.migrate(database))
				.getSQLState());
		var initial = store.synchronize(definition(500));
		var oldVersion = store.currentConfigVersion(1);
		assertEquals(initial, store.synchronize(definition(500)));
		assertEquals(oldVersion, store.currentConfigVersion(1));
		assertEquals("23503", assertThrows(SQLException.class,
				() -> store.synchronize(definition(600), oldVersion, UUID.randomUUID())).getSQLState());
		assertEquals(oldVersion, store.currentConfigVersion(1));
		assertEquals(500, store.findByIndex(1).orElseThrow().ratedResistanceUohm(), 0);
		var updated = store.synchronize(definition(550), oldVersion, null);
		assertEquals(initial.id(), updated.id());
		assertEquals(550, store.findByIndex(1).orElseThrow().ratedResistanceUohm(), 0);
		assertEquals("40001", assertThrows(SQLException.class, () -> store.synchronize(definition(600),
				oldVersion, null)).getSQLState());

		try (var connection = source.getConnection();
				var mutation = connection.prepareStatement("""
						UPDATE bms.battery_string_config_version SET rated_resistance_uohm=600 WHERE id=?
						""")) {
			mutation.setLong(1, oldVersion);
			assertEquals("55000", assertThrows(SQLException.class, mutation::executeUpdate).getSQLState());
			assertEquals(500, ((Number) StringConfigVersionStore.settingsUsed(connection, initial.id(), oldVersion)
					.get("rated_resistance_uohm")).doubleValue(), 0);
		}

		try (var connection = source.getConnection(); var statement = connection.createStatement()) {
			statement.execute("""
					INSERT INTO bms.measurement (string_id, source_generation, source_sequence, measured_at,
					    mapping_version, quality_code, stale,
					    config_version_id, battery_voltage_v)
					SELECT v.string_id, v.string_id, n, TIMESTAMPTZ '2026-11-13 09:00:00+07' + n * INTERVAL '1 minute',
					    1, 'FRESH', false, v.id, 45
					FROM bms.battery_string_config_version v CROSS JOIN generate_series(1, 3) n
					WHERE v.version_number=1;

					""");
			connection.setAutoCommit(false);
			var periodic = new Reason(Code.PERIODIC_30M, 1, null, null, null, null, null);
			var voltage = new Reason(Code.VOLTAGE_OUTSIDE_FLOAT_BAND, 1, null, 45.9, 45.0, 54.0, null);
			var first = MeasurementSampleStore.loadR3(connection, 1);
			var second = MeasurementSampleStore.loadR3(connection, 2);
			var context = new R3Context(1, null, null);
			assertEquals(1, R3HistoryStore.record(connection, first, context, first.source().measuredAt(),
					false, List.of(periodic)));
			assertEquals(2, R3HistoryStore.record(connection, second, context, second.source().measuredAt(),
					false, List.of(periodic, voltage)));
			assertEquals(2, R3HistoryStore.record(connection, second, context, second.source().measuredAt(),
					false, List.of(periodic, voltage)));
			assertEquals("23514", assertThrows(SQLException.class, () ->
					R3HistoryStore.record(connection, second, new R3Context(2, null, null),
							second.source().measuredAt(), false, List.of(periodic))).getSQLState());
			connection.rollback();

			R3HistoryStore.record(connection, first, context, first.source().measuredAt(), false, List.of(periodic));
			R3HistoryStore.record(connection, second, context, second.source().measuredAt(), false,
					List.of(periodic, voltage));
			R3HistoryStore.record(connection, second, context, second.source().measuredAt(), false,
					List.of(periodic, voltage));
			connection.commit();
		}

		var history = new R3HistoryReader(database);
		var page = history.list(new Filter("str1", null, null, null, "FRESH", null, 1, null));
		assertEquals(1, page.records().size());
		assertEquals(2, page.records().getFirst().reasons().size());
		assertTrue(page.nextCursor() != null);
		var next = history.list(new Filter("str1", null, null, null, "FRESH", null, 1, page.nextCursor()));
		assertEquals(1, next.records().getFirst().reasons().size());
		var voltage = history.list(new Filter("str1", null, null, "VOLTAGE_OUTSIDE_FLOAT_BAND", null, null, 10, null));
		assertEquals(page.records(), voltage.records());
		var detail = history.get(voltage.records().getFirst().id());
		assertEquals(500, ((Number) detail.usedConfig().get("rated_resistance_uohm")).doubleValue(), 0);
		assertTrue(detail.cells().isEmpty());

		try (var connection = source.getConnection(); var statement = connection.createStatement()) {
			statement.execute("""
					INSERT INTO bms.alarm_occurrence (string_id, alarm_type, subject_key, status, condition_active,
					    raised_at, condition_cleared_at, cleared_at, trigger_source_generation,
					    trigger_source_sequence, trigger_captured_at, trigger_lifecycle_rule_version,
					    trigger_raise_samples, trigger_clear_samples, trigger_hysteresis_value,
					    trigger_hysteresis_unit, trigger_latching, trigger_policy_epoch,
					    trigger_observed_value, trigger_threshold_value, trigger_unit)
					SELECT id, 'BATTERY_VOLTAGE_LOW', 'STRING', 'CLEARED', false, now(), now(), now(),
					    id, 1, now(), 1, 2, 2, 1, 'V', false, 1, 190, 200, 'V'
					FROM bms.battery_string;

					INSERT INTO bms.alarm_transition (occurrence_id, action_id, transition_type, occurred_at,
					    to_status, observed_value, threshold_value, lifecycle_rule_version)
					SELECT o.id, a.id, t.kind, now(), t.status, t.observed, 200, 1
					FROM bms.alarm_occurrence o CROSS JOIN (SELECT min(id) AS id FROM bms.audit_action) a
					CROSS JOIN (VALUES ('RAISED', 'ACTIVE', 190), ('CLEARED', 'CLEARED', 210))
					    AS t(kind,status,observed)
					ORDER BY t.observed;
					""");
		}
		var alarms = new MonitoringAlarmStore(database);
		assertTrue(alarms.listR3("str1", false, 0, 10, AlarmFilter.none()).alarms().isEmpty());
		var alarmPage = alarms.listR3("str1", true, 0, 10,
				new AlarmFilter("BATTERY_VOLTAGE_LOW", "CLEARED", null, null, null, null, null));
		assertEquals(1, alarmPage.alarms().size());
		var alarm = alarmPage.alarms().getFirst();
		assertEquals(190, alarm.triggerObservedValue(), 0);
		assertEquals(200, alarm.triggerThresholdValue(), 0);
		assertEquals(2, alarm.transitions().size());
		assertEquals("RAISED", alarm.transitions().getFirst().type());
		assertEquals("CLEARED", alarm.transitions().getLast().type());

		var started = Instant.parse("2026-11-13T10:13:00Z");
		var generation = UUID.randomUUID();
		assertOperatingHistory(database, history, started, generation, oldVersion, store.currentConfigVersion(1));

		try (var connection = source.getConnection(); var statement = connection.createStatement()) {
			statement.execute("""
					INSERT INTO bms.calibration_event (string_id, event_type, status, event_version, measurement_revision,
					    created_at, string_key_at_create, cell_count, rated_capacity_ah, capacity_reference_ah,
					    cutoff_cell_v, float_cell_v, boost_cell_v, float_temp_coefficient_mv, boost_temp_coefficient_mv,
					    current_direction, mapping_version, deadband_a, initial_float_limit_a, periodic_float_limit_a,
					    float_overcurrent_reference_a, charge_current_limit_a, sample_interval_s, freshness_s,
					    voltage_floor_policy, float_stable_minutes, float_tolerance_string_v, float_current_min_a,
					    float_current_max_a, safety_floor_cell_v)
					SELECT id,'INITIAL_BASELINE','ACTIVE',1,0,now(),string_key,24,100,100,1.8,2.25,2.35,0,0,
					    'POSITIVE',1,.2,.1,.2,.3,10,1,60,'CELL_MINIMUM',10,1,0,1,1.7 FROM bms.battery_string;
					INSERT INTO bms.calibration_step (step_kind,event_id,step_type,step_order)
					SELECT 'STAGE',id,'DISCHARGE',1 FROM bms.calibration_event;
					INSERT INTO bms.calibration_run (step_id,attempt_number,state,execution_epoch,included_in_report)
					SELECT id,1,'ACTIVE',1,false FROM bms.calibration_step;
					INSERT INTO bms.measurement_use (measurement_id, selected_at, purpose)
					SELECT id, measured_at, 'HISTORY' FROM bms.measurement WHERE id=3;
					INSERT INTO bms.measurement_reason (use_id, ordinal, reason_code)
					SELECT id, 1, 'PERIODIC_30M' FROM bms.measurement_use WHERE measurement_id=3;
					INSERT INTO bms.measurement_use (measurement_id, run_id, selected_at, purpose)
					SELECT 3, id, now(), 'CALIBRATION' FROM bms.calibration_run;
					""");
		}
		var retention = new OperatingHistoryRetentionStore(database);
		assertEquals(1, retention.countExpired(started));
		assertEquals(1, retention.deleteExpired(started));
		assertEquals(0, retention.deleteExpired(started));
		assertThrows(IllegalArgumentException.class, () -> history.get(1));
		assertEquals(2, history.get(2).record().reasons().size());
		assertEquals(3, history.get(3).record().id());

		var batchStore = new BmsFirstFullBatchStoreImpl();
		var batchDatabase = BmsFirstFullBatchStoreImpl.class.getDeclaredField("database");
		batchDatabase.setAccessible(true);
		batchDatabase.set(batchStore, database);
		var outcomes = IntStream.rangeClosed(1, 24).boxed().collect(Collectors.toMap(
				cell -> "bmsHuasuTa-str1-cell" + cell, cell -> Outcome.SUCCESS));
		assertFalse(batchStore.save("bridge0", new CompletedBatch(generation.toString(), 1, 0, 1000, outcomes)));
		outcomes.put("bmsHuasuTc-str1", Outcome.SUCCESS);
		assertTrue(batchStore.save("bridge0", new CompletedBatch(generation.toString(), 2, 0, 2000, outcomes)));
		try (var connection = source.getConnection(); var statement = connection.createStatement();
				var row = statement.executeQuery("SELECT batch_id, cardinality(source_ids) FROM bms.bridge_checkpoint")) {
			assertTrue(row.next());
			assertEquals(2, row.getLong(1));
			assertEquals(25, row.getInt(2));
		}

		var at = started.plusSeconds(180);
		var missing = frame(generation, 4, at, oldVersion);
		missing = new BmsMonitoringSnapshot(missing.stringKey(), BmsMonitoringSnapshot.NO_SOURCE_GENERATION, 0,
				at, null, CurrentQuality.COMMUNICATION_FAILED, true, null, missing.string(), Map.of(), null,
				ActiveCalibrationContext.none(), missing.operatingMode(), missing.currentDirectionMapping(),
				Set.of(), 0, List.of(), "NO_MEASUREMENT");
		var lifecycle = AlarmLifecyclePolicy.defaults();
		alarms.process(missing, lifecycle, at);
		var sensorFilter = new AlarmFilter("SENSOR_MODULE_FAILURE", null, null, null, null, null, null);
		assertEquals(1, alarms.listR3("str1", false, 0, 10, sensorFilter).alarms().size());
		for (int index = 1; index <= 3; index++) {
			var recoveredAt = at.plusSeconds(index);
			alarms.process(frame(generation, 4 + index, recoveredAt, oldVersion), lifecycle, recoveredAt);
		}
		var recovered = alarms.listR3("str1", true, 0, 10, sensorFilter).alarms().stream()
				.filter(row -> row.cellIndex() == null).findFirst().orElseThrow();
		assertEquals("CLEARED", recovered.status());
		assertEquals(List.of("RAISED", "CONDITION_CLEARED", "CLEARED"),
				recovered.transitions().stream().map(row -> row.type()).toList());

		var mail = new io.openems.edge.bms.service.email.implement.persistence.AlarmEmailStore(database);
		var mailSettings = new io.openems.edge.bms.service.email.contracts.EmailAlertService.Settings(
				true, "localhost", 2525, "NONE", "", false, "bms@example.test", "R3",
				List.of("operator@example.test"), List.of("SENSOR_MODULE_FAILURE"), true, 30);
		var mailAt = at.plusSeconds(5);
		mail.enqueue(mailSettings, mailAt);
		mail.enqueue(mailSettings, mailAt);
		assertEquals(2, mail.statuses().size());
		var raised = mail.claim(mailAt);
		assertEquals("RAISED", raised.kind());
		mail.complete(raised, false, mailAt);
		var cleared = mail.claim(mailAt);
		assertEquals("CLEARED", cleared.kind());
		mail.complete(cleared, true, mailAt);
		assertEquals(null, mail.claim(mailAt.plusSeconds(59)));
		var retry = mail.claim(mailAt.plusSeconds(60));
		assertEquals(raised.id(), retry.id());
		assertEquals(2, retry.attempts());
		mail.complete(retry, true, mailAt.plusSeconds(60));
		assertTrue(mail.statuses().stream().allMatch(status -> "SENT".equals(status.lastDeliveryStatus())));

		var nextFailureAt = mailAt.plusSeconds(120);
		var nextFailure = new BmsMonitoringSnapshot(missing.stringKey(), BmsMonitoringSnapshot.NO_SOURCE_GENERATION, 0,
				nextFailureAt, null, CurrentQuality.COMMUNICATION_FAILED, true, null, missing.string(), Map.of(), null,
				ActiveCalibrationContext.none(), missing.operatingMode(), missing.currentDirectionMapping(),
				Set.of(), 0, List.of(), "NO_MEASUREMENT");
		alarms.process(nextFailure, lifecycle, nextFailureAt);
		mail.enqueue(mailSettings, nextFailureAt);
		var secondRaise = mail.claim(nextFailureAt);
		assertEquals("RAISED", secondRaise.kind());
		assertNotEquals(raised.occurrenceId(), secondRaise.occurrenceId());
		mail.complete(secondRaise, true, nextFailureAt);
		var reminderAt = nextFailureAt.plusSeconds(3600);
		mail.enqueue(mailSettings, reminderAt);
		mail.enqueue(mailSettings, reminderAt);
		var reminder = mail.claim(reminderAt);
		assertEquals("REMINDER", reminder.kind());
		assertEquals(secondRaise.occurrenceId(), reminder.occurrenceId());
		assertEquals(secondRaise.recipient(), reminder.recipient());
		mail.complete(reminder, true, reminderAt);
		assertNull(mail.claim(reminderAt));
		for (int index = 1; index <= 3; index++) {
			var recoveredAt = reminderAt.plusSeconds(index);
			alarms.process(frame(generation, 7 + index, recoveredAt, oldVersion), lifecycle, recoveredAt);
		}
		var nextReminderAt = reminderAt.plusSeconds(3600);
		mail.enqueue(mailSettings, nextReminderAt);
		var secondClear = mail.claim(nextReminderAt);
		assertEquals("CLEARED", secondClear.kind());
		assertEquals(secondRaise.occurrenceId(), secondClear.occurrenceId());
		mail.complete(secondClear, true, nextReminderAt);
		assertNull(mail.claim(nextReminderAt));

		var lowCell = BmsMonitoringSnapshot.Alarm.LOW_CELL_VOLTAGE;
		for (int i = 1; i <= 3; i++) {
			var capturedAt = nextReminderAt.plusSeconds(i);
			var low = frame(generation, 20 + i, capturedAt, oldVersion);
			var observation = new BmsMonitoringSnapshot(low.stringKey(), low.snapshotGeneration(), low.snapshotSequence(),
					capturedAt, capturedAt.toEpochMilli(), CurrentQuality.FRESH, false, null, low.string(), low.cells(),
					low.thresholds(), ActiveCalibrationContext.none(), low.operatingMode(), low.currentDirectionMapping(),
					Set.of(lowCell), 1, List.of(new BmsMonitoringSnapshot.AlarmDetail(lowCell, 1, 1.875, 2.0, "Low cell")), null);
			alarms.process(observation, lifecycle, capturedAt);
		}
		var lowFilter = new AlarmFilter(lowCell.name(), null, null, null, null, null, null);
		var percentageRule = alarms.listR3("str1", false, 0, 10, lowFilter).alarms().getFirst();
		assertEquals("THRESHOLD_FRACTION", percentageRule.hysteresisUnit());
		assertEquals("RAISED", percentageRule.transitions().getFirst().type());

		store.delete(updated);
		assertFalse(store.findByIndex(1).isPresent());
		assertTrue(store.list().isEmpty());
		try (var connection = source.getConnection(); var query = connection.createStatement();
				var rows = query.executeQuery("""
						SELECT (SELECT count(*) FROM bms.battery_string_config_version),
						       (SELECT count(*) FROM bms.string_change),
						       (SELECT count(*) FROM bms.audit_action WHERE command_code IN ('SAVE_STRING_CONFIG','DELETE_STRING_CONFIG')),
						       (SELECT count(*) FROM pg_tables WHERE schemaname='bms')
						""")) {
			assertTrue(rows.next());
			assertEquals(2, rows.getInt(1));
			assertEquals(3, rows.getInt(2));
			assertEquals(3, rows.getInt(3));
			assertEquals(29, rows.getInt(4));
		}

		var auth = new PlatformAuthenticationServiceImpl();
		var field = PlatformAuthenticationServiceImpl.class.getDeclaredField("database");
		field.setAccessible(true);
		field.set(auth, database);
		var bootstrap = PlatformAuthenticationServiceImpl.class.getDeclaredMethod("bootstrapAdministrator",
				String.class, String.class, char[].class);
		bootstrap.setAccessible(true);
		var fixturePassword = UUID.randomUUID().toString();
		assertEquals(true, bootstrap.invoke(auth, "r3-test-admin", "R3 test", fixturePassword.toCharArray()));
		assertEquals(false, bootstrap.invoke(auth, "r3-test-extra", "R3 extra", fixturePassword.toCharArray()));
		assertTrue(auth.authenticate("r3-test-admin", "invalid".toCharArray()).isEmpty());
		var login = auth.authenticate("r3-test-admin", fixturePassword.toCharArray()).orElseThrow();
		assertTrue(auth.authenticateToken(login.token()).orElseThrow().hasRole(PlatformRole.PLATFORM_ADMIN));
		var events = new CalibrationEventStore();
		var eventDatabase = CalibrationEventStore.class.getDeclaredField("database");
		eventDatabase.setAccessible(true);
		eventDatabase.set(events, database);
		var principal = auth.authenticateToken(login.token()).orElseThrow();

		var config = CalibrationTestFixtures.initial(DischargeCurrentDirection.NEGATIVE);
		var restored = store.synchronize(definition(550));
		assertEquals(initial.id(), restored.id());
		var draft = events.create(new CreateCommand(initial.id(), config, null, principal));
		assertEquals(EventStatus.DRAFT, draft.event().status());
		assertEquals(draft.configuration(), events.get(draft.event().id()).configuration());
		assertEquals(principal.id(), events.get(draft.event().id()).event().createdBy());
		assertTrue(events.list(initial.id()).stream().anyMatch(event -> event.id() == draft.event().id()));
		var restoredVersion = store.currentConfigVersion(1);
		store.delete(restored, principal.id());
		try (var connection = source.getConnection(); var query = connection.prepareStatement("""
				SELECT a.actor_account_id, sc.before_config_present, sc.after_config_present,
				    sc.before_config_version_id, sc.after_config_version_id
				FROM bms.string_change sc JOIN bms.audit_action a ON a.id=sc.action_id
				WHERE sc.string_id=? AND a.command_code='DELETE_STRING_CONFIG'
				ORDER BY a.id DESC LIMIT 1
				""")) {
			query.setObject(1, initial.id());
			try (var rows = query.executeQuery()) {
				assertTrue(rows.next());
				assertEquals(principal.id(), rows.getObject(1, UUID.class));
				assertTrue(rows.getBoolean(2));
				assertFalse(rows.getBoolean(3));
				assertEquals(restoredVersion, rows.getObject(4, Long.class));
				assertEquals(restoredVersion, rows.getObject(5, Long.class));
			}
		}
		assertThrows(IllegalArgumentException.class, () -> events.start(draft.event().id(), 1, principal));
		assertEquals(EventStatus.DRAFT, events.get(draft.event().id()).event().status());
		store.synchronize(definition(560, 120));
		var policyService = new io.openems.edge.bms.service.alarms.implement.AlarmPolicyServiceImpl();
		var policyDatabase = policyService.getClass().getDeclaredField("database");
		policyDatabase.setAccessible(true);
		policyDatabase.set(policyService, database);
		var beforePolicy = policyService.get("str1");
		var current = beforePolicy.policy();
		var thresholds = new io.openems.edge.bms.service.monitoring.model.AlarmPolicy.Thresholds(
				current.lowCellDeviationFraction(), current.highCellDeviationFraction(), current.batteryVoltageLowV(),
				current.batteryVoltageHighV(), current.resistanceBaselineMultiplier(), current.cellTemperatureAboveAverageC(),
				current.cellTemperatureAboveAmbientC(), current.floatCurrentBaselineMultiplier(),
				current.chargeOvercurrentCapacityFraction(), current.lowSocPct(), 41, current.midpointImbalanceV());
		var savedPolicy = policyService.save("str1", beforePolicy.version(),
				io.openems.edge.bms.service.monitoring.model.AlarmPolicy.Mode.CUSTOM,
				thresholds, principal.username());
		assertEquals(beforePolicy.version() + 1, savedPolicy.version());
		assertEquals(41, savedPolicy.policy().highAmbientTemperatureC(), 0);
		assertThrows(IllegalArgumentException.class, () -> policyService.save("str1", beforePolicy.version(),
				savedPolicy.mode(), savedPolicy.policy(), principal.username()));
		var retained = alarms.listR3("str1", true, 0, 10, sensorFilter).alarms().stream()
				.filter(row -> row.id() == recovered.id()).findFirst().orElseThrow();
		assertEquals(recovered, retained);

		assertEquals(120, events.get(draft.event().id()).configuration().ratedCapacityAh(), 0);
		var active = events.start(draft.event().id(), 1, principal);
		assertEquals(EventStatus.ACTIVE, active.event().status());
		assertEquals(2, active.event().eventVersion());
		assertEquals(24, active.configuration().cellCount());
		assertEquals(120, active.configuration().ratedCapacityAh(), 0);
		store.synchronize(definition(570, 140));
		assertEquals(120, events.get(active.event().id()).configuration().ratedCapacityAh(), 0);
		assertEquals(active.stages().getFirst().id(), active.event().currentStageId().longValue());
		assertEquals(active.event(), events.get(active.event().id()).event());
		assertThrows(RuntimeException.class, () -> events.start(active.event().id(), 1, principal));


		var code = "BATTERY_CHARGER_CONNECTIONS_CHECKED";
		var evidence = events.appendEvidence(new ManualEvidenceCommand(active.event().id(),
				active.event().currentStageId(), active.event().eventVersion(), code, "PASS", null, null,
				null, null, null, null, null, "Checked", null), principal);
		assertFalse(evidence.missingEvidence().contains(code));
		assertEquals(3, evidence.event().eventVersion());

		var initialStage = evidence.event().currentStageId();
		assertThrows(IllegalArgumentException.class, () -> events.executeAction(
				new ExecuteActionCommand(active.event().id(), initialStage, ActionCode.COMPLETE_STAGE, 3, null, List.of()),
				principal, CalibrationActionPolicy::derive));
		for (var item : List.of("LOAD_MCB_OPEN_CONFIRMED", "SAFETY_VISUAL_INSPECTION_CONFIRMED",
				"OPEN_CIRCUIT_VOLTAGE_REVIEWED")) {
			evidence = events.appendEvidence(new ManualEvidenceCommand(active.event().id(), initialStage,
					evidence.event().eventVersion(), item, "PASS", null, null, null, null, null, null,
					null, "Checked", null), principal);
		}
		var charged = events.executeAction(new ExecuteActionCommand(active.event().id(), initialStage,
				ActionCode.COMPLETE_STAGE, evidence.event().eventVersion(), null, List.of()),
				principal, CalibrationActionPolicy::derive);
		assertEquals("INITIAL_CHARGE", charged.stages().get(1).type().name());
		assertEquals(charged.stages().get(1).id(), charged.event().currentStageId().longValue());

		var chargeStage = charged.event().currentStageId();
		var boost = charged.processes().stream().filter(item -> item.calibrationStageId() == chargeStage)
				.findFirst().orElseThrow();
		assertThrows(IllegalArgumentException.class, () -> events.startProcess(new StartProcessCommand(
				active.event().id(), chargeStage, boost.id(), charged.event().eventVersion()), principal));
		var setup = events.appendEvidence(new ManualEvidenceCommand(active.event().id(), chargeStage,
				charged.event().eventVersion(), "CHARGE_SETPOINTS_REVIEWED", "PASS", null, null, null,
				null, null, null, null, "Checked", null), principal);
		var running = events.startProcess(new StartProcessCommand(active.event().id(), chargeStage,
				boost.id(), setup.event().eventVersion()), principal);
		assertEquals(ProcessState.ACTIVE, running.processes().stream().filter(item -> item.id() == boost.id())
				.findFirst().orElseThrow().state());

		var worker = events.activeWorkerEvents().getFirst();
		var chargeAlarm = BmsMonitoringSnapshot.Alarm.CHARGE_OVERCURRENT;
		var chargeFilter = new AlarmFilter(chargeAlarm.name(), null, null, null, null, null, null);
		var context = new ActiveCalibrationContext(worker.eventId(), worker.stageId(), worker.processId(),
				worker.configuration().eventType().name(), worker.stageType().name(), worker.processType(),
				worker.configuration().chargeCurrentLimitA(), worker.processAttemptNumber());
		var chargeAt = Instant.ofEpochMilli(1_800_000_000_000L);
		var chargeGeneration = UUID.randomUUID();
		for (int i = 1; i <= 3; i++) {
			var observedAt = chargeAt.plusSeconds(i);
			alarms.process(chargeAlarmFrame(chargeGeneration, i, observedAt, oldVersion, context, 12.0),
					lifecycle, observedAt);
		}
		var firstChargeAlarm = alarms.listR3("str1", false, 0, 10, chargeFilter).alarms().getFirst();
		assertEquals(context, firstChargeAlarm.activeCalibration());
		assertEquals(15.0, firstChargeAlarm.triggerObservedValue(), 0);
		assertEquals(12.0, firstChargeAlarm.triggerThresholdValue(), 0);
		for (int i = 4; i <= 6; i++) {
			var observedAt = chargeAt.plusSeconds(i);
			alarms.process(chargeAlarmFrame(chargeGeneration, i, observedAt, oldVersion, context, null),
					lifecycle, observedAt);
		}
		for (int i = 7; i <= 9; i++) {
			var observedAt = chargeAt.plusSeconds(i);
			alarms.process(chargeAlarmFrame(chargeGeneration, i, observedAt, oldVersion, context, 13.0),
					lifecycle, observedAt);
		}
		var chargeHistory = alarms.listR3("str1", true, 0, 10, chargeFilter).alarms();
		assertEquals(2, chargeHistory.size());
		assertNotEquals(firstChargeAlarm.id(), chargeHistory.getFirst().id());
		assertEquals(13.0, chargeHistory.getFirst().triggerThresholdValue(), 0);
		var closedChargeAlarm = chargeHistory.getLast();
		assertEquals(firstChargeAlarm.id(), closedChargeAlarm.id());
		assertEquals(context, closedChargeAlarm.activeCalibration());
		assertEquals(12.0, closedChargeAlarm.triggerThresholdValue(), 0);
		assertEquals(chargeAt.plusSeconds(3), closedChargeAlarm.raisedAt());
		assertEquals(chargeAt.plusSeconds(6), closedChargeAlarm.clearedAt());
		assertEquals(List.of("RAISED", "CONDITION_CLEARED", "CLEARED"),
				closedChargeAlarm.transitions().stream().map(row -> row.type()).toList());

		var volts = new double[worker.configuration().cellCount()];
		java.util.Arrays.fill(volts, worker.configuration().boostVoltagePerCell());
		var tick = Instant.parse("2027-01-15T08:29:30Z").toEpochMilli();
		var firstCharge = CalibrationTestFixtures.measurement(worker.configuration(), 1, tick, 2, 25, volts);
		var monitor = new io.openems.edge.bms.service.calibration.implement.monitors.ChargeStageMonitor();
		var evaluation = monitor.evaluate(worker.configuration(), worker.stageType(), firstCharge, null, tick);
		var write = new io.openems.edge.bms.service.calibration.model.CalibrationEventModels.SampleWrite(
				firstCharge, evaluation, "VALID", null, tick);
		assertTrue(events.persistWorkerEvaluation(worker, write));
		assertFalse(events.persistWorkerEvaluation(worker, write));
		var reloaded = events.activeWorkerEvents().getFirst();
		assertEquals(worker.processId(), reloaded.processId());
		assertEquals(tick, reloaded.runtimeCheckpoint().getAsJsonObject().get("startedAt").getAsLong());

		try (var connection = source.getConnection(); var setupDischarge = connection.createStatement()) {
			setupDischarge.execute("""
					UPDATE bms.calibration_event SET current_stage_run_id=1, discharge_method='C10',
					    endpoint_mode='FULL_CUTOFF', rated_capacity_ah=101 WHERE id=1;
					UPDATE bms.calibration_step SET current_run_id=1 WHERE id=1;
					INSERT INTO bms.calibration_step (step_kind,parent_stage_id,step_type,step_order)
					VALUES ('PROCESS',1,'CONTROLLED_DISCHARGE',0);
					INSERT INTO bms.calibration_run (step_id,parent_stage_run_id,attempt_number,state,execution_epoch,included_in_report)
					SELECT id,1,1,'ACTIVE',1,false FROM bms.calibration_step WHERE parent_stage_id=1;
					UPDATE bms.calibration_step p SET current_run_id=r.id FROM bms.calibration_run r
					WHERE r.step_id=p.id AND p.parent_stage_id=1;
					""");
		}
		var dischargeMonitor = new io.openems.edge.bms.service.calibration.implement.monitors.DischargeStageMonitor();
		var gson = new com.google.gson.Gson();
		for (int n = 1; n <= 3; n++) {
			var expected = events.activeWorkerEvents().stream().filter(item -> item.eventId() == 1).findFirst().orElseThrow();
			var atDischarge = tick + n * 10_000;
			var dischargeVolts = new double[24];
			java.util.Arrays.fill(dischargeVolts, n == 3 ? 1.79 : 2.1);
			var fixture = CalibrationTestFixtures.measurement(expected.configuration(), n, atDischarge, expected.configuration().currentDirection() == DischargeCurrentDirection.NEGATIVE ? -936 : 936, 25, dischargeVolts);
			var versioned = gson.toJsonTree(fixture).getAsJsonObject();
			versioned.addProperty("configVersionId", oldVersion);
			var actual = gson.fromJson(versioned, fixture.getClass());
			var checkpoint = gson.fromJson(expected.runtimeCheckpoint(),
					io.openems.edge.bms.service.calibration.implement.monitors.DischargeStageMonitor.Checkpoint.class);
			var outcome = dischargeMonitor.evaluate(expected.configuration(), expected.stageType(), actual, checkpoint, atDischarge);
			assertTrue(events.persistWorkerEvaluation(expected,
					new io.openems.edge.bms.service.calibration.model.CalibrationEventModels.SampleWrite(
							actual, outcome, "VALID", null, atDischarge)));
		}
		try (var connection = source.getConnection(); var query = connection.createStatement();
				var row = query.executeQuery("""
						SELECT u.raw_used_ah,r.milestone_value,r.milestone_type FROM bms.measurement_use u
						JOIN bms.measurement_reason r ON r.use_id=u.id WHERE r.reason_code='DOD_MILESTONE_5_PERCENT'
						""")) {
			assertTrue(row.next());
			assertEquals(5.2, row.getDouble(1), 1e-9);
			assertEquals(5.05, row.getDouble(2), 1e-9);
			assertEquals("DISCHARGED_AH", row.getString(3));
		}
		try (var connection = source.getConnection(); var query = connection.createStatement();
				var row = query.executeQuery("SELECT count(*) FROM bms.calibration_cell WHERE cutoff_initialized")) {
			assertTrue(row.next());
			assertEquals(24, row.getInt(1));
		}

		var cutoff = events.samples(1).stream().filter(sample -> "CUTOFF".equals(sample.persistenceReason()))
				.findFirst().orElseThrow();
		assertEquals(24, cutoff.cells().size());
		assertEquals(5.2, cutoff.rawUsedAh(), 1e-9);
		assertEquals(500, ((Number) cutoff.usedConfig().get("rated_resistance_uohm")).doubleValue(), 0);
		try (var connection = source.getConnection(); var query = connection.createStatement();
				var row = query.executeQuery("""
						SELECT milestone_type, milestone_value
						FROM bms.measurement_reason WHERE reason_code='CUTOFF'
						""")) {
			assertTrue(row.next());
			assertEquals("CUTOFF", row.getString(1));
			assertEquals(1.8, row.getDouble(2), 1e-9);
			assertFalse(row.next());
		}

		try (var connection = source.getConnection(); var calibrationUse = connection.prepareStatement("""
				SELECT measurement_id,run_id FROM bms.measurement_use WHERE id=? AND purpose='CALIBRATION'
				""")) {
			connection.setAutoCommit(false);
			calibrationUse.setLong(1, cutoff.id());
			long measurementId;
			long dischargeRunId;
			try (var rows = calibrationUse.executeQuery()) {
				assertTrue(rows.next());
				measurementId = rows.getLong(1);
				dischargeRunId = rows.getLong(2);
			}
			var sample = MeasurementSampleStore.loadR3(connection, measurementId);
			var dueAt = Instant.parse("2027-01-15T08:30:00Z");
			assertEquals(dueAt, sample.source().measuredAt());
			var periodic = new Reason(Code.PERIODIC_30M, 1, dueAt, null, null, null, null);
			assertEquals(measurementId, R3HistoryStore.record(connection, sample, new R3Context(1, null, null),
					dueAt, false, List.of(periodic)));
			try (var query = connection.prepareStatement("""
					SELECT u.id,u.purpose,u.run_id,r.reason_code,r.due_at
					FROM bms.measurement_use u JOIN bms.measurement_reason r ON r.use_id=u.id
					WHERE u.measurement_id=? AND r.reason_code IN ('CUTOFF','PERIODIC_30M')
					ORDER BY u.purpose
					""")) {
				query.setLong(1, measurementId);
				try (var rows = query.executeQuery()) {
					assertTrue(rows.next());
					assertEquals(cutoff.id(), rows.getLong(1));
					assertEquals("CALIBRATION", rows.getString(2));
					assertEquals(dischargeRunId, rows.getLong(3));
					assertEquals("CUTOFF", rows.getString(4));
					assertNull(rows.getTimestamp(5));
					assertTrue(rows.next());
					assertNotEquals(cutoff.id(), rows.getLong(1));
					assertEquals("HISTORY", rows.getString(2));
					assertNull(rows.getObject(3));
					assertEquals("PERIODIC_30M", rows.getString(4));
					assertEquals(dueAt, rows.getTimestamp(5).toInstant());
					assertFalse(rows.next());
				}
			}
			connection.rollback();
		}

		try (var connection = source.getConnection(); var sql = connection.createStatement()) {
			sql.execute("""
					UPDATE bms.calibration_event SET status='COMPLETED',closed_at=now(),current_stage_run_id=NULL WHERE id=1;
					UPDATE bms.calibration_run r SET state='COMPLETED',approved_at=now()
					FROM bms.calibration_step p WHERE p.id=r.step_id AND p.parent_stage_id=1;
					SELECT bms.publish_initial_baseline_curve(current_run_id) FROM bms.calibration_step WHERE parent_stage_id=1;
					SELECT bms.publish_initial_baseline_curve(current_run_id) FROM bms.calibration_step WHERE parent_stage_id=1;
					""");
		}
		var curve = events.get(1).referenceCurve();
		assertEquals(48, curve.pointCount());
		var points = events.curvePoints(1, curve.calibrationProcessId(), curve.processAttemptNumber(), 1, 0, 2);
		assertEquals(2, points.total());
		assertEquals(0, points.points().getFirst().milestonePercent(), 0);
		assertEquals(100, points.points().getLast().normalizedActualDodPercent(), 0);
		assertTrue(events.curvePoints(1, curve.calibrationProcessId(), curve.processAttemptNumber(), 1, 2, 2)
				.points().isEmpty());

		assertThrows(IllegalArgumentException.class, () -> events.create(new CreateCommand(initial.id(),
				CalibrationTestFixtures.sixMonth(DischargeCurrentDirection.NEGATIVE, 50), null, principal)));
		var selected = events.selectR3Baseline(initial.id(), 1, principal);
		assertTrue(selected.referenceCurve().activeBaseline());
		assertTrue(events.selectR3Baseline(initial.id(), 1, principal).referenceCurve().activeBaseline());
		try (var connection = source.getConnection(); var query = connection.createStatement();
				var row = query.executeQuery("SELECT count(*) FROM bms.audit_action WHERE command_code='SELECT_BASELINE'")) {
			assertTrue(row.next());
			assertEquals(1, row.getInt(1));
		}

		var failed = events.executeAction(new ExecuteActionCommand(running.event().id(), chargeStage,
				ActionCode.FAIL_STAGE, running.event().eventVersion(), "No valid measurements",
				List.of("FAIL_BLOCKS_EVENT")), principal, CalibrationActionPolicy::derive);
		assertEquals(EventStatus.BLOCKED, failed.event().status());
		assertEquals(ProcessState.FAILED, failed.processes().stream().filter(item -> item.id() == boost.id())
				.findFirst().orElseThrow().state());
		var aborted = events.executeAction(new ExecuteActionCommand(failed.event().id(), chargeStage,
				ActionCode.ABORT_EVENT, failed.event().eventVersion(), "Sensor signals unavailable",
				List.of("ABORT_IS_FINAL")), principal, CalibrationActionPolicy::derive);
		assertEquals(EventStatus.ABORTED, aborted.event().status());
		assertTrue(events.activeWorkerEvents().stream().noneMatch(event -> event.eventId() == aborted.event().id()));
		var abortedHistory = events.history(aborted.event().id());
		assertEquals("ABORT_EVENT", abortedHistory.transitions().getLast().action());
		assertEquals("Sensor signals unavailable", abortedHistory.transitions().getLast().reason());
		assertTrue(abortedHistory.evidence().stream().anyMatch(item -> code.equals(item.evidenceType())));

		var sixMonthConfig = CalibrationTestFixtures.sixMonth(DischargeCurrentDirection.NEGATIVE, 50);
		assertThrows(IllegalArgumentException.class,
				() -> events.create(new CreateCommand(initial.id(), sixMonthConfig, 999L, principal)));
		var sixMonth = events.create(new CreateCommand(initial.id(),
				CalibrationTestFixtures.periodic(DischargeCurrentDirection.NEGATIVE, 50.0), null, principal));
		assertEquals(EventStatus.DRAFT, sixMonth.event().status());
		assertEquals("SIX_MONTH_INSPECTION", sixMonth.event().eventType().name());
		assertEquals(Long.valueOf(1), sixMonth.referenceCalibrationEventId());
		assertEquals(50, sixMonth.configuration().targetDodPercent(), 0);
		assertEquals(5.2, sixMonth.configuration().capacityReferenceAh(), 1e-9);
		assertEquals(sixMonth.referenceCalibrationEventId(), events.get(sixMonth.event().id()).referenceCalibrationEventId());
		assertThrows(IllegalArgumentException.class, () -> events.create(new CreateCommand(initial.id(),
				CalibrationTestFixtures.periodic(DischargeCurrentDirection.NEGATIVE, null), null, principal)));
		store.synchronize(definition(570, 150));
		assertEquals(150, events.get(sixMonth.event().id()).configuration().ratedCapacityAh(), 0);
		long otherBaseline;
		try (var connection = source.getConnection(); var sql = connection.prepareStatement("""
				INSERT INTO bms.calibration_event (string_id,event_type,status,event_version,measurement_revision,
				    created_at,closed_at,string_key_at_create,cell_count,rated_capacity_ah,capacity_reference_ah,
				    cutoff_cell_v,float_cell_v,boost_cell_v,float_temp_coefficient_mv,boost_temp_coefficient_mv,
				    current_direction,mapping_version,deadband_a,initial_float_limit_a,periodic_float_limit_a,
				    float_overcurrent_reference_a,charge_current_limit_a,sample_interval_s,freshness_s,discharge_method,
				    endpoint_mode,voltage_floor_policy,float_stable_minutes,float_tolerance_string_v,float_current_min_a,
				    float_current_max_a,safety_floor_cell_v)
				SELECT string_id,event_type,status,event_version,measurement_revision,now(),now(),string_key_at_create,
				    cell_count,rated_capacity_ah,capacity_reference_ah,cutoff_cell_v,float_cell_v,boost_cell_v,
				    float_temp_coefficient_mv,boost_temp_coefficient_mv,current_direction,mapping_version,deadband_a,
				    initial_float_limit_a,periodic_float_limit_a,float_overcurrent_reference_a,charge_current_limit_a,
				    sample_interval_s,freshness_s,discharge_method,endpoint_mode,voltage_floor_policy,float_stable_minutes,
				    float_tolerance_string_v,float_current_min_a,float_current_max_a,safety_floor_cell_v
				FROM bms.calibration_event WHERE id=1 RETURNING id
				"""); var row = sql.executeQuery()) {
			assertTrue(row.next());
			otherBaseline = row.getLong(1);
		}
		try (var connection = source.getConnection(); var sql = connection.prepareStatement("""
				WITH stage AS (
				    INSERT INTO bms.calibration_step (step_kind,event_id,step_type,step_order)
				    VALUES ('STAGE',?,'DISCHARGE',0) RETURNING id
				), process AS (
				    INSERT INTO bms.calibration_step (step_kind,parent_stage_id,step_type,step_order)
				    SELECT 'PROCESS',id,'CONTROLLED_DISCHARGE',0 FROM stage RETURNING id
				), candidate AS (
				    INSERT INTO bms.calibration_run (step_id,attempt_number,state,execution_epoch,included_in_report,
				        approved_at,result_published_at,result_integrity_status)
				    SELECT id,1,'COMPLETED',1,true,now(),now(),'VALID' FROM process RETURNING id
				)
				INSERT INTO bms.calibration_curve_point
				    (run_id,cell_index,point_order,sample_id,milestone_pct,discharged_ah,normalized_actual_dod_pct,cell_voltage_v)
				SELECT candidate.id,c.cell_index,c.point_order,c.sample_id,c.milestone_pct,c.discharged_ah,
				    c.normalized_actual_dod_pct,c.cell_voltage_v
				FROM candidate CROSS JOIN bms.calibration_curve_point c
				""")) {
			sql.setLong(1, otherBaseline);
			assertEquals(48, sql.executeUpdate());
		}
		assertTrue(events.get(otherBaseline).referenceCurve() != null);
		assertThrows(io.openems.edge.bms.service.calibration.implement.CalibrationConflictException.class,
				() -> events.selectR3Baseline(initial.id(), otherBaseline, principal));
		var sixMonthStarted = events.start(sixMonth.event().id(), sixMonth.event().eventVersion(), principal);
		assertEquals(List.of("PREREQUISITES", "PRE_DISCHARGE_FLOAT", "WAITING_FOR_LOAD", "DISCHARGE",
				"LOAD_DISCONNECT", "RECHARGE", "POST_RECHARGE_FLOAT", "BASELINE_CAPTURE", "COMPLETION"),
				sixMonthStarted.stages().stream().map(stage -> stage.type().name()).toList());
		var sixMonthVoc = sixMonthStarted.processes().stream()
				.filter(process -> "VOC_BASELINE_CAPTURE".equals(process.type())).findFirst().orElseThrow();
		assertEquals(sixMonthStarted.stages().get(7).id(), sixMonthVoc.calibrationStageId());
		assertTrue(sixMonthStarted.missingEvidence().contains("VOC_BASELINE_CONFIRMATION"));
		assertFalse(sixMonthStarted.missingEvidence().contains("OPEN_CIRCUIT_VOLTAGE_REVIEWED"));
		assertEquals(sixMonth.referenceCalibrationEventId(), sixMonthStarted.referenceCalibrationEventId());
		assertEquals(sixMonth.configuration().capacityReferenceAh(), sixMonthStarted.configuration().capacityReferenceAh(), 0);
		assertEquals(sixMonthStarted.stages().getFirst(), events.get(sixMonth.event().id()).stages().getFirst());
		assertThrows(io.openems.edge.bms.service.calibration.implement.CalibrationConflictException.class,
				() -> events.selectR3Baseline(initial.id(), otherBaseline, principal));
		var dischargeStage = sixMonthStarted.stages().stream().filter(stage -> stage.type().name().equals("DISCHARGE"))
				.findFirst().orElseThrow();
		long oldDischargeRun;
		try (var connection = source.getConnection(); var stopFixture = connection.prepareStatement("""
				WITH stage_run AS (
				    INSERT INTO bms.calibration_run (step_id,attempt_number,state,execution_epoch,included_in_report)
				    VALUES (?,1,'BLOCKED',1,false) RETURNING id,step_id
				), process_run AS (
				    INSERT INTO bms.calibration_run
				        (step_id,parent_stage_run_id,attempt_number,state,execution_epoch,included_in_report)
				    SELECT p.id,s.id,1,'BLOCKED',1,false FROM stage_run s
				    JOIN bms.calibration_step p ON p.parent_stage_id=s.step_id AND p.step_type='CONTROLLED_DISCHARGE'
				    RETURNING id,step_id
				), current_steps AS (
				    UPDATE bms.calibration_step s SET current_run_id=r.id
				    FROM (SELECT * FROM stage_run UNION ALL SELECT * FROM process_run) r WHERE s.id=r.step_id
				), current_event AS (
				    UPDATE bms.calibration_event SET status='BLOCKED',current_stage_run_id=(SELECT id FROM stage_run)
				    WHERE id=?
				)
				INSERT INTO bms.calibration_runtime (run_id,monitor_kind,execution_epoch,checkpoint_revision,quality,
				    recommendation,accepted_generation,accepted_sequence,accepted_captured_at,accepted_current_measured_at,
				    safety_frozen_used_ah,targets_initialized,comparison_initialized,frame_initialized)
				SELECT id,'DISCHARGE',1,1,'VALID','BLOCKED',?,1,now(),now(),5.2,false,false,false
				FROM process_run RETURNING run_id
				""")) {
			stopFixture.setLong(1, dischargeStage.id());
			stopFixture.setLong(2, sixMonthStarted.event().id());
			stopFixture.setObject(3, UUID.randomUUID());
			try (var row = stopFixture.executeQuery()) {
				assertTrue(row.next());
				oldDischargeRun = row.getLong(1);
			}
		}
		var redo = new RedoStageCommand(sixMonthStarted.event().id(), dischargeStage.id(),
				sixMonthStarted.event().eventVersion(), "Repeat after confirming stop");
		assertThrows(IllegalArgumentException.class, () -> events.redoStage(redo, principal));
		try (var connection = source.getConnection(); var confirm = connection.prepareStatement("""
				WITH action AS (
				    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
				        actor_role_at_action,command_code,outcome)
				    SELECT now(),'ACCOUNT',id,display_name,bms_role,'CONFIRM_DISCHARGE_STOPPED','SUCCESS'
				    FROM bms.account WHERE id=? RETURNING id
				)
				UPDATE bms.calibration_runtime SET safety_confirmed_action_id=(SELECT id FROM action) WHERE run_id=?
				""")) {
			confirm.setObject(1, principal.id());
			confirm.setLong(2, oldDischargeRun);
			assertEquals(1, confirm.executeUpdate());
		}
		var redone = events.redoStage(redo, principal);
		assertEquals(EventStatus.ACTIVE, redone.event().status());
		assertEquals(dischargeStage.id(), redone.event().currentStageId().longValue());
		var newDischargeStage = redone.stages().stream().filter(stage -> stage.id() == dischargeStage.id())
				.findFirst().orElseThrow();
		assertEquals(StageState.ACTIVE, newDischargeStage.state());
		assertEquals(2, newDischargeStage.properties().getAsJsonObject().get("attemptNumber").getAsInt());
		var redoAudit = events.history(redone.event().id()).transitions().getLast();
		assertEquals("REDO_STAGE", redoAudit.action());
		assertEquals("BLOCKED", redoAudit.fromState());
		var dischargeProcess = redone.processes().stream().filter(process -> process.type().equals("CONTROLLED_DISCHARGE"))
				.findFirst().orElseThrow();
		assertEquals(ProcessState.NOT_STARTED, dischargeProcess.state());
		var discharging = events.startProcess(new StartProcessCommand(redone.event().id(), dischargeStage.id(),
				dischargeProcess.id(), redone.event().eventVersion()), principal);
		var closedSixMonth = events.executeAction(new ExecuteActionCommand(discharging.event().id(),
				dischargeStage.id(), ActionCode.ABORT_EVENT, discharging.event().eventVersion(),
				"Acceptance test closed the event", List.of("ABORT_IS_FINAL")), principal, CalibrationActionPolicy::derive);
		assertEquals(EventStatus.ABORTED, closedSixMonth.event().status());
		var stopAudit = events.history(closedSixMonth.event().id()).transitions().getLast();
		assertEquals("ABORT_EVENT", stopAudit.action());
		assertEquals(principal.id(), stopAudit.actorId());
		assertEquals("STOP_UNVERIFIED", stopAudit.evidence().getAsJsonObject().get("safetyState").getAsString());
		assertTrue(events.selectR3Baseline(initial.id(), otherBaseline, principal).referenceCurve().activeBaseline());
		assertEquals(Long.valueOf(1), events.get(sixMonth.event().id()).referenceCalibrationEventId());

		var monthlyConfig = CalibrationTestFixtures.monthly(DischargeCurrentDirection.NEGATIVE);
		var monthly = events.create(new CreateCommand(initial.id(), monthlyConfig, null, principal));
		assertTrue(monthly.stages().isEmpty());
		store.synchronize(definition(570, 160));
		assertEquals(160, events.get(monthly.event().id()).configuration().ratedCapacityAh(), 0);
		var monthlyStarted = events.start(monthly.event().id(), monthly.event().eventVersion(), principal);
		assertEquals(List.of("PREREQUISITES", "MONTHLY_INSPECTION", "COMPLETION"),
				monthlyStarted.stages().stream().map(stage -> stage.type().name()).toList());
		assertFalse(monthlyStarted.missingEvidence().contains("OPEN_CIRCUIT_VOLTAGE_REVIEWED"));
		assertFalse(monthlyStarted.missingEvidence().contains("VOC_BASELINE_CONFIRMATION"));
		assertEquals(monthlyStarted.stages().getFirst().id(), monthlyStarted.event().currentStageId().longValue());
		assertEquals(monthlyStarted.stages().getFirst(), events.get(monthly.event().id()).stages().getFirst());
		store.synchronize(definition(570, 180));
		assertEquals(160, events.get(monthly.event().id()).configuration().ratedCapacityAh(), 0);

		var otherString = store.synchronize(new Definition(2, "R3 other string", 24, "Brand", "Model", 100,
				1.8, 2.25, 2.35, 500, 0, 0, 0, 0, "bridge1", 1));
		try (var connection = source.getConnection(); var insert = connection.prepareStatement("""
				INSERT INTO bms.measurement (string_id,source_generation,source_sequence,measured_at,
				    mapping_version,quality_code,stale,config_version_id)
				VALUES (?, ?, 1, now(), 1, 'FRESH', false, ?)
				""")) {
			insert.setObject(1, otherString.id());
			insert.setObject(2, UUID.randomUUID());
			insert.setLong(3, oldVersion);
			assertEquals("23503", assertThrows(SQLException.class, insert::executeUpdate).getSQLState());
		}

		var viewerPassword = UUID.randomUUID().toString();
		var viewer = auth.createAccount(principal, "r3-viewer", "R3 viewer", viewerPassword.toCharArray(),
				Set.of(PlatformRole.BMS_VIEWER));
		var viewerLogin = auth.authenticate("r3-viewer", viewerPassword.toCharArray()).orElseThrow();
		var viewerPrincipal = auth.authenticateToken(viewerLogin.token()).orElseThrow();
		assertThrows(SecurityException.class, () -> auth.listAccounts(viewerPrincipal));
		assertTrue(auth.listAccounts(principal).contains(viewer));
		assertThrows(IllegalArgumentException.class,
				() -> auth.updateAccount(principal, principal.id(), false, Set.of(PlatformRole.BMS_VIEWER)));
		assertFalse(auth.updateAccount(principal, viewer.id(), false, viewer.roles()).enabled());
		assertTrue(auth.authenticateToken(viewerLogin.token()).isEmpty());

		assertTrue(auth.logout(login.token()));
		assertTrue(auth.authenticateToken(login.token()).isEmpty());
		var secondLogin = auth.authenticate("r3-test-admin", fixturePassword.toCharArray()).orElseThrow();
		try (var connection = source.getConnection(); var statement = connection.createStatement()) {
			statement.executeUpdate("UPDATE bms.account SET credential_epoch=credential_epoch+1");
		}
		assertTrue(auth.authenticateToken(secondLogin.token()).isEmpty());

		assertFloatAlarmHistory(database, alarms, history, chargeAt, oldVersion, store.currentConfigVersion(1));
	}

	private static void assertFloatAlarmHistory(BmsDatabase database, MonitoringAlarmStore alarms,
			R3HistoryReader history, Instant previousAlarmSamplesAt, long previousVersion, long currentVersion)
			throws SQLException {
		var zone = ZoneId.systemDefault();
		var at = previousAlarmSamplesAt.atZone(zone).toLocalDate().plusDays(1).atTime(10, 15).atZone(zone).toInstant();
		var generation = UUID.randomUUID();
		var policy = AlarmLifecyclePolicy.defaults();
		var checkpoint = new R3HistoryCheckpointStore(database);
		var floatMode = BmsMonitoringSnapshot.OperatingMode.FLOAT;
		var high = BmsMonitoringSnapshot.Alarm.BATTERY_VOLTAGE_HIGH;
		var low = BmsMonitoringSnapshot.Alarm.BATTERY_VOLTAGE_LOW;
		var reasons = new Filter("str1", at, null, Code.FLOAT_VOLTAGE_ALARM.name(), null, null, 10, null);
		for (int sequence = 1; sequence <= 3; sequence++) {
			var captured = at.plusSeconds(sequence);
			var snapshot = voltageFrame(generation, sequence, captured, previousVersion, 250, floatMode, high);
			assertEquals(MonitoringAlarmStore.ProcessResult.PROCESSED, alarms.process(snapshot, policy, captured));
			assertEquals(MonitoringAlarmStore.ProcessResult.DUPLICATE, alarms.process(snapshot, policy, captured));
		}
		var highAlarm = alarms.listR3("str1", false, 0, 10, new AlarmFilter(high.name(), null, null, null,
				null, null, null)).alarms().getFirst();
		var first = history.list(reasons).records().getFirst();
		assertEquals(at.plusSeconds(3), first.measuredAt());
		assertEquals(highAlarm.id(), first.reasons().getFirst().occurrenceNumber());
		assertEquals(250, first.measurements().batteryVoltageV(), 0);
		assertEquals(242, first.reasons().getFirst().thresholdValue(), 0);
		assertEquals(500, ((Number) history.get(first.id()).usedConfig().get("rated_resistance_uohm")).doubleValue(), 0);

		var earlyAt = at.plusSeconds(15 * 60 - 5);
		var early = voltageFrame(generation, 4, earlyAt, currentVersion, 249, floatMode, high);
		checkpoint.persist(early, .2, 60, earlyAt, 5, 1440);
		alarms.process(early, policy, earlyAt);
		assertEquals(1, history.list(reasons).records().size());

		var halfHour = at.plusSeconds(15 * 60);
		var boundary = voltageFrame(generation, 5, halfHour, currentVersion, 248, floatMode, high);
		checkpoint.persist(boundary, .2, 60, halfHour, 5, 1440);
		alarms.process(boundary, policy, halfHour);
		var period = history.list(reasons).records().getFirst();
		assertEquals(halfHour, period.measuredAt());
		assertEquals(highAlarm.id(), period.reasons().stream().filter(r -> r.code() == Code.FLOAT_VOLTAGE_ALARM)
				.findFirst().orElseThrow().occurrenceNumber());
		assertTrue(period.reasons().stream().anyMatch(r -> r.code() == Code.PERIODIC_30M));
		assertTrue(period.reasons().stream().anyMatch(r -> r.code() == Code.VOLTAGE_OUTSIDE_FLOAT_BAND
				&& r.thresholdValue() < 80 && r.referenceValue() == 54));
		assertEquals(570, ((Number) history.get(period.id()).usedConfig().get("rated_resistance_uohm")).doubleValue(), 0);
		var sameSlot = halfHour.plusSeconds(1);
		alarms.process(voltageFrame(generation, 6, sameSlot, currentVersion, 250, floatMode, high), policy, sameSlot);
		assertEquals(2, history.list(reasons).records().size());

		var fullHour = halfHour.plusSeconds(30 * 60);
		var restartedGeneration = UUID.randomUUID();
		var secondBoundary = voltageFrame(restartedGeneration, 1, fullHour, currentVersion, 251, floatMode, high);
		new MonitoringAlarmStore(database).process(secondBoundary, policy, fullHour);
		checkpoint.persist(secondBoundary, .2, 60, fullHour, 5, 1440);
		var afterRestart = history.list(reasons).records().getFirst();
		assertEquals(fullHour, afterRestart.measuredAt());
		assertTrue(afterRestart.reasons().stream().anyMatch(r -> r.code() == Code.FLOAT_VOLTAGE_ALARM
				&& r.occurrenceNumber() == highAlarm.id()));
		assertEquals(3, history.list(reasons).records().size());

		var holdAt = fullHour.plusSeconds(30 * 60);
		alarms.process(voltageFrame(restartedGeneration, 2, holdAt, currentVersion, 241, floatMode, null),
				policy, holdAt);
		var sameSlotViolationAt = holdAt.plusSeconds(10);
		alarms.process(voltageFrame(restartedGeneration, 3, sameSlotViolationAt, currentVersion, 250, floatMode, high),
				policy, sameSlotViolationAt);
		var invalidAt = holdAt.plusSeconds(30 * 60);
		alarms.process(voltageFrame(restartedGeneration, 4, invalidAt, currentVersion, 250,
				BmsMonitoringSnapshot.OperatingMode.UNKNOWN, high), policy, invalidAt);
		var idle = BmsMonitoringSnapshot.OperatingMode.IDLE;
		var idleAt = invalidAt.plusSeconds(1);
		alarms.process(voltageFrame(restartedGeneration, 5, idleAt, currentVersion, 250, idle, high), policy, idleAt);
		var validAgainAt = idleAt.plusSeconds(1);
		alarms.process(voltageFrame(restartedGeneration, 6, validAgainAt, currentVersion, 250, floatMode, high),
				policy, validAgainAt);
		assertEquals(3, history.list(reasons).records().size());
		var recoverAt = validAgainAt.plusSeconds(10);
		for (int sequence = 7; sequence <= 9; sequence++) {
			var captured = recoverAt.plusSeconds(sequence);
			alarms.process(voltageFrame(restartedGeneration, sequence, captured, currentVersion, 220, floatMode, null),
					policy, captured);
		}
		assertTrue(alarms.listR3("str1", false, 0, 10, new AlarmFilter(high.name(), null, null, null,
				null, null, null)).alarms().isEmpty());
		for (int sequence = 10; sequence <= 12; sequence++) {
			var captured = recoverAt.plusSeconds(sequence);
			alarms.process(voltageFrame(restartedGeneration, sequence, captured, currentVersion, 195, floatMode, low),
					policy, captured);
		}
		var lowAlarm = alarms.listR3("str1", false, 0, 10, new AlarmFilter(low.name(), null, null, null,
				null, null, null)).alarms().getFirst();
		var rows = history.list(reasons).records();
		assertEquals(4, rows.size());
		assertEquals(195, rows.getFirst().measurements().batteryVoltageV(), 0);
		assertEquals(200, rows.getFirst().reasons().getFirst().thresholdValue(), 0);
		assertEquals(lowAlarm.id(), rows.getFirst().reasons().getFirst().occurrenceNumber());
		try (var connection = database.getConnection(); var query = connection.prepareStatement("""
				SELECT count(*) FROM bms.measurement_reason r
				JOIN bms.alarm_occurrence a ON a.id=r.alarm_occurrence_id
				JOIN bms.measurement_use u ON u.id=r.use_id
				JOIN bms.measurement m ON m.id=u.measurement_id AND m.string_id=a.string_id
				WHERE a.id IN (?,?) AND r.occurrence_number=a.id
				""")) {
			query.setLong(1, highAlarm.id());
			query.setLong(2, lowAlarm.id());
			try (var linked = query.executeQuery()) {
				assertTrue(linked.next());
				assertEquals(4, linked.getInt(1));
			}
		}
	}

	private static BmsMonitoringSnapshot voltageFrame(UUID generation, long sequence, Instant at, long version,
			double voltage, BmsMonitoringSnapshot.OperatingMode operatingMode, BmsMonitoringSnapshot.Alarm active) {
		var base = frame(generation, sequence, at, version);
		var measurements = new BmsMonitoringSnapshot.StringMeasurements(voltage, voltage / 2, 0., 0., 0.,
				1.875, 1.875, 1.875, 1000, 1000., 25., 25., 25., 70., 20., null, null);
		var thresholds = new BmsMonitoringSnapshot.AppliedThresholds(.15, .10, 200, 242, 1.25, 4, 6, 3,
				1., 20., 70, 40, 2);
		var mode = new BmsMonitoringSnapshot.ModeEvidence(operatingMode,
				BmsMonitoringSnapshot.ModeSource.TELEMETRY_INFERENCE, at, generation, sequence,
				operatingMode == BmsMonitoringSnapshot.OperatingMode.UNKNOWN
						? BmsMonitoringSnapshot.ModeQuality.UNAVAILABLE : BmsMonitoringSnapshot.ModeQuality.VALID,
				"test");
		var details = active == null ? List.<BmsMonitoringSnapshot.AlarmDetail>of()
				: List.of(new BmsMonitoringSnapshot.AlarmDetail(active, null, voltage,
						active == BmsMonitoringSnapshot.Alarm.BATTERY_VOLTAGE_HIGH ? 242. : 200., "String voltage"));
		return new BmsMonitoringSnapshot(base.stringKey(), generation, sequence, at, at.toEpochMilli(),
				CurrentQuality.FRESH, false, null, measurements, base.cells(), thresholds, ActiveCalibrationContext.none(),
				mode, base.currentDirectionMapping(), active == null ? Set.of() : Set.of(active),
				active == null ? 0 : active.mask(), details, null, base.calculationSnapshot(), generation,
				sequence, Map.of());
	}

	private static BmsMonitoringSnapshot chargeAlarmFrame(UUID generation, long sequence, Instant at,
			long configVersion, ActiveCalibrationContext context, Double threshold) {
		var base = frame(generation, sequence, at, configVersion);
		var alarm = BmsMonitoringSnapshot.Alarm.CHARGE_OVERCURRENT;
		var mode = new BmsMonitoringSnapshot.ModeEvidence(BmsMonitoringSnapshot.OperatingMode.CHARGING,
				BmsMonitoringSnapshot.ModeSource.ACTIVE_CALIBRATION, at, generation, sequence,
				BmsMonitoringSnapshot.ModeQuality.VALID, "Active charge process");
		var details = threshold == null ? List.<BmsMonitoringSnapshot.AlarmDetail>of()
				: List.of(new BmsMonitoringSnapshot.AlarmDetail(alarm, null, 15.0, threshold, "Charge current"));
		var thresholds = new BmsMonitoringSnapshot.AppliedThresholds(.15, .10, 200, 242, 1.25,
				4, 6, 3, null, threshold, 70, 40, 2);
		return new BmsMonitoringSnapshot(base.stringKey(), generation, sequence, at, at.toEpochMilli(),
				CurrentQuality.FRESH, false, null, base.string(), base.cells(), thresholds, context, mode,
				base.currentDirectionMapping(), threshold == null ? Set.of() : Set.of(alarm),
				threshold == null ? 0 : alarm.mask(), details, null);
	}

	private static void assertOperatingHistory(BmsDatabase database, R3HistoryReader history, Instant started,
			UUID generation, long oldVersion, long newVersion) throws SQLException {
		var checkpoint = new R3HistoryCheckpointStore(database);
		var mismatched = frame(generation, 1, started, oldVersion, 23, 0);
		assertEquals("23514", assertThrows(SQLException.class,
				() -> checkpoint.persist(mismatched, .2, 60, started, 5, 1440)).getSQLState());
		var firstFrame = frame(generation, 1, started, oldVersion);
		checkpoint.persist(firstFrame, .2, 60, started, 5, 1440);
		checkpoint.persist(firstFrame, .2, 60, started, 5, 1440);
		var at14 = started.plusSeconds(60);
		checkpoint.persist(frame(generation, 2, at14, oldVersion, 24, 20), .2, 60, at14, 5, 1440);
		var at15 = started.plusSeconds(120);
		checkpoint.persist(frame(generation, 3, at15, oldVersion, 24, 20), .2, 60, at15, 5, 1440);
		var at20 = started.plusSeconds(420);
		checkpoint.persist(frame(generation, 4, at20, newVersion, 24, 20), .2, 60, at20, 5, 1440);
		var at30 = started.plusSeconds(1020);
		checkpoint.persist(frame(generation, 5, at30, newVersion, 24, 20), .2, 60, at30, 5, 1440);
		var voltageLimit = started.plusSeconds(86_400);
		checkpoint.persist(frame(generation, 6, voltageLimit, newVersion, 24, 20), .2, 60, voltageLimit, 5, 1440);
		var currentLimit = at14.plusSeconds(86_400);
		checkpoint.persist(frame(generation, 7, currentLimit, newVersion, 24, 20), .2, 60, currentLimit, 5, 1440);
		var nextPeriodic = at30.plusSeconds(86_400);
		checkpoint.persist(frame(generation, 8, nextPeriodic, newVersion, 24, 20), .2, 60, nextPeriodic, 5, 1440);
		var checkpointRows = history.list(new Filter("str1", started, nextPeriodic, "VOLTAGE_OUTSIDE_FLOAT_BAND", null,
				null, 10, null)).records();
		assertEquals(List.of(nextPeriodic, voltageLimit, at30, at20, at15, at14, started),
				checkpointRows.stream().map(row -> row.measuredAt()).toList());
		var last = checkpointRows.getFirst();
		var combinedReasons = List.of(Code.PERIODIC_30M, Code.DISCHARGING_30M, Code.CURRENT_ABOVE_0_1C,
				Code.VOLTAGE_OUTSIDE_FLOAT_BAND);
		assertEquals(combinedReasons, checkpointRows.get(2).reasons().stream().map(Reason::code).toList());
		assertEquals(combinedReasons, last.reasons().stream().map(Reason::code).toList());
		assertNull(last.reasons().get(2).dueAt());
		assertNull(last.reasons().get(3).dueAt());
		var currentEntry = checkpointRows.get(5);
		assertEquals(at14, currentEntry.reasons().getFirst().dueAt());
		assertNull(currentEntry.reasons().getLast().dueAt());
		var currentStillFast = checkpointRows.get(1);
		assertNotNull(currentStillFast.reasons().stream().filter(reason -> reason.code() == Code.CURRENT_ABOVE_0_1C)
				.findFirst().orElseThrow().dueAt());
		assertNull(currentStillFast.reasons().getLast().dueAt());
		var previousVersion = history.get(checkpointRows.get(4).id());
		assertEquals(at15, previousVersion.record().reasons().getLast().dueAt());
		assertEquals(500, ((Number) previousVersion.usedConfig().get("rated_resistance_uohm")).doubleValue(), 0);
		assertEquals(500, ((Number) history.get(checkpointRows.getLast().id()).usedConfig()
				.get("rated_resistance_uohm")).doubleValue(), 0);
		var currentVersion = history.get(last.id());
		assertEquals(550, ((Number) currentVersion.usedConfig().get("rated_resistance_uohm")).doubleValue(), 0);
		assertEquals(70, last.measurements().batterySocPct(), 0);
		assertEquals(20, last.measurements().remainingDischargeHours(), 0);
		assertEquals(24, last.coverageCount());
		assertEquals(Integer.valueOf(1), last.measurements().minVoltageCellIndex());
		assertTrue(currentVersion.cells().isEmpty());
		assertNull(history.get(checkpointRows.getLast().id()).record().measurements().batterySocPct());
	}

	private static BmsMonitoringSnapshot frame(UUID generation, long sequence, Instant at, long configVersion) {
		return frame(generation, sequence, at, configVersion, 24, 0);
	}

	private static BmsMonitoringSnapshot frame(UUID generation, long sequence, Instant at, long configVersion,
			int configuredCells, double current) {
		var calculation = new BmsCalculationSnapshot(generation, sequence, at.toEpochMilli(), configuredCells,
				25., current, at.toEpochMilli(), CurrentQuality.FRESH, null, null, null, 45., 22.5, null, null, null,
				null, null, null, null, null, null, null, null, null, null, null, null,
				Map.of(), null, null, null, configVersion);
		var cells = IntStream.rangeClosed(1, 24).boxed().collect(Collectors.toMap(cell -> cell,
				cell -> new BmsMonitoringSnapshot.CellMeasurements(cell, 1.875, 1000., 25., 70., 60., null)));
		var measurements = new BmsMonitoringSnapshot.StringMeasurements(45., 22.5, current, 45 * current, null,
				1.875, 1.875, 1.875, 1000, 1000., 25., 25., 25., 70., 20., null, null);
		return new BmsMonitoringSnapshot("str1", generation, sequence, at, at.toEpochMilli(), CurrentQuality.FRESH,
				false, null, measurements, cells, null, ActiveCalibrationContext.none(),
				BmsMonitoringSnapshot.ModeEvidence.unknown(generation, sequence, at, "test"),
				BmsCurrentDirectionMapping.POSITIVE, Set.of(), 0, List.of(), null, calculation, generation,
				sequence, Map.of());
	}

	private static Definition definition(double resistance) {
		return definition(resistance, 100);
	}

	private static Definition definition(double resistance, double capacity) {
		return new Definition(1, "R3 test string", 24, "Brand", "Model", capacity, 1.8, 2.25, 2.35, resistance,
				0, 0, 0, 0, "bridge0", 1);
	}
}
