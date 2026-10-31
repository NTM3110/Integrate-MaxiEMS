package io.openems.edge.bms.service.persistence.implement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;

import io.openems.edge.bms.service.calibration.implement.CalibrationTestFixtures;
import io.openems.edge.bms.service.calibration.implement.persistence.CalibrationConfigurationRepository;
import io.openems.edge.bms.service.discharge.model.DischargeCurrentDirection;
import io.openems.edge.bms.service.history.implement.persistence.Section14Store;
import io.openems.edge.bms.service.measurement.implement.persistence.MeasurementSampleStore;
import io.openems.edge.bms.service.measurement.model.CanonicalMeasurement;

/** Real pg_dump/pg_restore proof; never accepts an operational database name. */
public class TypedDatabaseBackupRestorePostgresTest {

	private static final String CAPACITY = "200.12345678901234567890123456789";
	private static final Instant MEASURED_AT = Instant.parse("2026-10-29T01:02:03.123456Z");
	private PGSimpleDataSource source;
	private Path pgBin;
	private Path temporary;
	private String originalDatabase;
	private String restoreDatabase;
	private boolean disposableValidated;
	private UUID stringId;
	private long eventId;
	private long stageId;
	private long processId;
	private long sampleId;
	private CanonicalMeasurement measurement;

