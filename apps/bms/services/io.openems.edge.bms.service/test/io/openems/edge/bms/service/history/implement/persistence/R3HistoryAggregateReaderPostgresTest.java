package io.openems.edge.bms.service.history.implement.persistence;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.junit.Assume;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;

import io.openems.edge.bms.service.history.contracts.Section14HistoryService.AggregateFilter;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.AggregateRow;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Aggregation;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Filter;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Period;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;
import io.openems.edge.bms.service.strings.implement.persistence.repository.R3StringRepository;
import io.openems.edge.bms.service.strings.model.BmsStringModels.Definition;

/** Requires a dedicated fresh R3 fixture, separate from the running application. */
public class R3HistoryAggregateReaderPostgresTest {
	@Test
	public void calendarAggregatesUseFilteredSamplesBeforePaginationAndIgnoreMissingValues() throws Exception {
		var url = System.getenv("BMS_R3_AGGREGATE_TEST_POSTGRES_URL");
		Assume.assumeTrue("Dedicated fresh R3 aggregate fixture required", url != null && !url.isBlank());
		var source = new PGSimpleDataSource();
		source.setUrl(url);
		source.setUser(System.getenv("BMS_R3_AGGREGATE_TEST_POSTGRES_USER"));
		source.setPassword(System.getenv("BMS_R3_AGGREGATE_TEST_POSTGRES_PASSWORD"));
		try (var connection = source.getConnection(); var query = connection.createStatement();
				var rows = query.executeQuery("SELECT current_database(), (SELECT count(*) FROM bms.battery_string)")) {
			assertTrue(rows.next());
			assertEquals("bms_test_r3_aggregate", rows.getString(1));
			assertEquals("Use a fresh isolated fixture", 0, rows.getInt(2));
		}
		var database = new BmsDatabase() {
			@Override public Connection getConnection() throws SQLException { return source.getConnection(); }
			@Override public boolean isAvailable() { return true; }
			@Override public boolean usesR3Schema() { return true; }
		};
		var strings = new R3StringRepository(database);
		for (int index = 1; index <= 2; index++) {
			strings.synchronize(new Definition(index, "Aggregate fixture " + index, 24, "Brand", "Model", 100,
					1.8, 2.25, 2.35, 500, 0, 0, 0, 0, "bridge" + index, 1).withNominalVoltages(2.0, 110));
		}
		try (var connection = source.getConnection()) {
			seed(connection, "str1", "2025-12-31T16:59:59Z", 90.0, 0.0, "FRESH", true);
			seed(connection, "str1", "2025-12-31T17:00:00Z", 0.0, -5.0, "FRESH", true);
			seed(connection, "str1", "2026-01-15T00:00:00Z", 10.0, 5.0, "FRESH", true);
			seed(connection, "str1", "2026-01-20T00:00:00Z", 20.0, 0.0, "FRESH", true);
			seed(connection, "str1", "2026-01-31T17:00:00Z", 30.0, null, "PARTIAL", true);
			seed(connection, "str1", "2026-02-10T00:00:00Z", 50.0, 10.0, "FRESH", true);
			seed(connection, "str2", "2026-01-15T00:00:00Z", 100.0, -10.0, "FRESH", false);
			var calibration = seed(connection, "str1", "2026-01-25T00:00:00Z", 1000.0, 1000.0, "FRESH", true);
			makeCalibrationEvidence(connection, calibration);
		}
		var reader = new R3HistoryAggregateReader(database);
		var all = new Filter(null, null, null, null, null, null, 500, null);
		var months = reader.aggregate(new AggregateFilter(all, Period.MONTH, Aggregation.AVERAGE));
		assertEquals(4, months.rows().size());
		assertNull(months.nextCursor());
		assertEquals("12/2025", months.rows().get(0).periodLabel());
		var january = months.rows().get(1);
		assertEquals("str1", january.stringKey());
		assertEquals(Instant.parse("2025-12-31T17:00:00Z"), january.periodStart());
		metric(january, "batteryVoltageV", 10.0, 3);
		metric(january, "batteryCurrentA", 0.0, 3);
		assertNull(january.values().get("batterySocPct"));
		assertEquals(0L, january.counts().get("batterySocPct").longValue());
		assertEquals(17, january.values().size());
		assertEquals(17, january.counts().size());
		metric(months.rows().get(2), "batteryVoltageV", 100.0, 1);
		metric(months.rows().get(3), "batteryVoltageV", 40.0, 2);
		metric(months.rows().get(3), "batteryCurrentA", 10.0, 1);
		var maximum = reader.aggregate(new AggregateFilter(all, Period.MONTH, Aggregation.MAX));
		metric(maximum.rows().get(1), "batteryVoltageV", 20.0, 3);
		metric(maximum.rows().get(2), "batteryCurrentA", -10.0, 1);
		var years = reader.aggregate(new AggregateFilter(all, Period.YEAR, Aggregation.AVERAGE));
		assertEquals(3, years.rows().size());
		assertEquals("2025", years.rows().get(0).periodLabel());
		metric(years.rows().get(1), "batteryVoltageV", 22.0, 5);
		var fresh = reader.aggregate(new AggregateFilter(new Filter("str1", null, null, null, "FRESH", null, 500, null),
				Period.MONTH, Aggregation.AVERAGE));
		metric(fresh.rows().getLast(), "batteryVoltageV", 50.0, 1);
		var reason = reader.aggregate(new AggregateFilter(new Filter(null, null, null, "PERIODIC_30M", null, null, 500, null),
				Period.MONTH, Aggregation.AVERAGE));
		assertEquals(3, reason.rows().size());
		metric(reason.rows().get(1), "batteryVoltageV", 10.0, 3);
		var bounded = reader.aggregate(new AggregateFilter(new Filter("str1", Instant.parse("2026-01-10T00:00:00Z"),
				Instant.parse("2026-01-31T16:59:59.999999Z"), null, null, null, 500, null), Period.MONTH, Aggregation.AVERAGE));
		assertEquals(1, bounded.rows().size());
		metric(bounded.rows().getFirst(), "batteryVoltageV", 15.0, 2);
		var first = reader.aggregate(new AggregateFilter(new Filter(null, null, null, null, null, null, 1, null), Period.MONTH, Aggregation.AVERAGE));
		assertNotNull(first.nextCursor());
		var second = reader.aggregate(new AggregateFilter(new Filter(null, null, null, null, null, null, 1, first.nextCursor()), Period.MONTH, Aggregation.AVERAGE));
		metric(second.rows().getFirst(), "batteryVoltageV", 10.0, 3);
		assertNotNull(second.nextCursor());
		assertThrows(IllegalArgumentException.class, () -> reader.aggregate(new AggregateFilter(
				new Filter(null, null, null, null, null, null, 1, "invalid"), Period.MONTH, Aggregation.MAX)));
		var empty = reader.aggregate(new AggregateFilter(new Filter("str1", Instant.parse("2030-01-01T00:00:00Z"), null,
				null, null, null, 500, null), Period.YEAR, Aggregation.MAX));
		assertTrue(empty.rows().isEmpty());
	}

