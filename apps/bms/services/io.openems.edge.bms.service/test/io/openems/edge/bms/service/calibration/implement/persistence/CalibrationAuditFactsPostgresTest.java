package io.openems.edge.bms.service.calibration.implement.persistence;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Real migration fixture; never enabled on the operational database. */
public class CalibrationAuditFactsPostgresTest {

	private PGSimpleDataSource dataSource;
	private boolean disposable;

	@Before
	public void setUp() throws Exception {
		var url = System.getenv("BMS_TEST_POSTGRES_URL");
		Assume.assumeTrue(url != null && !url.isBlank());
		this.dataSource = new PGSimpleDataSource();
		this.dataSource.setUrl(url);
		this.dataSource.setUser(System.getenv("BMS_TEST_POSTGRES_USER"));
		this.dataSource.setPassword(System.getenv("BMS_TEST_POSTGRES_PASSWORD"));
		try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement();
				var rows = statement.executeQuery("SELECT current_database()")) {
			rows.next();
			if (!rows.getString(1).startsWith("bms_test_")) {
				throw new IllegalStateException("Refusing destructive fixture outside bms_test_*");
			}
			this.disposable = true;
		}
		try (var connection = this.connection(); var statement = connection.createStatement()) {
			statement.execute("DROP SCHEMA IF EXISTS bms CASCADE");
			statement.execute("CREATE SCHEMA bms");
			statement.execute("CREATE TABLE bms.calibration_process(id BIGINT PRIMARY KEY,calibration_event_id BIGINT,calibration_stage_id BIGINT)");
			statement.execute("INSERT INTO bms.calibration_process VALUES (1,1,1)");
			statement.execute("CREATE TABLE bms.calibration_stage(id BIGINT PRIMARY KEY,calibration_event_id BIGINT)");
			statement.execute("CREATE TABLE bms.calibration_sample(id BIGINT PRIMARY KEY,calibration_event_id BIGINT,calibration_stage_id BIGINT,voltage NUMERIC)");
			statement.execute("CREATE TABLE bms.calibration_cell_sample(calibration_sample_id BIGINT,cell_index INTEGER,voltage NUMERIC)");
			statement.execute("INSERT INTO bms.calibration_sample VALUES (1,1,1,2.15)");
			statement.execute("""
					CREATE TABLE bms.calibration_transition(id BIGSERIAL PRIMARY KEY,calibration_event_id BIGINT,
					calibration_stage_id BIGINT,from_state TEXT,to_state TEXT,action TEXT,reason TEXT,actor_id UUID,
					actor_name TEXT,evidence JSONB NOT NULL DEFAULT '{}'::jsonb,resulting_event_version BIGINT,
					transition_order INTEGER,occurred_at TIMESTAMPTZ DEFAULT now(),
					UNIQUE(calibration_event_id,resulting_event_version,transition_order))
					""");
			statement.execute("""
					CREATE TABLE bms.calibration_process_transition(id BIGSERIAL PRIMARY KEY,calibration_event_id BIGINT,
					calibration_stage_id BIGINT,calibration_process_id BIGINT,from_state TEXT,to_state TEXT,action TEXT,
					reason TEXT,actor_id UUID,actor_name TEXT,resulting_event_version BIGINT,
					occurred_at TIMESTAMPTZ DEFAULT now(),evidence JSONB DEFAULT '{}'::jsonb)
					""");
			CalibrationAuditSchemaMigration.migrate(connection);
			connection.commit();
		}
	}

	@After
	public void tearDown() throws Exception {
		if (this.disposable) {
			try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement()) {
				statement.execute("DROP SCHEMA IF EXISTS bms CASCADE");
			}
		}
	}

	@Test
	public void fixedFactsRoundTripNestedPoliciesNullsListsAndFinalMeasurement() throws Exception {
		var facts = JsonParser.parseString("""
				{"acknowledgedEvidence":["B","A","B"],"domainCurrentA":null,"stableWindowReset":false,
				 "appliedPolicy":{"floatCurrentMinA":0,"floatCurrentMaxA":0.1,"policyRevision":3},
				 "startedProcessPolicy":{"processType":"VOC_BASELINE","attemptNumber":2,"policyRevision":1,
				  "appliedPolicy":{"vocCurrentDeadbandA":0.02}},
				 "finalMeasurement":{"snapshotSequence":123,"domainCurrentA":-0.25,"configuredCellCount":110},
				 "telemetry":null}
				""");
		try (var connection = this.connection()) {
			long id = CalibrationAuditFactsRepository.append(connection, 1, 1, null, null, "ACTIVE", "ACTIVE",
					"CONFIGURE", null, null, "Operator", 1, 0, Instant.parse("2026-10-29T00:00:00Z"), facts);
			assertEquals(facts, CalibrationAuditFactsRepository.readFacts(connection, id));
			connection.commit();
		}
	}

	@Test
	public void unknownOrWrongTypeCannotBecomeUnmappedStorage() throws Exception {
		for (var json : new String[] {"{\"unknownProperty\":1}", "{\"policyRevision\":\"3\"}",
				"{\"acknowledgedEvidence\":[null]}", "{\"appliedPolicy\":{\"unmapped\":2}}"}) {
			try (var connection = this.connection()) {
				assertEquals("23514", assertThrows(SQLException.class, () -> CalibrationAuditFactsRepository.append(
						connection, 1, 1, null, null, "ACTIVE", "ACTIVE", "CONFIGURE", null, null, "Operator", 1, 0,
						null, JsonParser.parseString(json))).getSQLState());
				connection.rollback();
			}
		}
	}

	@Test
	public void appendRefusesAutocommitBeforeWritingTheParent() throws Exception {
		try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement()) {
			assertEquals("25000", assertThrows(SQLException.class, () -> CalibrationAuditFactsRepository.append(
					connection, 1, 1, null, null, "ACTIVE", "ACTIVE", "BAD", null, null, "Operator", 1, 0,
					null, new JsonObject())).getSQLState());
			try (var rows = statement.executeQuery("SELECT count(*) FROM bms.calibration_transition")) {
				rows.next();
				assertEquals(0L, rows.getLong(1));
			}
		}
	}

	@Test
	public void processAuditCannotPointToAnotherEventOrStage() throws Exception {
		try (var connection = this.connection(); var statement = connection.createStatement()) {
			statement.execute("INSERT INTO bms.calibration_process VALUES (2,2,2)");
			assertEquals("23514", assertThrows(SQLException.class, () -> CalibrationAuditFactsRepository.append(
					connection, 1, 1, 2L, 0, "ACTIVE", "ACTIVE", "BAD", null, null, "Operator", 1, 0,
					null, new JsonObject())).getSQLState());
			assertEquals("23503", assertThrows(SQLException.class, () -> statement.executeUpdate("""
					INSERT INTO bms.calibration_transition(calibration_event_id,calibration_stage_id,
					calibration_process_id,scope,to_state,action,resulting_event_version,transition_order)
					VALUES(1,1,2,'PROCESS','ACTIVE','BAD',1,0)
					""")).getSQLState());
			connection.rollback();
		}
	}

	@Test
	public void businessFactKeysRemainRealForeignKeysAfterNormalization() throws Exception {
		for (var column : new String[] { "fact_calibration_sample_id", "fact_calibration_process_id",
				"fact_previous_current_stage_id" }) {
			try (var connection = this.connection(); var statement = connection.createStatement()) {
				long id = CalibrationAuditFactsRepository.append(connection, 1, 1, null, null, "ACTIVE", "ACTIVE",
						"ACCEPT", null, null, "Operator", 1, 0, null, new JsonObject());
				assertEquals("23503", assertThrows(SQLException.class, () -> statement.executeUpdate(
						"UPDATE bms.calibration_audit_fact SET " + column + "=999 WHERE transition_id=" + id)).getSQLState());
				connection.rollback();
			}
		}
	}

	@Test
	public void directBusinessFactWritesCannotCrossEventOwnership() throws Exception {
		for (var column : new String[] { "fact_calibration_sample_id", "telemetry_sample_id",
				"fact_calibration_process_id", "fact_previous_current_stage_id" }) {
			try (var connection = this.connection(); var statement = connection.createStatement()) {
				statement.execute("INSERT INTO bms.calibration_stage VALUES(2,2)");
				statement.execute("INSERT INTO bms.calibration_process VALUES(2,2,2)");
				statement.execute("INSERT INTO bms.calibration_sample VALUES(2,2,2,2.15)");
				long id = CalibrationAuditFactsRepository.append(connection, 1, 1, null, null, "ACTIVE", "ACTIVE",
						"ACCEPT", null, null, "Operator", 1, 0, null, new JsonObject());
				assertEquals("23514", assertThrows(SQLException.class, () -> statement.executeUpdate(
						"UPDATE bms.calibration_audit_fact SET " + column + "=2 WHERE transition_id=" + id)).getSQLState());
				connection.rollback();
			}
		}
	}

	@Test
	public void telemetryMustMatchAcceptedSampleAndStageOwner() throws Exception {
		try (var connection = this.connection(); var statement = connection.createStatement()) {
			JsonObject telemetry;
			try (var rows = statement.executeQuery("SELECT bms.calibration_sample_evidence(1)")) {
				rows.next();
				telemetry = JsonParser.parseString(rows.getString(1)).getAsJsonObject();
			}
			var facts = new JsonObject();
			facts.add("telemetry", telemetry.deepCopy());
			long id = CalibrationAuditFactsRepository.append(connection, 1, 1, null, null, "ACTIVE", "ACTIVE",
					"ACCEPT", null, null, "Operator", 1, 0, null, facts);
			assertEquals(facts, CalibrationAuditFactsRepository.readFacts(connection, id));
			connection.commit();
			telemetry.addProperty("voltage", 9.9);
			facts.add("telemetry", telemetry);
			assertEquals("23514", assertThrows(SQLException.class, () -> CalibrationAuditFactsRepository.append(
					connection, 1, 1, null, null, "ACTIVE", "ACTIVE", "BAD", null, null, "Operator", 2, 0,
					null, facts)).getSQLState());
			connection.rollback();
		}
	}

	@Test
	public void contractedAuditRequiresTypedFactsAtCommitAndAllowsTransactionalAppend() throws Exception {
		try (var connection = this.connection(); var statement = connection.createStatement()) {
			CalibrationAuditSchemaMigration.contract(connection);
			CalibrationAuditSchemaMigration.contract(connection);
			connection.commit();
			statement.executeUpdate("""
					INSERT INTO bms.calibration_transition(calibration_event_id,calibration_stage_id,to_state,action,
					resulting_event_version,transition_order) VALUES (1,1,'ACTIVE','MISSING_FACTS',1,0)
					""");
			assertEquals("23514", assertThrows(SQLException.class, connection::commit).getSQLState());
			connection.rollback();
			try (var rows = statement.executeQuery("SELECT count(*) FROM bms.calibration_transition")) {
				rows.next();
				assertEquals(0L, rows.getLong(1));
			}
			long id = CalibrationAuditFactsRepository.append(connection, 1, 1, null, null, "ACTIVE", "ABORTED",
					"ABORT", "No cell data", null, "Operator", 1, 0, null, new JsonObject());
			connection.commit();
			assertEquals(new JsonObject(), CalibrationAuditFactsRepository.readFacts(connection, id));
			CalibrationAuditSchemaMigration.contract(connection);
			connection.commit();
		}
	}

	@Test
	public void auditAcknowledgementsAreSealedAfterCommitWithoutRejectingSavepoints() throws Exception {
		try (var connection = this.connection(); var statement = connection.createStatement()) {
			CalibrationAuditSchemaMigration.contract(connection);
			connection.commit();
			var savepoint = connection.setSavepoint();
			long id = CalibrationAuditFactsRepository.append(connection, 1, 1, null, null, "ACTIVE", "ACTIVE",
					"ACKNOWLEDGE", null, null, "Operator", 1, 0, null,
					JsonParser.parseString("{\"acknowledgedEvidence\":[]}"));
			connection.releaseSavepoint(savepoint);
			statement.executeUpdate("INSERT INTO bms.calibration_audit_acknowledgement VALUES(" + id + ",0,'A')");
			// The real repository also supports several complete appends in this transaction.
			long secondId = CalibrationAuditFactsRepository.append(connection, 1, 1, null, null, "ACTIVE", "ACTIVE",
					"ACKNOWLEDGE", null, null, "Operator", 1, 1, null,
					JsonParser.parseString("{\"acknowledgedEvidence\":[\"B\",\"A\",\"B\"]}"));
			connection.commit();
			assertEquals(JsonParser.parseString("{\"acknowledgedEvidence\":[\"A\"]}"),
					CalibrationAuditFactsRepository.readFacts(connection, id));
			assertEquals(JsonParser.parseString("{\"acknowledgedEvidence\":[\"B\",\"A\",\"B\"]}"),
					CalibrationAuditFactsRepository.readFacts(connection, secondId));
			assertEquals("55000", assertThrows(SQLException.class, () -> statement.executeUpdate(
					"INSERT INTO bms.calibration_audit_acknowledgement VALUES(" + secondId + ",3,'LATE')")).getSQLState());
			connection.rollback();
		}
	}

	@Test
	public void backfillIsIdempotentAndMergesProcessActionsBeforeContract() throws Exception {
		try (var connection = this.connection(); var statement = connection.createStatement()) {
			statement.execute("""
					INSERT INTO bms.calibration_transition(calibration_event_id,calibration_stage_id,to_state,action,
					resulting_event_version,transition_order,evidence) VALUES (1,1,'ACTIVE','START',1,0,'{"acknowledgedEvidence":[]}')
					""");
			statement.execute("""
					INSERT INTO bms.calibration_process_transition(calibration_event_id,calibration_stage_id,calibration_process_id,
					to_state,action,resulting_event_version,evidence) VALUES (1,1,1,'ACTIVE','START_PROCESS',1,
					'{"attemptNumber":2,"processType":"VOC_BASELINE","appliedPolicy":{"vocCurrentDeadbandA":0.1}}')
					""");
			CalibrationAuditSchemaMigration.backfill(connection);
			CalibrationAuditSchemaMigration.backfill(connection);
			try (var rows = statement.executeQuery("SELECT count(*),count(*) FILTER(WHERE scope='PROCESS') FROM bms.calibration_transition")) {
				rows.next();
				assertEquals(2L, rows.getLong(1));
				assertEquals(1L, rows.getLong(2));
			}
			CalibrationAuditSchemaMigration.contract(connection);
			connection.commit();
			try (var rows = statement.executeQuery("SELECT count(*) FROM information_schema.columns WHERE table_schema='bms' AND data_type IN ('json','jsonb')")) {
				rows.next();
				assertEquals(0L, rows.getLong(1));
			}
			assertTrue(CalibrationAuditFactsRepository.readFacts(connection, 1).getAsJsonObject().has("acknowledgedEvidence"));
			assertEquals("55000", assertThrows(SQLException.class,
					() -> statement.executeUpdate("UPDATE bms.calibration_audit_fact SET fact_attempt_number=999")).getSQLState());
			connection.rollback();
		}
	}

	private Connection connection() throws SQLException {
		var connection = this.dataSource.getConnection();
		connection.setAutoCommit(false);
		return connection;
	}
}
