package io.openems.edge.bms.service.persistence.implement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.Assume;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;

import io.openems.edge.bms.service.alarms.implement.persistence.MonitoringAlarmStore;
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
import io.openems.edge.bms.service.history.model.Section14Selection.Code;
import io.openems.edge.bms.service.history.model.Section14Selection.Reason;
import io.openems.edge.bms.service.measurement.implement.persistence.MeasurementSampleStore;
import io.openems.edge.bms.service.measurement.implement.persistence.MeasurementSampleStore.R3Context;
import io.openems.edge.bms.service.strings.implement.persistence.repository.R3StringRepository;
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
		};
		var store = new R3StringRepository(database);
		assertEquals("55000", assertThrows(SQLException.class, () -> FeatureSchemaMigration.migrate(database))
				.getSQLState());
		var initial = store.synchronize(definition(500));
		var oldVersion = store.currentConfigVersion(1);
		assertEquals(initial, store.synchronize(definition(500)));
		assertEquals(oldVersion, store.currentConfigVersion(1));
		var updated = store.synchronize(definition(550), oldVersion, null);
		assertEquals(initial.id(), updated.id());
		assertEquals(550, store.findByIndex(1).orElseThrow().ratedResistanceUohm(), 0);
		assertEquals("40001", assertThrows(SQLException.class, () -> store.synchronize(definition(600),
				oldVersion, null)).getSQLState());

		try (var connection = source.getConnection()) {
			assertEquals(500, ((Number) StringConfigVersionStore.settingsUsed(connection, initial.id(), oldVersion)
					.get("rated_resistance_uohm")).doubleValue(), 0);
		}

		try (var connection = source.getConnection(); var statement = connection.createStatement()) {
			statement.execute("""
					INSERT INTO bms.measurement (string_id, source_generation, source_sequence, measured_at,
					    configured_cell_count, mapping_version, quality_code, stale, source_config_epoch,
					    config_version_id, battery_voltage_v)
					SELECT v.string_id, v.string_id, n, TIMESTAMPTZ '2026-11-13 09:00:00+07' + n * INTERVAL '1 minute',
					    24, 1, 'FRESH', false, 1, v.id, 45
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
			var inserted = R3HistoryStore.record(connection, second, new R3Context(2, null, null),
					second.source().measuredAt(), false, List.of(periodic));
			assertTrue(inserted > 3);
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
		var firstFrame = frame(generation, 1, started, oldVersion);
		new R3HistoryCheckpointStore(database).persist(firstFrame, .2, 60, started, 5, 1440);
		new R3HistoryCheckpointStore(database).persist(firstFrame, .2, 60, started, 5, 1440);
		var at14 = started.plusSeconds(60);
		new R3HistoryCheckpointStore(database).persist(frame(generation, 2, at14, oldVersion), .2, 60, at14, 5, 1440);
		var at15 = started.plusSeconds(120);
		new R3HistoryCheckpointStore(database).persist(frame(generation, 3, at15, oldVersion), .2, 60, at15, 5, 1440);
		var checkpointRows = history.list(new Filter("str1", started, null, "VOLTAGE_OUTSIDE_FLOAT_BAND", null,
				null, 10, null)).records();
		assertEquals(List.of(at15, started), checkpointRows.stream().map(row -> row.measuredAt()).toList());
		assertEquals(at15, checkpointRows.getFirst().reasons().getFirst().dueAt());

		store.delete(updated);
		assertFalse(store.findByIndex(1).isPresent());
		assertTrue(store.list().isEmpty());
		try (var connection = source.getConnection(); var query = connection.createStatement();
				var rows = query.executeQuery("""
						SELECT (SELECT count(*) FROM bms.battery_string_config_version),
						       (SELECT count(*) FROM bms.string_change),
						       (SELECT count(*) FROM bms.audit_action),
						       (SELECT count(*) FROM pg_tables WHERE schemaname='bms')
						""")) {
			assertTrue(rows.next());
			assertEquals(2, rows.getInt(1));
			assertEquals(3, rows.getInt(2));
			assertEquals(3, rows.getInt(3));
			assertEquals(29, rows.getInt(4));
		}
	}

	private static BmsMonitoringSnapshot frame(UUID generation, long sequence, Instant at, long configVersion) {
		var calculation = new BmsCalculationSnapshot(generation, sequence, at.toEpochMilli(), 24,
				25., 0., at.toEpochMilli(), CurrentQuality.FRESH, null, null, null, 45., 22.5, null, null, null,
				null, null, null, null, null, null, null, null, null, null, null, null,
				Map.of(), null, null, null, configVersion);
		var cells = IntStream.rangeClosed(1, 24).boxed().collect(Collectors.toMap(cell -> cell,
				cell -> new BmsMonitoringSnapshot.CellMeasurements(cell, 1.875, 1000., 25., 70., 60., null)));
		var measurements = new BmsMonitoringSnapshot.StringMeasurements(45., 22.5, 0., 0., null,
				1.875, 1.875, 1.875, 1000, 1000., 25., 25., 25., null, null, null, null);
		return new BmsMonitoringSnapshot("str1", generation, sequence, at, at.toEpochMilli(), CurrentQuality.FRESH,
				false, null, measurements, cells, null, ActiveCalibrationContext.none(),
				BmsMonitoringSnapshot.ModeEvidence.unknown(generation, sequence, at, "test"),
				BmsCurrentDirectionMapping.POSITIVE, Set.of(), 0, List.of(), null, calculation, generation,
				sequence, Map.of());
	}

	private static Definition definition(double resistance) {
		return new Definition(1, "R3 test string", 24, "Brand", "Model", 100, 1.8, 2.25, 2.35, resistance,
				0, 0, 0, 0, "bridge0", 1);
	}
}
