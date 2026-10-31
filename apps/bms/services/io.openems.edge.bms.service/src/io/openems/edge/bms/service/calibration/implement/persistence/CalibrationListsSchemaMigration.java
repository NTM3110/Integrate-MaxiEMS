package io.openems.edge.bms.service.calibration.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.google.gson.JsonParser;

/** Expand and strictly backfill ordered calibration codes. The global migration owns legacy-column removal. */
public final class CalibrationListsSchemaMigration {

	private CalibrationListsSchemaMigration() {
	}

	/** Run after creation of the typed calibration_runtime parent, in the global migration transaction. */
	public static void migrate(Connection connection) throws SQLException {
		CalibrationListsRepository.requireTransaction(connection);
		var newEventBlockers = !tableExists(connection, "calibration_event_blocker");
		var newMissingEvidence = !tableExists(connection, "calibration_event_missing_evidence");
		var newStageBlockers = !tableExists(connection, "calibration_stage_blocker");
		try (var statement = connection.createStatement()) {
			statement.execute("""
				CREATE TABLE IF NOT EXISTS bms.calibration_event_blocker (
					event_id BIGINT NOT NULL REFERENCES bms.calibration_event(id) ON DELETE CASCADE,
					ordinal INTEGER NOT NULL CHECK(ordinal>=0), code TEXT NOT NULL CHECK(btrim(code)<>''),
					PRIMARY KEY(event_id,ordinal))
				""");
			statement.execute("""
				CREATE TABLE IF NOT EXISTS bms.calibration_event_missing_evidence (
					event_id BIGINT NOT NULL REFERENCES bms.calibration_event(id) ON DELETE CASCADE,
					ordinal INTEGER NOT NULL CHECK(ordinal>=0), code TEXT NOT NULL CHECK(btrim(code)<>''),
					PRIMARY KEY(event_id,ordinal))
				""");
			statement.execute("""
				ALTER TABLE bms.calibration_stage ADD COLUMN IF NOT EXISTS blocker_detail_present BOOLEAN NOT NULL DEFAULT FALSE
				""");
			statement.execute("""
				CREATE TABLE IF NOT EXISTS bms.calibration_stage_blocker (
					stage_id BIGINT NOT NULL REFERENCES bms.calibration_stage(id) ON DELETE CASCADE,
					ordinal INTEGER NOT NULL CHECK(ordinal>=0), code TEXT NOT NULL CHECK(btrim(code)<>''),
					PRIMARY KEY(stage_id,ordinal))
				""");
			statement.execute("""
				CREATE TABLE IF NOT EXISTS bms.calibration_runtime_blocker (
					runtime_id BIGINT NOT NULL REFERENCES bms.calibration_runtime(id) ON DELETE CASCADE,
					ordinal INTEGER NOT NULL CHECK(ordinal>=0), code TEXT NOT NULL CHECK(btrim(code)<>''),
					PRIMARY KEY(runtime_id,ordinal))
				""");
		}
		backfillEventBlockers(connection, newEventBlockers);
		backfillMissingEvidence(connection, newMissingEvidence);
		backfillStageBlockers(connection, newStageBlockers);
		createReadProjections(connection);
	}