	@Before
	public void setUp() throws Exception {
		var url = System.getenv("BMS_TEST_POSTGRES_URL");
		Assume.assumeTrue("Run with tools/testing/run-bms-postgres-tests.py; disposable PostgreSQL URL required",
				url != null && !url.isBlank());
		this.source = new PGSimpleDataSource();
		this.source.setUrl(url);
		this.source.setUser(System.getenv("BMS_TEST_POSTGRES_USER"));
		this.source.setPassword(System.getenv("BMS_TEST_POSTGRES_PASSWORD"));
		try (var connection = this.source.getConnection(); var statement = connection.createStatement();
				var row = statement.executeQuery("SELECT current_database()")) {
			row.next();
			this.originalDatabase = row.getString(1);
			if (!this.originalDatabase.startsWith("bms_test_")) {
				throw new IllegalStateException("Refusing destructive backup/restore fixture outside bms_test_* database");
			}
		}
		if (this.source.getServerNames().length != 1
				|| !List.of("127.0.0.1", "localhost").contains(this.source.getServerNames()[0])) {
			throw new IllegalStateException("Backup/restore fixture requires the local disposable PostgreSQL cluster");
		}
		try {
			var config = new ProcessBuilder("pg_config", "--bindir").redirectErrorStream(true).start();
			if (!config.waitFor(10, TimeUnit.SECONDS)) {
				config.destroyForcibly();
				throw new IllegalStateException("pg_config did not respond");
			}
			this.pgBin = Path.of(new String(config.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim());
			Assume.assumeTrue("Real PostgreSQL pg_dump and pg_restore executables are required for this proof",
					config.exitValue() == 0 && Files.isExecutable(this.pgBin.resolve("pg_dump"))
					&& Files.isExecutable(this.pgBin.resolve("pg_restore")));
		} catch (java.io.IOException error) {
			Assume.assumeNoException("Real PostgreSQL CLI is unavailable; backup/restore proof was NOT run", error);
		}
		this.disposableValidated = true;
		// Register every resource before the operation that can create its contents.
		var temporaryRoot = System.getenv("BMS_TEST_POSTGRES_TEMP_DIR");
		this.temporary = temporaryRoot == null || temporaryRoot.isBlank()
				? Files.createTempDirectory("bms-test-backup-")
				: Files.createTempDirectory(Path.of(temporaryRoot), "backup-");
		this.restoreDatabase = "bms_test_restore_" + UUID.randomUUID().toString().replace("-", "");
		try (var connection = this.source.getConnection(); var statement = connection.createStatement()) {
			statement.execute("DROP SCHEMA IF EXISTS bms CASCADE");
		}
		BmsSchema.migrate(this.source);
		FeatureSchemaMigration.migrate(this.database());
		this.seedSelectedDischargeEvidence();
	}

	@After
	public void tearDown() throws Exception {
		Exception failure = null;
		if (this.disposableValidated) {
			try (var connection = this.source.getConnection(); var statement = connection.createStatement()) {
				if (this.restoreDatabase != null) {
					if (!this.restoreDatabase.matches("bms_test_restore_[a-f0-9]{32}")
							|| this.restoreDatabase.equals(this.originalDatabase)) {
						throw new IllegalStateException("Refusing to drop a database not created by this fixture");
					}
					statement.execute("DROP DATABASE IF EXISTS \"" + this.restoreDatabase + "\" WITH (FORCE)");
				}
			} catch (Exception error) {
				failure = error;
			}
			try (var connection = this.source.getConnection(); var statement = connection.createStatement()) {
				statement.execute("DROP SCHEMA IF EXISTS bms CASCADE");
			} catch (Exception error) {
				if (failure == null) failure = error; else failure.addSuppressed(error);
			}
		}
		if (this.temporary != null) {
			try (var files = Files.walk(this.temporary)) {
				for (var file : files.sorted(Comparator.reverseOrder()).toList()) {
					Files.deleteIfExists(file);
				}
			} catch (Exception error) {
				if (failure == null) failure = error; else failure.addSuppressed(error);
			}
		}
		if (failure != null) throw failure;
	}

	@Test
	public void customBackupRestoresTypedMeasurementsReasonsOwnershipPrecisionAndConstraints() throws Exception {
		var dump = this.temporary.resolve("bms.dump");
		this.runCli("pg_dump", this.originalDatabase,
				List.of("--format=custom", "--schema=bms", "--no-owner", "--no-privileges", "--file=" + dump));
		assertTrue("The custom archive must contain the real migrated schema and data", Files.size(dump) > 0);
		try (var connection = this.source.getConnection(); var statement = connection.createStatement()) {
			statement.execute("CREATE DATABASE \"" + this.restoreDatabase + "\" TEMPLATE template0");
		}
		this.runCli("pg_restore", this.restoreDatabase,
				List.of("--exit-on-error", "--single-transaction", "--no-owner", "--no-privileges", dump.toString()));

		var restored = this.restoredSource();
		try (var connection = restored.getConnection()) {
			connection.setAutoCommit(false);
			SchemaContractGuard.assertTypedStorage(connection);
			assertEquals(this.measurement, MeasurementSampleStore.load(connection, this.sampleId));
			try (var query = connection.prepareStatement("""
					SELECT s.capacity_ah::text,m.measured_at,c.calibration_event_id,c.calibration_stage_id,
					 c.calibration_process_id,c.process_attempt_number,r.process_id,r.attempt_number,r.milestone_ah,
					 r.due_at,r.threshold_value,r.reason_code
					FROM bms.measurement_sample m JOIN bms.bms_string s ON s.id=m.string_id
					JOIN bms.calibration_sample c ON c.measurement_sample_id=m.id
					JOIN bms.section14_record history ON history.sample_id=m.id
					JOIN bms.section14_record_reason r ON r.record_id=history.sample_id
					WHERE m.id=? ORDER BY r.milestone_ah
					""")) {
				query.setLong(1, this.sampleId);
				try (var rows = query.executeQuery()) {
					for (var milestone : List.of(10D, 20D)) {
						assertTrue(rows.next());
						assertEquals(CAPACITY, rows.getString(1));
						assertEquals(MEASURED_AT, rows.getTimestamp(2).toInstant());
						assertEquals(this.eventId, rows.getLong(3));
						assertEquals(this.stageId, rows.getLong(4));
						assertEquals(this.processId, rows.getLong(5));
						assertEquals(0, rows.getInt(6));
						assertEquals(this.processId, rows.getLong(7));
						assertEquals(0, rows.getInt(8));
						assertEquals(milestone, rows.getDouble(9), 0);
						assertNull(rows.getTimestamp(10));
						assertNull(rows.getObject(11));
						assertEquals("DISCHARGE_10AH", rows.getString(12));
					}
					assertFalse(rows.next());
				}
			}
			connection.commit();
		}

		// These execute restored triggers/FKs; catalog row counts alone cannot prove a usable restore.
		try (var connection = restored.getConnection(); var statement = connection.createStatement()) {
			assertEquals("23514", assertThrows(SQLException.class, () -> statement.executeUpdate(
					"UPDATE bms.measurement_cell_sample SET voltage_v=999 WHERE sample_id=" + this.sampleId)).getSQLState());
			assertEquals("23503", assertThrows(SQLException.class, () -> statement.executeUpdate(
					"INSERT INTO bms.section14_record(sample_id,selected_at) VALUES(-1,now())")).getSQLState());
			connection.setAutoCommit(false);
			statement.executeUpdate("DELETE FROM bms.section14_record_reason WHERE record_id=" + this.sampleId);
			assertEquals("23514", assertThrows(SQLException.class, connection::commit).getSQLState());
			connection.rollback();
		}
		try (var connection = this.source.getConnection(); var query = connection.prepareStatement(
				"SELECT count(*) FROM bms.measurement_cell_sample WHERE sample_id=?")) {
			query.setLong(1, this.sampleId);
			try (var row = query.executeQuery()) {
				row.next();
				assertEquals("Backup/restore must not replace or mutate the source database", 3, row.getInt(1));
			}
		}
	}

	private void seedSelectedDischargeEvidence() throws Exception {
		var actor = UUID.randomUUID();
		this.stringId = UUID.randomUUID();
		try (var connection = this.source.getConnection()) {
			connection.setAutoCommit(false);
			try (var query = connection.prepareStatement("""
					INSERT INTO bms.auth_user(id,username,display_name,password_hash,salt)
					VALUES(?,'backup-test','Backup test',decode('00','hex'),decode('00','hex'))
					""")) {
				query.setObject(1, actor);
				query.executeUpdate();
			}
			try (var query = connection.prepareStatement("""
					INSERT INTO bms.bms_string(id,string_key,string_index,display_name,cell_count,capacity_ah)
					VALUES(?,'str1',1,'Backup String',3,?::numeric)
					""")) {
				query.setObject(1, this.stringId);
				query.setString(2, CAPACITY);
				query.executeUpdate();
			}
			try (var query = connection.prepareStatement("""
					INSERT INTO bms.calibration_event(string_id,event_type,created_by,created_by_name)
					VALUES(?,'INITIAL_BASELINE',?,'Backup test') RETURNING id
					""")) {
				query.setObject(1, this.stringId);
				query.setObject(2, actor);
				try (var row = query.executeQuery()) { row.next(); this.eventId = row.getLong(1); }
			}
			CalibrationConfigurationRepository.insert(connection, this.eventId,
					CalibrationTestFixtures.initial(DischargeCurrentDirection.POSITIVE));
			try (var query = connection.prepareStatement("""
					INSERT INTO bms.calibration_stage(calibration_event_id,stage_order,stage_type,state,started_at,started_by)
					VALUES(?,0,'DISCHARGE','ACTIVE','2026-10-29T01:00:00Z',?) RETURNING id
					""")) {
				query.setLong(1, this.eventId);
				query.setObject(2, actor);
				try (var row = query.executeQuery()) { row.next(); this.stageId = row.getLong(1); }
			}
			try (var query = connection.prepareStatement("""
					INSERT INTO bms.calibration_process(calibration_event_id,calibration_stage_id,process_order,process_type,state,sampling_policy,started_at,started_by)
					VALUES(?,?,0,'CONTROLLED_DISCHARGE','ACTIVE','CONTINUOUS','2026-10-29T01:00:00Z',?) RETURNING id
					""")) {
				query.setLong(1, this.eventId);
				query.setLong(2, this.stageId);
				query.setObject(3, actor);
				try (var row = query.executeQuery()) { row.next(); this.processId = row.getLong(1); }
			}
			try (var statement = connection.createStatement()) {
				statement.execute("INSERT INTO bms.calibration_stage_attempt VALUES(" + this.stageId + ",0," + this.eventId + ")");
				statement.execute("INSERT INTO bms.calibration_process_attempt VALUES(" + this.processId + ",0," + this.stageId + ",0," + this.eventId + ")");
				statement.execute("UPDATE bms.calibration_event SET status='ACTIVE',current_stage_id=" + this.stageId
						+ ",started_at='2026-10-29T01:00:00Z' WHERE id=" + this.eventId);
			}
			this.measurement = new CanonicalMeasurement(this.stringId,
					new CanonicalMeasurement.Source(UUID.randomUUID(), 123, MEASURED_AT),
					new CanonicalMeasurement.Context(3, MEASURED_AT.toEpochMilli(), "FRESH", "POSITIVE", 7,
							"PARTIAL", null, "CELL_3_MISSING", "COULOMB_COUNTING", "CAPACITY_TEST", 20.125, 20.125, false),
					new CanonicalMeasurement.Values(240.1234567890123, null, 20.125, null, null,
							2.123456789012345, 2.2, 2.1617283945061725, 1600D, 1525.0625,
							25.75, 27D, 26.375, null, null, 89.75, 88D, 1, 2, 3, 3, 2, 2),
					List.of(new CanonicalMeasurement.Cell(1, 2.123456789012345, 1450.125, 25.75, 73.125, 91.5,
							null, "FRESH", null, MEASURED_AT.toEpochMilli(), "COULOMB_COUNTING", "CAPACITY_TEST"),
							new CanonicalMeasurement.Cell(2, 2.2, null, null, null, 88D, null, "PARTIAL", "TEMPERATURE_MISSING",
									MEASURED_AT.toEpochMilli(), null, "CAPACITY_TEST"),
							new CanonicalMeasurement.Cell(3, null, 1600D, 27D, 70D, null, null, "MISSING", "VOLTAGE_MISSING",
									null, "COULOMB_COUNTING", null)));
			this.sampleId = MeasurementSampleStore.findOrInsert(connection, this.measurement);
			try (var query = connection.prepareStatement("""
					INSERT INTO bms.calibration_sample(calibration_event_id,calibration_stage_id,calibration_process_id,
					 process_attempt_number,stage_attempt_number,measurement_sample_id,string_id,persistence_reason,quality,raw_used_ah)
					VALUES(?,?,?,0,0,?,?,'DISCHARGE_10AH','PARTIAL',20.125)
					""")) {
				query.setLong(1, this.eventId);
				query.setLong(2, this.stageId);
				query.setLong(3, this.processId);
				query.setLong(4, this.sampleId);
				query.setObject(5, this.stringId);
				query.executeUpdate();
			}
			Section14Store.recordDischarge(connection, this.sampleId, this.processId, 0, 10D, false, MEASURED_AT);
			Section14Store.recordDischarge(connection, this.sampleId, this.processId, 0, 20D, false, MEASURED_AT);
			connection.commit();
		}
	}

	private void runCli(String executable, String database, List<String> options) throws Exception {
		if (!database.startsWith("bms_test_")) throw new IllegalArgumentException("Disposable database name required");
		var arguments = new ArrayList<String>();
		arguments.add(this.pgBin.resolve(executable).toString());
		arguments.add("--no-password");
		arguments.add("--host=" + this.source.getServerNames()[0]);
		arguments.add("--port=" + this.source.getPortNumbers()[0]);
		arguments.add("--username=" + this.source.getUser());
		arguments.add("--dbname=" + database);
		arguments.addAll(options);
		var output = this.temporary.resolve(executable + ".log");
		var builder = new ProcessBuilder(arguments).redirectErrorStream(true).redirectOutput(output.toFile());
		var environment = builder.environment();
		environment.keySet().removeIf(key -> key.startsWith("PG"));
		environment.put("PGPASSWORD", this.source.getPassword() == null ? "" : this.source.getPassword());
		environment.put("PGPASSFILE", this.temporary.resolve("no-password-file").toString());
		environment.put("PGCONNECT_TIMEOUT", "5");
		environment.put("PGSSLMODE", "disable");
		var process = builder.start();
		try {
			if (!process.waitFor(60, TimeUnit.SECONDS)) {
				throw new IllegalStateException(executable + " timed out in disposable cluster");
			}
			assertEquals(executable + " failed; disposable CLI output: " + Files.readString(output), 0, process.exitValue());
		} finally {
			if (process.isAlive()) {
				process.destroyForcibly();
				process.waitFor(10, TimeUnit.SECONDS);
			}
		}
	}

	private PGSimpleDataSource restoredSource() {
		var restored = new PGSimpleDataSource();
		restored.setServerNames(this.source.getServerNames());
		restored.setPortNumbers(this.source.getPortNumbers());
		restored.setUser(this.source.getUser());
		restored.setPassword(this.source.getPassword());
		restored.setDatabaseName(this.restoreDatabase);
		return restored;
	}

	private BmsDatabase database() {
		return new BmsDatabase() {
			@Override public Connection getConnection() throws SQLException { return source.getConnection(); }
			@Override public boolean isAvailable() { return true; }
		};
	}
}
