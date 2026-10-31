package io.openems.edge.bms.service.calibration.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

import com.google.gson.JsonParser;

/** Typed report expansion and fail-closed legacy verification. The caller owns the global contract DROP. */
public final class CalibrationReportSchemaMigration {

	private CalibrationReportSchemaMigration() {
	}

	public static void migrate(Connection connection) throws SQLException {
		CalibrationListsRepository.requireTransaction(connection);
		try (var statement = connection.createStatement()) {
			statement.execute("""
				CREATE TABLE IF NOT EXISTS bms.calibration_report (
					calibration_event_id BIGINT PRIMARY KEY REFERENCES bms.calibration_event(id) ON DELETE RESTRICT,
					report_schema_version SMALLINT NOT NULL CHECK(report_schema_version>0),
					resulting_event_version BIGINT NOT NULL CHECK(resulting_event_version>0),
					final_status VARCHAR(32) NOT NULL CHECK(final_status IN ('COMPLETED','ABORTED','CANCELLED')),
					event_type VARCHAR(32) NOT NULL,string_id UUID NOT NULL REFERENCES bms.bms_string(id),
					event_created_by UUID NOT NULL REFERENCES bms.auth_user(id),event_created_by_name VARCHAR(160),
					event_started_at TIMESTAMPTZ,latest_telemetry_sample_id BIGINT,
					generated_at TIMESTAMPTZ NOT NULL DEFAULT now(),generated_by UUID NOT NULL REFERENCES bms.auth_user(id))
				""");
			statement.execute("""
				ALTER TABLE bms.calibration_report
				ADD COLUMN IF NOT EXISTS resulting_event_version BIGINT CHECK(resulting_event_version>0),
				ADD COLUMN IF NOT EXISTS final_status VARCHAR(32) CHECK(final_status IN ('COMPLETED','ABORTED','CANCELLED')),
				ADD COLUMN IF NOT EXISTS event_type VARCHAR(32),ADD COLUMN IF NOT EXISTS string_id UUID REFERENCES bms.bms_string(id),
				ADD COLUMN IF NOT EXISTS event_created_by UUID REFERENCES bms.auth_user(id),
				ADD COLUMN IF NOT EXISTS event_created_by_name VARCHAR(160),ADD COLUMN IF NOT EXISTS event_started_at TIMESTAMPTZ,
				ADD COLUMN IF NOT EXISTS latest_telemetry_sample_id BIGINT
				""");
			statement.execute("""
				DO $$ BEGIN
				IF NOT EXISTS(SELECT 1 FROM pg_constraint WHERE conrelid='bms.calibration_report'::regclass
				AND conname='calibration_report_telemetry_owner') THEN
				ALTER TABLE bms.calibration_report ADD CONSTRAINT calibration_report_telemetry_owner
				FOREIGN KEY(latest_telemetry_sample_id,calibration_event_id)
				REFERENCES bms.calibration_sample(id,calibration_event_id) ON DELETE RESTRICT;
				END IF; END $$
				""");
			statement.execute("""
				CREATE TABLE IF NOT EXISTS bms.calibration_report_stage (
					report_event_id BIGINT NOT NULL REFERENCES bms.calibration_report(calibration_event_id) ON DELETE RESTRICT,
					stage_order INTEGER NOT NULL CHECK(stage_order>=0),stage_id BIGINT NOT NULL,
					PRIMARY KEY(report_event_id,stage_order),UNIQUE(report_event_id,stage_id),
					FOREIGN KEY(stage_id,report_event_id) REFERENCES bms.calibration_stage(id,calibration_event_id) ON DELETE RESTRICT)
				""");
		}
		createProjection(connection);
		if (columnExists(connection, "calibration_report", "report_data")) {
			if (!columnExists(connection, "calibration_event", "final_result")) {
				throw CalibrationReportRepository.invalid("legacy final result is unavailable for duplicate verification");
			}
			try (var query = connection.prepareStatement("""
				SELECT r.calibration_event_id,r.report_schema_version,r.report_data,r.generated_by,e.final_result
				FROM bms.calibration_report r JOIN bms.calibration_event e ON e.id=r.calibration_event_id
				ORDER BY r.calibration_event_id
				"""); var rows = query.executeQuery()) {
				while (rows.next()) {
					var report = CalibrationReportRepository.normalize(JsonParser.parseString(rows.getString(3)));
					if (rows.getString(5) == null
							|| !report.equals(CalibrationReportRepository.normalize(JsonParser.parseString(rows.getString(5))))) {
						throw CalibrationReportRepository.invalid("report/final result copies differ for event " + rows.getLong(1));
					}
					if (CalibrationReportRepository.integer(report.get("reportSchemaVersion")) != rows.getInt(2)) {
						throw CalibrationReportRepository.invalid("legacy report schema header");
					}
					CalibrationReportRepository.backfill(connection, rows.getLong(1), report, rows.getObject(4, UUID.class));
				}
			}
		}
		if (columnExists(connection, "calibration_event", "final_result")) {
			try (var statement = connection.createStatement(); var rows = statement.executeQuery("""
				SELECT e.id FROM bms.calibration_event e WHERE e.final_result IS NOT NULL
				AND NOT EXISTS(SELECT 1 FROM bms.calibration_report r WHERE r.calibration_event_id=e.id) LIMIT 1
				""")) {
				if (rows.next()) {
					throw CalibrationReportRepository.invalid("final result without report for event " + rows.getLong(1));
				}
			}
		}
		try (var statement = connection.createStatement()) {
			statement.execute("""
				ALTER TABLE bms.calibration_report ALTER COLUMN resulting_event_version SET NOT NULL,
				ALTER COLUMN final_status SET NOT NULL,ALTER COLUMN event_type SET NOT NULL,
				ALTER COLUMN string_id SET NOT NULL,ALTER COLUMN event_created_by SET NOT NULL
				""");
			statement.execute("""
				CREATE OR REPLACE FUNCTION bms.guard_calibration_report_stage() RETURNS trigger AS $$
				BEGIN RAISE EXCEPTION 'calibration report stages are immutable' USING ERRCODE='55000'; END $$ LANGUAGE plpgsql
				""");
			statement.execute("DROP TRIGGER IF EXISTS calibration_report_stage_immutable ON bms.calibration_report_stage");
			statement.execute("""
				CREATE TRIGGER calibration_report_stage_immutable BEFORE UPDATE OR DELETE ON bms.calibration_report_stage
				FOR EACH ROW EXECUTE FUNCTION bms.guard_calibration_report_stage()
				""");
		}
	}