	private static void metric(AggregateRow row, String key, double expected, long count) {
		assertEquals(expected, row.values().get(key), 0.000000001);
		assertEquals(count, row.counts().get(key).longValue());
	}

	private static long seed(Connection connection, String stringKey, String instant, Double voltage, Double current,
			String quality, boolean periodic) throws SQLException {
		long id;
		try (var query = connection.prepareStatement("""
				INSERT INTO bms.measurement (string_id,source_generation,source_sequence,measured_at,
				 mapping_version,quality_code,stale,config_version_id,
				 battery_voltage_v,battery_current_a)
				SELECT s.id,?,1,?,1,?,false,v.id,?,?
				FROM bms.battery_string s JOIN bms.battery_string_config_version v ON v.id=s.current_config_version_id
				WHERE s.string_key=? RETURNING id
				""")) {
			query.setObject(1, UUID.randomUUID());
			query.setTimestamp(2, Timestamp.from(Instant.parse(instant)));
			query.setString(3, quality);
			query.setObject(4, voltage);
			query.setObject(5, current);
			query.setString(6, stringKey);
			try (var row = query.executeQuery()) { assertTrue(row.next()); id = row.getLong(1); }
		}
		try (var query = connection.prepareStatement("""
				INSERT INTO bms.measurement_use (measurement_id,selected_at,quality,purpose)
				VALUES (?,now(),?,'HISTORY') RETURNING id
				""")) {
			query.setLong(1, id);
			query.setString(2, quality);
			try (var row = query.executeQuery()) {
				assertTrue(row.next());
				try (var reason = connection.prepareStatement("INSERT INTO bms.measurement_reason (use_id,ordinal,reason_code) VALUES (?,1,?),(?,2,'VOLTAGE_OUTSIDE_FLOAT_BAND')")) {
					reason.setLong(1, row.getLong(1)); reason.setString(2, periodic ? "PERIODIC_30M" : "CURRENT_ABOVE_0_1C");
					reason.setLong(3, row.getLong(1)); reason.executeUpdate();
				}
			}
		}
		return id;
	}

	private static void makeCalibrationEvidence(Connection connection, long measurementId) throws SQLException {
		try (var statement = connection.createStatement()) {
			statement.execute("""
					INSERT INTO bms.calibration_event (id,string_id,event_type,status,event_version,measurement_revision,
					 created_at,string_key_at_create,cell_count,rated_capacity_ah,capacity_reference_ah,cutoff_cell_v,
					 float_cell_v,boost_cell_v,float_temp_coefficient_mv,boost_temp_coefficient_mv,current_direction,
					 mapping_version,deadband_a,initial_float_limit_a,periodic_float_limit_a,float_overcurrent_reference_a,
					 charge_current_limit_a,sample_interval_s,freshness_s,voltage_floor_policy,float_stable_minutes,
					 float_tolerance_string_v,float_current_min_a,float_current_max_a,safety_floor_cell_v)
					SELECT 99001,id,'INITIAL_BASELINE','ACTIVE',1,1,now(),string_key,24,100,100,1.8,2.25,2.35,-3.3,-5,
					 'POSITIVE',1,0.2,0.1,0.2,0.3,20,10,120,'MANUFACTURER_APPROVED_FLOOR_V1',60,1,0,0.1,1.7
					FROM bms.battery_string WHERE string_key='str1';
					INSERT INTO bms.calibration_step (id,step_kind,event_id,step_type,step_order)
					VALUES (99002,'STAGE',99001,'DISCHARGE',0);
					INSERT INTO bms.calibration_run (id,step_id,attempt_number,state,execution_epoch,included_in_report)
					VALUES (99003,99002,1,'ACTIVE',1,false);
					""");
		}
		try (var query = connection.prepareStatement("UPDATE bms.measurement_use SET purpose='CALIBRATION',run_id=99003 WHERE measurement_id=?")) {
			query.setLong(1, measurementId);
			query.executeUpdate();
		}
	}
}