	/** Install after backfill: closed reports read these frozen event-owned lists. */
	public static void installEventGuards(Connection connection) throws SQLException {
		CalibrationListsRepository.requireTransaction(connection);
		try (var statement = connection.createStatement()) {
			statement.execute("""
				CREATE OR REPLACE FUNCTION bms.guard_calibration_event_list() RETURNS trigger LANGUAGE plpgsql AS $$
				DECLARE owner_event BIGINT; event_closed TIMESTAMPTZ;
				BEGIN
				 owner_event:=CASE WHEN TG_OP='DELETE' THEN OLD.event_id ELSE NEW.event_id END;
				 SELECT closed_at INTO event_closed FROM bms.calibration_event WHERE id=owner_event FOR UPDATE;
				 IF NOT FOUND THEN
				  IF TG_OP='DELETE' THEN RETURN OLD; END IF;
				  RAISE EXCEPTION 'Missing calibration list event owner' USING ERRCODE='23503';
				 END IF;
				 IF event_closed IS NOT NULL THEN
				  RAISE EXCEPTION 'Closed calibration event lists are immutable' USING ERRCODE='55000';
				 END IF;
				 IF TG_OP='UPDATE' AND OLD.event_id<>NEW.event_id THEN
				  RAISE EXCEPTION 'Calibration list event owner is immutable' USING ERRCODE='55000';
				 END IF;
				 IF TG_OP='DELETE' THEN RETURN OLD; ELSE RETURN NEW; END IF;
				END $$
				""");
			for (var table : List.of("calibration_event_blocker", "calibration_event_missing_evidence")) {
				statement.execute("DROP TRIGGER IF EXISTS calibration_event_list_guard ON bms." + table);
				statement.execute("CREATE TRIGGER calibration_event_list_guard BEFORE INSERT OR UPDATE OR DELETE ON bms."
						+ table + " FOR EACH ROW EXECUTE FUNCTION bms.guard_calibration_event_list()");
			}
		}
	}

	/** Newly inserted typed runtime owners may import legacy codes; an existing owner is only compared. */
	public static void migrateRuntimeBlockers(Connection connection, long runtimeId, String legacyJson,
			boolean newlyInserted) throws SQLException {
		CalibrationListsRepository.requireTransaction(connection);
		var codes = decodeLegacy(legacyJson, false);
		if (newlyInserted) {
			CalibrationListsRepository.writeRuntimeBlockers(connection, runtimeId, codes);
		} else if (!codes.equals(CalibrationListsRepository.readRuntimeBlockers(connection, runtimeId))) {
			throw conflict("runtime", runtimeId);
		}
	}

	/** Comparison-only rerun: never overwrite a typed empty list with stale legacy data. */
	public static void migrateRuntimeBlockers(Connection connection, long runtimeId, String legacyJson)
			throws SQLException {
		migrateRuntimeBlockers(connection, runtimeId, legacyJson, false);
	}

