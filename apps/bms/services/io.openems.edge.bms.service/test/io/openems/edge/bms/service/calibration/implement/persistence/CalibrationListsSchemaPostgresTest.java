package io.openems.edge.bms.service.calibration.implement.persistence;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;

/** Only an explicitly disposable bms_test_* database may host this destructive schema fixture. */
public class CalibrationListsSchemaPostgresTest {

	private PGSimpleDataSource dataSource;
	private boolean disposableValidated;

	@Before
	public void setUp() throws SQLException {
		var url = System.getenv("BMS_TEST_POSTGRES_URL");
		assumeTrue("BMS_TEST_POSTGRES_URL is not configured", url != null && !url.isBlank());
		this.dataSource = new PGSimpleDataSource();
		this.dataSource.setUrl(url);
		this.dataSource.setUser(System.getenv("BMS_TEST_POSTGRES_USER"));
		this.dataSource.setPassword(System.getenv("BMS_TEST_POSTGRES_PASSWORD"));
		try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement();
				var rows = statement.executeQuery("SELECT current_database()")) {
			rows.next();
			assumeTrue("Refusing to modify a database outside the disposable bms_test_* namespace",
					rows.getString(1).startsWith("bms_test_"));
			this.disposableValidated = true;
		}
		try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement()) {
			statement.execute("DROP SCHEMA IF EXISTS bms CASCADE");
			statement.execute("CREATE SCHEMA bms");
			statement.execute("""
				CREATE TABLE bms.calibration_event(id BIGINT PRIMARY KEY,blockers JSONB NOT NULL,missing_evidence JSONB NOT NULL);
				CREATE TABLE bms.calibration_stage(id BIGINT PRIMARY KEY,blocker_detail JSONB);
				CREATE TABLE bms.calibration_runtime(id BIGINT PRIMARY KEY);
				INSERT INTO bms.calibration_event VALUES(1,'["CURRENT_MISSING","SNAPSHOT_STALE","CURRENT_MISSING"]','["VOC"]');
				INSERT INTO bms.calibration_stage VALUES(1,NULL),(2,'[]'),(3,'["SNAPSHOT_MISSING"]');
				INSERT INTO bms.calibration_runtime VALUES(1)
				""");
		}
	}

	@After
	public void tearDown() throws SQLException {
		if (this.disposableValidated) {
			try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement()) {
				statement.execute("DROP SCHEMA IF EXISTS bms CASCADE");
			}
		}
	}

	@Test
	public void migrationAndProjectionKeepOrderDuplicateCodesAndNullableStage() throws SQLException {
		try (var connection = transaction()) {
			CalibrationListsSchemaMigration.migrate(connection);
			CalibrationListsSchemaMigration.migrate(connection);
			assertEquals(List.of("CURRENT_MISSING", "SNAPSHOT_STALE", "CURRENT_MISSING"),
					CalibrationListsRepository.readEventBlockers(connection, 1));
			assertEquals(List.of("VOC"), CalibrationListsRepository.readEventMissingEvidence(connection, 1));
			assertNull(CalibrationListsRepository.readStageBlockers(connection, 1));
			assertEquals(List.of(), CalibrationListsRepository.readStageBlockers(connection, 2));
			assertEquals(List.of("SNAPSHOT_MISSING"), CalibrationListsRepository.readStageBlockers(connection, 3));
			try (var statement = connection.createStatement(); var rows = statement.executeQuery("""
				SELECT bms.calibration_stage_blockers(1),bms.calibration_stage_blockers(2),bms.calibration_event_blockers(1)
				""")) {
				assertTrue(rows.next());
				assertNull(rows.getString(1));
				assertEquals("[]", rows.getString(2));
				assertEquals("[\"CURRENT_MISSING\", \"SNAPSHOT_STALE\", \"CURRENT_MISSING\"]", rows.getString(3));
			}
			connection.commit();
		}
	}

	@Test
	public void writesReplaceCodesAndStageNullPresenceInTheSameTransaction() throws SQLException {
		try (var connection = transaction()) {
			CalibrationListsSchemaMigration.migrate(connection);
			CalibrationListsRepository.writeEventBlockers(connection, 1, List.of("CELL_DATA_INCOMPLETE"));
			CalibrationListsRepository.writeEventMissingEvidence(connection, 1, List.of());
			CalibrationListsRepository.writeStageBlockers(connection, 1, List.of());
			CalibrationListsRepository.writeStageBlockers(connection, 2, null);
			CalibrationListsSchemaMigration.migrateRuntimeBlockers(connection, 1, "[\"CURRENT_STALE\"]", true);
			CalibrationListsSchemaMigration.migrateRuntimeBlockers(connection, 1, "[\"CURRENT_STALE\"]");
			assertEquals(List.of("CELL_DATA_INCOMPLETE"), CalibrationListsRepository.readEventBlockers(connection, 1));
			assertEquals(List.of(), CalibrationListsRepository.readEventMissingEvidence(connection, 1));
			assertEquals(List.of(), CalibrationListsRepository.readStageBlockers(connection, 1));
			assertNull(CalibrationListsRepository.readStageBlockers(connection, 2));
			assertEquals(List.of("CURRENT_STALE"), CalibrationListsRepository.readRuntimeBlockers(connection, 1));
			assertThrows(SQLException.class,
					() -> CalibrationListsRepository.writeRuntimeBlockers(connection, 999, List.of("CURRENT_STALE")));
			connection.rollback();
		}
	}

	@Test
	public void conflictingLegacyCannotOverwriteAValidTypedEmptyList() throws SQLException {
		try (var connection = transaction()) {
			CalibrationListsSchemaMigration.migrate(connection);
			CalibrationListsRepository.writeEventBlockers(connection, 1, List.of());
			assertThrows(SQLException.class, () -> CalibrationListsSchemaMigration.migrate(connection));
			CalibrationListsRepository.writeRuntimeBlockers(connection, 1, List.of());
			assertThrows(SQLException.class,
					() -> CalibrationListsSchemaMigration.migrateRuntimeBlockers(connection, 1, "[\"CURRENT_STALE\"]"));
			assertEquals(List.of(), CalibrationListsRepository.readRuntimeBlockers(connection, 1));
			connection.rollback();
		}
	}

	@Test
	public void invalidLegacyRollsBackTheEntireExpansion() throws SQLException {
		try (var connection = transaction(); var statement = connection.createStatement()) {
			statement.execute("UPDATE bms.calibration_event SET blockers='[{\"unknown\":true}]'");
			assertThrows(SQLException.class, () -> CalibrationListsSchemaMigration.migrate(connection));
			connection.rollback();
			try (var rows = statement.executeQuery("SELECT to_regclass('bms.calibration_event_blocker')")) {
				assertTrue(rows.next());
				assertNull(rows.getString(1));
			}
		}
	}

	@Test
	public void migrationDoesNotRecreateLegacyColumnsAfterContract() throws SQLException {
		try (var connection = transaction(); var statement = connection.createStatement()) {
			CalibrationListsSchemaMigration.migrate(connection);
			statement.execute("ALTER TABLE bms.calibration_event DROP COLUMN blockers,DROP COLUMN missing_evidence");
			statement.execute("ALTER TABLE bms.calibration_stage DROP COLUMN blocker_detail");
			CalibrationListsSchemaMigration.migrate(connection);
			try (var rows = statement.executeQuery("""
				SELECT count(*) FROM information_schema.columns WHERE table_schema='bms'
				AND ((table_name='calibration_event' AND column_name IN ('blockers','missing_evidence'))
				OR (table_name='calibration_stage' AND column_name='blocker_detail'))
				""")) {
				assertTrue(rows.next());
				assertEquals(0, rows.getInt(1));
			}
			connection.commit();
		}
	}

	@Test
	public void closedEventListsCannotBeChangedAfterReportClosure() throws SQLException {
		try (var connection = transaction(); var statement = connection.createStatement()) {
			CalibrationListsSchemaMigration.migrate(connection);
			statement.execute("ALTER TABLE bms.calibration_event ADD COLUMN closed_at TIMESTAMPTZ");
			CalibrationListsSchemaMigration.installEventGuards(connection);
			statement.execute("UPDATE bms.calibration_event SET closed_at=now() WHERE id=1");
			connection.commit();
		}
		for (var table : List.of("calibration_event_blocker", "calibration_event_missing_evidence")) {
			for (var mutation : List.of("DELETE FROM bms." + table + " WHERE event_id=1",
					"UPDATE bms." + table + " SET code='CHANGED' WHERE event_id=1",
					"INSERT INTO bms." + table + " VALUES(1,99,'CHANGED')")) {
				try (var connection = transaction(); var statement = connection.createStatement()) {
					assertEquals("55000", assertThrows(SQLException.class,
							() -> statement.executeUpdate(mutation)).getSQLState());
					connection.rollback();
				}
			}
		}
	}

	@Test
	public void listGuardsDoNotPreventDraftOwnerCascadeDeletion() throws SQLException {
		try (var connection = transaction(); var statement = connection.createStatement()) {
			CalibrationListsSchemaMigration.migrate(connection);
			statement.execute("ALTER TABLE bms.calibration_event ADD COLUMN closed_at TIMESTAMPTZ");
			CalibrationListsSchemaMigration.installEventGuards(connection);
			statement.execute("DELETE FROM bms.calibration_event WHERE id=1");
			assertEquals(List.of(), CalibrationListsRepository.readEventBlockers(connection, 1));
			assertEquals(List.of(), CalibrationListsRepository.readEventMissingEvidence(connection, 1));
			connection.commit();
		}
	}

	private Connection transaction() throws SQLException {
		var connection = this.dataSource.getConnection();
		connection.setAutoCommit(false);
		return connection;
	}
}
