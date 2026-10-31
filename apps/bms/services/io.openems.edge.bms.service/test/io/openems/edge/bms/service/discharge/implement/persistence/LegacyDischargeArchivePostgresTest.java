package io.openems.edge.bms.service.discharge.implement.persistence;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;

import io.openems.edge.bms.service.persistence.implement.BmsDatabase;

/** Destructive archive fixture; only an actual bms_test_* database is accepted. */
public class LegacyDischargeArchivePostgresTest {

	private PGSimpleDataSource dataSource;
	private boolean disposableValidated;

	@Before
	public void setUp() throws Exception {
		var url = System.getenv("BMS_TEST_POSTGRES_URL");
		Assume.assumeTrue("Disposable PostgreSQL URL required", url != null && !url.isBlank());
		this.dataSource = new PGSimpleDataSource();
		this.dataSource.setUrl(url);
		this.dataSource.setUser(System.getenv("BMS_TEST_POSTGRES_USER"));
		this.dataSource.setPassword(System.getenv("BMS_TEST_POSTGRES_PASSWORD"));
		try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement();
				var rows = statement.executeQuery("SELECT current_database()")) {
			rows.next();
			if (!rows.getString(1).startsWith("bms_test_")) {
				throw new IllegalStateException("Refusing destructive fixture outside bms_test_* database");
			}
			this.disposableValidated = true;
		}
		try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement()) {
			statement.execute("DROP SCHEMA IF EXISTS bms CASCADE");
			statement.execute("CREATE SCHEMA bms");
			statement.execute("CREATE TABLE bms.bms_string(id UUID PRIMARY KEY,string_key TEXT,string_index INTEGER)");
			statement.execute("""
					CREATE TABLE bms.discharge_calibration_config (
					 id SMALLINT PRIMARY KEY CHECK(id=1),direction VARCHAR(16) NOT NULL,automatic_mode BOOLEAN NOT NULL,
					 automatic_start_current_a NUMERIC NOT NULL,automatic_stop_current_a NUMERIC NOT NULL,
					 sample_interval_seconds INTEGER NOT NULL,time_scale_factor NUMERIC NOT NULL,
					 invalid_sample_limit INTEGER NOT NULL,rising_voltage_sample_limit INTEGER NOT NULL,
					 updated_at TIMESTAMPTZ NOT NULL DEFAULT now())
					""");
			statement.execute("""
					CREATE TABLE bms.discharge_event (
					 id BIGSERIAL PRIMARY KEY,string_id UUID REFERENCES bms.bms_string(id),event_type TEXT,
					 baseline_event_id BIGINT REFERENCES bms.discharge_event(id),current_a NUMERIC,raw_current_a NUMERIC,
					 domain_current_a NUMERIC,current_direction TEXT,current_provenance TEXT,used_ah NUMERIC,
					 nominal_capacity_ah NUMERIC,baseline_reference_ah NUMERIC,computed_soh NUMERIC,
					 endpoint_reached BOOLEAN,active_baseline BOOLEAN,automatic_mode BOOLEAN,
					 automatic_start_current_a NUMERIC,automatic_stop_current_a NUMERIC,sample_interval_seconds INTEGER,
					 time_scale_factor NUMERIC,status TEXT,failure_reason TEXT,start_time TIMESTAMPTZ,end_time TIMESTAMPTZ,
					 created_at TIMESTAMPTZ DEFAULT now(),updated_at TIMESTAMPTZ DEFAULT now())
					""");
			statement.execute("""
					CREATE TABLE bms.discharge_sample (
					 id BIGSERIAL PRIMARY KEY,event_id BIGINT REFERENCES bms.discharge_event(id) ON DELETE CASCADE,
					 sample_time TIMESTAMPTZ,avg_voltage_v NUMERIC,current_a NUMERIC,raw_current_a NUMERIC,
					 domain_current_a NUMERIC,current_direction TEXT,current_provenance TEXT,sample_valid BOOLEAN,
					 delta_seconds NUMERIC,used_ah NUMERIC,temperature_c NUMERIC)
					""");
			statement.execute("""
					CREATE TABLE bms.soc_voltage_curve (
					 id BIGSERIAL PRIMARY KEY,string_id UUID REFERENCES bms.bms_string(id) ON DELETE CASCADE,
					 source_event_id BIGINT REFERENCES bms.discharge_event(id),soc_pct NUMERIC,voltage_v NUMERIC,
					 sample_count INTEGER,active BOOLEAN,created_at TIMESTAMPTZ DEFAULT now())
					""");
			statement.execute("INSERT INTO bms.bms_string VALUES('00000000-0000-0000-0000-000000000001','str1',1)");
			statement.execute("""
					INSERT INTO bms.discharge_event(id,string_id,event_type,current_a,raw_current_a,domain_current_a,
					 current_direction,current_provenance,used_ah,nominal_capacity_ah,baseline_reference_ah,computed_soh,
					 endpoint_reached,active_baseline,automatic_mode,automatic_start_current_a,automatic_stop_current_a,
					 sample_interval_seconds,time_scale_factor,status,start_time,end_time)
					VALUES(1,'00000000-0000-0000-0000-000000000001','BASELINE_CALIBRATION',7.5,-7.5,7.5,
					 'NEGATIVE','EVENT_DIRECTION',180,200,180,100,true,true,true,6,1,60,1,'SUCCESS',
					 '2026-08-07T00:00:00Z','2026-08-07T01:00:00Z')
					""");
			statement.execute("""
					INSERT INTO bms.discharge_event(id,string_id,event_type,baseline_event_id,endpoint_reached,
					 active_baseline,automatic_mode,sample_interval_seconds,time_scale_factor,status,start_time)
					VALUES(2,'00000000-0000-0000-0000-000000000001','SOH_CHECK',1,false,false,true,60,1,'RUNNING',
					 '2026-08-08T00:00:00Z')
					""");
			statement.execute("""
					INSERT INTO bms.discharge_sample(id,event_id,sample_time,avg_voltage_v,current_a,delta_seconds,used_ah,temperature_c)
					VALUES(1,1,'2026-08-07T00:01:00Z',2.1,-9,60,0.15,25)
					""");
			statement.execute("""
					INSERT INTO bms.soc_voltage_curve(id,string_id,source_event_id,soc_pct,voltage_v,sample_count,active)
					VALUES(1,'00000000-0000-0000-0000-000000000001',1,90,2.1,2,true)
					""");
		}
	}

	@After
	public void tearDown() throws Exception {
		if (!this.disposableValidated) {
			return;
		}
		try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement()) {
			statement.execute("DROP SCHEMA IF EXISTS bms CASCADE");
		}
	}

	@Test
	public void historicalValuesAndBusinessRelationshipsRemainReadableAfterRepeatedCutover() throws Exception {
		this.seedConfig();
		this.freeze();
		this.freeze();
		var queries = this.queries();
		var config = queries.config();
		assertTrue(config.get("readOnly").getAsBoolean());
		assertTrue(config.get("available").getAsBoolean());
		assertEquals("NEGATIVE", config.get("dischargeCurrentDirection").getAsString());
		assertEquals(60, config.get("sampleIntervalSeconds").getAsInt());
		var events = queries.events().getAsJsonArray("events");
		assertEquals(2, events.size());
		assertEquals("RUNNING", events.get(0).getAsJsonObject().get("status").getAsString());
		assertEquals(1L, events.get(0).getAsJsonObject().get("baselineEventId").getAsLong());
		var baseline = events.get(1).getAsJsonObject();
		assertEquals(-7.5, baseline.get("rawCurrentA").getAsDouble(), 0);
		assertEquals(7.5, baseline.get("domainCurrentA").getAsDouble(), 0);
		assertTrue(baseline.get("startedFull").isJsonNull());
		var sample = queries.samples(1).getAsJsonArray("samples").get(0).getAsJsonObject();
		assertEquals(-9, sample.get("currentA").getAsDouble(), 0);
		assertTrue(sample.get("domainCurrentA").isJsonNull());
		assertEquals("LEGACY_UNKNOWN", sample.get("currentProvenance").getAsString());
		var curve = queries.curve(1).getAsJsonArray("points").get(0).getAsJsonObject();
		assertEquals(1L, curve.get("sourceEventId").getAsLong());
		assertEquals(90, curve.get("socPct").getAsDouble(), 0);
	}

	@Test
	public void readingAbsentConfigurationDoesNotWriteDefaults() throws Exception {
		this.freeze();
		for (var attempt = 0; attempt < 2; attempt++) {
			var config = this.queries().config();
			assertFalse(config.get("available").getAsBoolean());
			assertTrue(config.get("readOnly").getAsBoolean());
			assertFalse(config.has("dischargeCurrentDirection"));
		}
		try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement();
				var result = statement.executeQuery("SELECT count(*) FROM bms.discharge_calibration_config")) {
			result.next();
			assertEquals(0L, result.getLong(1));
		}
	}

	@Test
	public void archivesRejectInsertUpdateDeleteAndTruncateIncludingDirectSql() throws Exception {
		this.seedConfig();
		this.freeze();
		for (var table : List.of("discharge_calibration_config", "discharge_event", "discharge_sample", "soc_voltage_curve")) {
			for (var sql : List.of("INSERT INTO bms." + table + " SELECT * FROM bms." + table,
					"UPDATE bms." + table + " SET id=id", "DELETE FROM bms." + table,
					"TRUNCATE bms." + table + " CASCADE")) {
				try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement()) {
					assertEquals(sql, "55000", assertThrows(SQLException.class, () -> statement.execute(sql)).getSQLState());
				}
			}
		}
		assertEquals(2, this.queries().events().getAsJsonArray("events").size());
		assertEquals(1, this.queries().samples(1).getAsJsonArray("samples").size());
		assertEquals(1, this.queries().curve(1).getAsJsonArray("points").size());
		assertTrue(this.queries().config().get("available").getAsBoolean());
	}

	@Test
	public void migrationRequiresTransactionAndRollsBackWithoutLosingHistory() throws Exception {
		try (var connection = this.dataSource.getConnection()) {
			assertEquals("25001", assertThrows(SQLException.class,
					() -> LegacyDischargeArchiveMigration.migrate(connection)).getSQLState());
			connection.setAutoCommit(false);
			LegacyDischargeArchiveMigration.migrate(connection);
			connection.rollback();
			try (var statement = connection.createStatement();
					var result = statement.executeQuery("SELECT to_regprocedure('bms.reject_legacy_discharge_write()') IS NULL")) {
				result.next();
				assertTrue(result.getBoolean(1));
			}
		}
		assertEquals(2, this.queries().events().getAsJsonArray("events").size());
	}

	private void freeze() throws SQLException {
		try (var connection = this.dataSource.getConnection()) {
			connection.setAutoCommit(false);
			LegacyDischargeArchiveMigration.migrate(connection);
			connection.commit();
		}
	}

	private void seedConfig() throws SQLException {
		try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement()) {
			statement.execute("INSERT INTO bms.discharge_calibration_config VALUES(1,'NEGATIVE',true,6,1,60,1,10,10,now())");
		}
	}

	private PostgresDischargeQueryService queries() throws Exception {
		var queries = new PostgresDischargeQueryService();
		var field = PostgresDischargeQueryService.class.getDeclaredField("database");
		field.setAccessible(true);
		field.set(queries, new BmsDatabase() {
			@Override public Connection getConnection() throws SQLException { return dataSource.getConnection(); }
			@Override public boolean isAvailable() { return true; }
		});
		return queries;
	}
}