	static List<String> decodeLegacy(String json, boolean nullable) throws SQLException {
		if (json == null) {
			if (nullable) {
				return null;
			}
			throw new SQLException("Unexpected NULL calibration code list", "22023");
		}
		try {
			var value = JsonParser.parseString(json);
			if (!value.isJsonArray()) {
				throw new IllegalArgumentException("Expected array");
			}
			var codes = new ArrayList<String>();
			for (var item : value.getAsJsonArray()) {
				if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString() || item.getAsString().isBlank()) {
					throw new IllegalArgumentException("Expected nonblank string code");
				}
				codes.add(item.getAsString());
			}
			return List.copyOf(codes);
		} catch (RuntimeException invalid) {
			// Do not include the serialized payload in diagnostics.
			throw new SQLException("Invalid legacy calibration code list; expected an array of nonblank strings", "22023",
					invalid);
		}
	}

	private static void backfillEventBlockers(Connection connection, boolean newTable) throws SQLException {
		if (!columnExists(connection, "calibration_event", "blockers")) {
			return;
		}
		try (var query = connection.prepareStatement("SELECT id,blockers FROM bms.calibration_event ORDER BY id");
				var rows = query.executeQuery()) {
			while (rows.next()) {
				var id = rows.getLong(1);
				var codes = decodeLegacy(rows.getString(2), false);
				if (newTable) {
					CalibrationListsRepository.writeEventBlockers(connection, id, codes);
				} else if (!codes.equals(CalibrationListsRepository.readEventBlockers(connection, id))) {
					throw conflict("event blockers", id);
				}
			}
		}
	}

	private static void backfillMissingEvidence(Connection connection, boolean newTable) throws SQLException {
		if (!columnExists(connection, "calibration_event", "missing_evidence")) {
			return;
		}
		try (var query = connection.prepareStatement("SELECT id,missing_evidence FROM bms.calibration_event ORDER BY id");
				var rows = query.executeQuery()) {
			while (rows.next()) {
				var id = rows.getLong(1);
				var codes = decodeLegacy(rows.getString(2), false);
				if (newTable) {
					CalibrationListsRepository.writeEventMissingEvidence(connection, id, codes);
				} else if (!codes.equals(CalibrationListsRepository.readEventMissingEvidence(connection, id))) {
					throw conflict("missing evidence", id);
				}
			}
		}
	}

	private static void backfillStageBlockers(Connection connection, boolean newTable) throws SQLException {
		if (!columnExists(connection, "calibration_stage", "blocker_detail")) {
			return;
		}
		try (var query = connection.prepareStatement("SELECT id,blocker_detail FROM bms.calibration_stage ORDER BY id");
				var rows = query.executeQuery()) {
			while (rows.next()) {
				var id = rows.getLong(1);
				var codes = decodeLegacy(rows.getString(2), true);
				if (newTable) {
					CalibrationListsRepository.writeStageBlockers(connection, id, codes);
				} else if (!Objects.equals(codes, CalibrationListsRepository.readStageBlockers(connection, id))) {
					throw conflict("stage blockers", id);
				}
			}
		}
	}

	private static void createReadProjections(Connection connection) throws SQLException {
		try (var statement = connection.createStatement()) {
			// These functions construct read/API projections; no JSON is persisted.
			statement.execute("""
				CREATE OR REPLACE FUNCTION bms.calibration_event_blockers(owner_event_id BIGINT) RETURNS jsonb
				LANGUAGE sql STABLE AS $$ SELECT COALESCE(jsonb_agg(code ORDER BY ordinal),'[]'::jsonb)
				FROM bms.calibration_event_blocker WHERE event_id=owner_event_id $$
				""");
			statement.execute("""
				CREATE OR REPLACE FUNCTION bms.calibration_event_missing_evidence(owner_event_id BIGINT) RETURNS jsonb
				LANGUAGE sql STABLE AS $$ SELECT COALESCE(jsonb_agg(code ORDER BY ordinal),'[]'::jsonb)
				FROM bms.calibration_event_missing_evidence WHERE event_id=owner_event_id $$
				""");
			statement.execute("""
				CREATE OR REPLACE FUNCTION bms.calibration_stage_blockers(owner_stage_id BIGINT) RETURNS jsonb
				LANGUAGE sql STABLE AS $$ SELECT CASE WHEN s.blocker_detail_present
				THEN (SELECT COALESCE(jsonb_agg(b.code ORDER BY b.ordinal),'[]'::jsonb)
				FROM bms.calibration_stage_blocker b WHERE b.stage_id=s.id) ELSE NULL END
				FROM bms.calibration_stage s WHERE s.id=owner_stage_id $$
				""");
			statement.execute("""
				CREATE OR REPLACE FUNCTION bms.calibration_runtime_blockers(owner_runtime_id BIGINT) RETURNS jsonb
				LANGUAGE sql STABLE AS $$ SELECT COALESCE(jsonb_agg(code ORDER BY ordinal),'[]'::jsonb)
				FROM bms.calibration_runtime_blocker WHERE runtime_id=owner_runtime_id $$
				""");
		}
	}

	private static boolean tableExists(Connection connection, String table) throws SQLException {
		try (var query = connection.prepareStatement("SELECT to_regclass(?) IS NOT NULL")) {
			query.setString(1, "bms." + table);
			try (var rows = query.executeQuery()) {
				rows.next();
				return rows.getBoolean(1);
			}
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

	private static SQLException conflict(String scope, long id) {
		return new SQLException("Conflicting normalized calibration " + scope + " for owner " + id, "22023");
	}
}
