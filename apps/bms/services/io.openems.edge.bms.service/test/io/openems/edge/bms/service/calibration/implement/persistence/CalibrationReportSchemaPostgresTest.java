package io.openems.edge.bms.service.calibration.implement.persistence;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Destructive fixture: the database name must explicitly start with bms_test_. */
public class CalibrationReportSchemaPostgresTest {

	private static final UUID ACTOR = UUID.fromString("00000000-0000-0000-0000-000000000001");
	private static final String STRING = "00000000-0000-0000-0000-000000000002";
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
			assumeTrue("Refusing to change a non-disposable database", rows.getString(1).startsWith("bms_test_"));
			this.disposableValidated = true;
		}
		try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement()) {
			statement.execute("DROP SCHEMA IF EXISTS bms CASCADE");
			statement.execute("CREATE SCHEMA bms");
			statement.execute("""
				CREATE TABLE bms.auth_user(id UUID PRIMARY KEY);
				CREATE TABLE bms.bms_string(id UUID PRIMARY KEY);
				CREATE TABLE bms.calibration_event(id BIGINT PRIMARY KEY,event_type TEXT,string_id UUID,created_by UUID,
				created_by_name TEXT,started_at TIMESTAMPTZ,event_version BIGINT,status TEXT,closed_at TIMESTAMPTZ,final_result JSONB);
				CREATE TABLE bms.calibration_event_configuration(event_id BIGINT PRIMARY KEY,cell_count INTEGER,reference_baseline_ah NUMERIC);
				CREATE TABLE bms.calibration_stage(id BIGINT PRIMARY KEY,calibration_event_id BIGINT,stage_order INTEGER,
				stage_type TEXT,state TEXT,result TEXT,frozen_result_v NUMERIC,UNIQUE(id,calibration_event_id));
				CREATE TABLE bms.calibration_sample(id BIGINT PRIMARY KEY,calibration_event_id BIGINT,string_voltage_v NUMERIC,
				UNIQUE(id,calibration_event_id));
				CREATE TABLE bms.calibration_cell_sample(sample_id BIGINT,cell_index INTEGER,voltage_v NUMERIC,PRIMARY KEY(sample_id,cell_index));
				CREATE TABLE bms.calibration_report(calibration_event_id BIGINT PRIMARY KEY,report_schema_version SMALLINT NOT NULL,
				report_data JSONB NOT NULL,generated_at TIMESTAMPTZ NOT NULL DEFAULT now(),generated_by UUID NOT NULL,content_hash TEXT NOT NULL);
				CREATE FUNCTION bms.calibration_configuration_json(owner_id BIGINT) RETURNS jsonb LANGUAGE sql STABLE AS $$
				SELECT jsonb_build_object('cellCount',cell_count,'referenceBaselineAh',reference_baseline_ah)
				FROM bms.calibration_event_configuration WHERE event_id=owner_id $$;
				CREATE FUNCTION bms.calibration_event_missing_evidence(owner_id BIGINT) RETURNS jsonb LANGUAGE sql STABLE AS $$ SELECT '[]'::jsonb $$;
				CREATE FUNCTION bms.calibration_stage_properties(owner_id BIGINT) RETURNS jsonb LANGUAGE sql STABLE AS $$
				SELECT jsonb_build_object('stringVoltageV',frozen_result_v) FROM bms.calibration_stage WHERE id=owner_id $$;
				CREATE FUNCTION bms.calibration_sample_evidence(owner_id BIGINT) RETURNS jsonb LANGUAGE sql STABLE AS $$
				SELECT jsonb_build_object('id',s.id,'calibration_event_id',s.calibration_event_id,'string_voltage_v',s.string_voltage_v,
				'cells',(SELECT COALESCE(jsonb_agg(jsonb_build_object('calibration_sample_id',c.sample_id,'cell_index',c.cell_index,
				'voltage_v',c.voltage_v) ORDER BY c.cell_index),'[]'::jsonb) FROM bms.calibration_cell_sample c WHERE c.sample_id=s.id))
				FROM bms.calibration_sample s WHERE s.id=owner_id $$
				""");
			statement.execute("INSERT INTO bms.auth_user VALUES('" + ACTOR + "')");
			statement.execute("INSERT INTO bms.bms_string VALUES('" + STRING + "')");
			seedEvent(connection, 1, 4, true);
			try (var insert = connection.prepareStatement("""
				INSERT INTO bms.calibration_report VALUES(1,2,?::jsonb,now(),?,'retired-hash')
				""")) {
				insert.setString(1, report(1, 4).toString());
				insert.setObject(2, ACTOR);
				insert.executeUpdate();
			}
			statement.execute("UPDATE bms.calibration_event SET final_result=(SELECT report_data FROM bms.calibration_report WHERE calibration_event_id=1) WHERE id=1");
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
	public void strictBackfillIsIdempotentAndReadUsesTheCapturedEvidenceAndStageSet() throws SQLException {
		try (var connection = transaction(); var statement = connection.createStatement()) {
			CalibrationReportSchemaMigration.migrate(connection);
			CalibrationReportSchemaMigration.migrate(connection);
			var read = CalibrationReportRepository.readJson(connection, 1);
			CalibrationAuditFactsRepository.verifySubset(CalibrationReportRepository.normalize(report(1, 4)), read, "report");
			assertFalse(read.has("auditManifest"));
			assertFalse(read.has("auditManifestSha256"));
			assertFalse(read.has("referenceCalibrationEventId"));
			statement.execute("INSERT INTO bms.calibration_sample VALUES(99,1,999)");
			statement.execute("INSERT INTO bms.calibration_stage VALUES(99,1,1,'COMPLETION','COMPLETED','PASS',999)");
			var unchanged = CalibrationReportRepository.readJson(connection, 1);
			assertEquals(1, unchanged.getAsJsonObject("latestTelemetryEvidence").get("id").getAsLong());
			assertEquals(1, unchanged.getAsJsonArray("stages").size());
			assertEquals(240, unchanged.getAsJsonArray("stages").get(0).getAsJsonObject()
					.getAsJsonObject("properties").get("stringVoltageV").getAsInt());
			assertThrows(SQLException.class, () -> statement.execute("UPDATE bms.calibration_report_stage SET stage_order=4"));
			connection.rollback();
		}
	}

	@Test
	public void differentReportCopiesBlockTheEntireMigration() throws SQLException {
		try (var connection = transaction(); var statement = connection.createStatement()) {
			statement.execute("UPDATE bms.calibration_event SET final_result=jsonb_set(final_result,'{configuration,cellCount}','3') WHERE id=1");
			assertThrows(SQLException.class, () -> CalibrationReportSchemaMigration.migrate(connection));
			connection.rollback();
			try (var rows = statement.executeQuery("SELECT count(*) FROM information_schema.columns WHERE table_schema='bms' AND table_name='calibration_report' AND column_name='resulting_event_version'")) {
				assertTrue(rows.next());
				assertEquals(0, rows.getInt(1));
			}
		}
	}

	@Test
	public void closedReportsCannotAppendAnotherStageBinding() throws SQLException {
		try (var connection = transaction(); var statement = connection.createStatement()) {
			CalibrationReportSchemaMigration.migrate(connection);
			CalibrationReportSchemaMigration.installGuards(connection);
			statement.execute("INSERT INTO bms.calibration_stage VALUES(99,1,1,'COMPLETION','COMPLETED','PASS',999)");
			assertEquals("55000", assertThrows(SQLException.class, () -> statement.executeUpdate(
					"INSERT INTO bms.calibration_report_stage VALUES(1,1,99)")).getSQLState());
			connection.rollback();
		}
	}

	@Test
	public void completeKnownSchemaOneShapeIsVerifiedWithoutInventingMissingFields() throws SQLException {
		try (var connection = transaction(); var statement = connection.createStatement()) {
			statement.execute("""
				UPDATE bms.calibration_report SET report_schema_version=1,
				report_data=jsonb_set(report_data,'{reportSchemaVersion}','1')
				""");
			statement.execute("UPDATE bms.calibration_event SET final_result=(SELECT report_data FROM bms.calibration_report WHERE calibration_event_id=1)");
			CalibrationReportSchemaMigration.migrate(connection);
			CalibrationReportSchemaMigration.migrate(connection);
			var read = CalibrationReportRepository.readJson(connection, 1);
			assertEquals(1, read.get("reportSchemaVersion").getAsInt());
			assertEquals(2, read.getAsJsonObject("configuration").get("cellCount").getAsInt());
			assertEquals(2, read.getAsJsonObject("latestTelemetryEvidence").getAsJsonArray("cells").size());
			connection.rollback();
		}
	}

	@Test
	public void unknownVersionOrMissingKnownSchemaOneFieldBlocksMigration() throws SQLException {
		for (var mutation : new String[] {
				"UPDATE bms.calibration_report SET report_schema_version=99,report_data=jsonb_set(report_data,'{reportSchemaVersion}','99')",
				"UPDATE bms.calibration_report SET report_schema_version=1,report_data=jsonb_set(report_data,'{reportSchemaVersion}','1')-'createdByName'" }) {
			try (var connection = transaction(); var statement = connection.createStatement()) {
				statement.execute(mutation);
				statement.execute("UPDATE bms.calibration_event SET final_result=(SELECT report_data FROM bms.calibration_report WHERE calibration_event_id=1)");
				assertThrows(SQLException.class, () -> CalibrationReportSchemaMigration.migrate(connection));
				connection.rollback();
			}
		}
	}

	@Test
	public void changedCanonicalMeasurementConfigurationOrCellSetBlocksBackfill() throws SQLException {
		for (var mutation : new String[] {
				"UPDATE bms.calibration_sample SET string_voltage_v=241 WHERE id=1",
				"UPDATE bms.calibration_event_configuration SET cell_count=3 WHERE event_id=1",
				"DELETE FROM bms.calibration_cell_sample WHERE sample_id=1 AND cell_index=2" }) {
			try (var connection = transaction(); var statement = connection.createStatement()) {
				statement.execute(mutation);
				assertThrows(SQLException.class, () -> CalibrationReportSchemaMigration.migrate(connection));
				connection.rollback();
			}
		}
	}

	@Test
	public void unknownLegacyFieldsAreNotSilentlyDiscarded() throws SQLException {
		try (var connection = transaction(); var statement = connection.createStatement()) {
			statement.execute("UPDATE bms.calibration_report SET report_data=report_data||'{\"unmappedBusinessFact\":42}'::jsonb");
			statement.execute("UPDATE bms.calibration_event SET final_result=(SELECT report_data FROM bms.calibration_report WHERE calibration_event_id=1)");
			assertThrows(SQLException.class, () -> CalibrationReportSchemaMigration.migrate(connection));
			connection.rollback();
		}
	}

	@Test
	public void newReportSaveAfterContractStoresTypedFactsAndPreservesBusinessForeignKeys() throws SQLException {
		try (var connection = transaction(); var statement = connection.createStatement()) {
			CalibrationReportSchemaMigration.migrate(connection);
			statement.execute("ALTER TABLE bms.calibration_report DROP COLUMN report_data,DROP COLUMN content_hash");
			statement.execute("ALTER TABLE bms.calibration_event DROP COLUMN final_result");
			seedEvent(connection, 2, 1, false);
			CalibrationReportRepository.save(connection, 2, report(2, 2), ACTOR);
			var read = CalibrationReportRepository.readJson(connection, 2);
			assertEquals(2, read.get("calibrationEventId").getAsLong());
			assertEquals(2, read.getAsJsonObject("latestTelemetryEvidence").get("id").getAsLong());
			assertFalse(read.has("auditManifest"));
			assertThrows(SQLException.class, () -> statement.execute("UPDATE bms.calibration_report SET latest_telemetry_sample_id=1 WHERE calibration_event_id=2"));
			connection.rollback();
		}
	}

	private static void seedEvent(Connection connection, long id, long version, boolean closed) throws SQLException {
		try (var event = connection.prepareStatement("""
			INSERT INTO bms.calibration_event(id,event_type,string_id,created_by,created_by_name,started_at,event_version,status,closed_at)
			VALUES(?,'MONTHLY_INSPECTION',?,?,'Operator','2026-10-29T00:00:00Z',?,?,CASE WHEN ? THEN '2026-10-29T01:00:00Z'::timestamptz ELSE NULL END)
			""")) {
			event.setLong(1, id);
			event.setObject(2, UUID.fromString(STRING));
			event.setObject(3, ACTOR);
			event.setLong(4, version);
			event.setString(5, closed ? "COMPLETED" : "ACTIVE");
			event.setBoolean(6, closed);
			event.executeUpdate();
		}
		try (var statement = connection.createStatement()) {
			statement.execute("INSERT INTO bms.calibration_event_configuration VALUES(" + id + ",2,200)");
			statement.execute("INSERT INTO bms.calibration_stage VALUES(" + id + "," + id + ",0,'COMPLETION','COMPLETED','PASS',240)");
			statement.execute("INSERT INTO bms.calibration_sample VALUES(" + id + "," + id + ",240)");
			statement.execute("INSERT INTO bms.calibration_cell_sample VALUES(" + id + ",1,2.1),(" + id + ",2,2.2)");
		}
	}

	private static JsonObject report(long eventId, long version) {
		return JsonParser.parseString("""
			{"reportSchemaVersion":2,"calibrationEventId":%d,"resultingEventVersion":%d,
			"eventType":"MONTHLY_INSPECTION","stringId":"%s","finalStatus":"COMPLETED",
			"configuration":{"cellCount":2,"referenceBaselineAh":200},"createdBy":"%s","createdByName":"Operator",
			"startedAt":"2026-10-29T00:00:00Z","missingEvidence":[],
			"stages":[{"order":0,"type":"COMPLETION","state":"COMPLETED","result":"PASS","properties":{"stringVoltageV":240}}],
			"latestTelemetryEvidence":{"id":%d,"calibration_event_id":%d,"string_voltage_v":240,"cells":[
			{"calibration_sample_id":%d,"cell_index":1,"voltage_v":2.1},{"calibration_sample_id":%d,"cell_index":2,"voltage_v":2.2}]},
			"auditManifest":{"sampleCount":1},"auditManifestSha256":"retired","referenceCalibrationEventId":null}
			""".formatted(eventId, version, STRING, ACTOR, eventId, eventId, eventId, eventId)).getAsJsonObject();
	}

	private Connection transaction() throws SQLException {
		var connection = this.dataSource.getConnection();
		connection.setAutoCommit(false);
		return connection;
	}
}