	/** Backfill may attach existing closed stages; runtime may only bind before event closure. */
	public static void installGuards(Connection connection) throws SQLException {
		CalibrationListsRepository.requireTransaction(connection);
		try (var statement = connection.createStatement()) {
			statement.execute("""
				CREATE OR REPLACE FUNCTION bms.guard_calibration_report_stage_insert() RETURNS trigger LANGUAGE plpgsql AS $$
				DECLARE event_closed TIMESTAMPTZ;
				BEGIN
				 SELECT closed_at INTO event_closed FROM bms.calibration_event WHERE id=NEW.report_event_id FOR UPDATE;
				 IF NOT FOUND THEN RAISE EXCEPTION 'Missing report event owner' USING ERRCODE='23503'; END IF;
				 IF event_closed IS NOT NULL THEN
				  RAISE EXCEPTION 'Closed calibration report stage set is immutable' USING ERRCODE='55000';
				 END IF;
				 RETURN NEW;
				END $$
				""");
			statement.execute("DROP TRIGGER IF EXISTS calibration_report_stage_insert_guard ON bms.calibration_report_stage");
			statement.execute("""
				CREATE TRIGGER calibration_report_stage_insert_guard BEFORE INSERT ON bms.calibration_report_stage
				FOR EACH ROW EXECUTE FUNCTION bms.guard_calibration_report_stage_insert()
				""");
		}
	}

	private static void createProjection(Connection connection) throws SQLException {
		try (var statement = connection.createStatement()) {
			statement.execute("""
				CREATE OR REPLACE FUNCTION bms.calibration_report_json(owner_event_id BIGINT) RETURNS jsonb
				LANGUAGE sql STABLE AS $$ SELECT jsonb_build_object(
				'reportSchemaVersion',r.report_schema_version,'calibrationEventId',r.calibration_event_id,
				'resultingEventVersion',r.resulting_event_version,'eventType',r.event_type,'stringId',r.string_id,
				'finalStatus',r.final_status,'configuration',bms.calibration_configuration_json(r.calibration_event_id),
				'createdBy',r.event_created_by,'createdByName',r.event_created_by_name,
				'startedAt',CASE WHEN r.event_started_at IS NULL THEN NULL ELSE
				to_char(r.event_started_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"') END,
				'missingEvidence',bms.calibration_event_missing_evidence(r.calibration_event_id),
				'stages',(SELECT COALESCE(jsonb_agg(jsonb_build_object('order',rs.stage_order,'type',s.stage_type,
				'state',s.state,'result',s.result,'properties',bms.calibration_stage_properties(s.id))
				ORDER BY rs.stage_order),'[]'::jsonb) FROM bms.calibration_report_stage rs
				JOIN bms.calibration_stage s ON s.id=rs.stage_id AND s.calibration_event_id=rs.report_event_id
				WHERE rs.report_event_id=r.calibration_event_id),
				'latestTelemetryEvidence',CASE WHEN r.latest_telemetry_sample_id IS NULL THEN NULL
				ELSE bms.calibration_sample_evidence(r.latest_telemetry_sample_id) END)
				FROM bms.calibration_report r WHERE r.calibration_event_id=owner_event_id $$
				""");
		}
	}

	private static boolean columnExists(Connection connection, String table, String column) throws SQLException {
		try (var query = connection.prepareStatement("""
			SELECT 1 FROM information_schema.columns WHERE table_schema='bms' AND table_name=? AND column_name=?
			""")) {
			query.setString(1, table);
			query.setString(2, column);
			try (var rows = query.executeQuery()) {
				return rows.next();
			}
		}
	}
}
