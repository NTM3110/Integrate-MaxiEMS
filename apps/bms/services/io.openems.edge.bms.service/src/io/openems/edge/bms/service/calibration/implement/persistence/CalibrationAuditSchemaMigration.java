package io.openems.edge.bms.service.calibration.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Expand/backfill/contract for fixed action facts and the unified audit stream. */
public final class CalibrationAuditSchemaMigration {

	private CalibrationAuditSchemaMigration() {
	}

	public static void migrate(Connection connection) throws SQLException {
		requireTransaction(connection);
		try (var statement = connection.createStatement()) {
			statement.execute("ALTER TABLE bms.calibration_transition ADD COLUMN IF NOT EXISTS scope VARCHAR(16) NOT NULL DEFAULT 'STAGE' CHECK(scope IN ('STAGE','PROCESS'))");
			statement.execute("ALTER TABLE bms.calibration_transition ADD COLUMN IF NOT EXISTS calibration_process_id BIGINT REFERENCES bms.calibration_process(id)");
			statement.execute("ALTER TABLE bms.calibration_transition ADD COLUMN IF NOT EXISTS process_attempt_number INTEGER CHECK(process_attempt_number>=0)");
			statement.execute("""
					CREATE UNIQUE INDEX IF NOT EXISTS calibration_audit_process_owner
					ON bms.calibration_process(id,calibration_event_id,calibration_stage_id)
					""");
			statement.execute("""
					DO $$ BEGIN
					IF NOT EXISTS(SELECT 1 FROM pg_constraint WHERE conrelid='bms.calibration_transition'::regclass
					 AND conname='calibration_audit_process_owner') THEN
					 ALTER TABLE bms.calibration_transition ADD CONSTRAINT calibration_audit_process_owner
					 FOREIGN KEY(calibration_process_id,calibration_event_id,calibration_stage_id)
					 REFERENCES bms.calibration_process(id,calibration_event_id,calibration_stage_id);
					END IF;
					IF NOT EXISTS(SELECT 1 FROM pg_constraint WHERE conrelid='bms.calibration_transition'::regclass
					 AND conname='calibration_audit_scope_owner') THEN
					 ALTER TABLE bms.calibration_transition ADD CONSTRAINT calibration_audit_scope_owner
					 CHECK((scope='STAGE' AND calibration_process_id IS NULL AND process_attempt_number IS NULL)
					  OR (scope='PROCESS' AND calibration_process_id IS NOT NULL));
					END IF;
					END $$
					""");
			statement.execute(CalibrationAuditFactsRepository.factTableSql());
			for (var link : List.of(
					new String[] { "calibration_audit_fact_sample_fk", "fact_calibration_sample_id", "calibration_sample" },
					new String[] { "calibration_audit_fact_process_fk", "fact_calibration_process_id", "calibration_process" },
					new String[] { "calibration_audit_fact_previous_stage_fk", "fact_previous_current_stage_id", "calibration_stage" })) {
				statement.execute("DO $$ BEGIN IF NOT EXISTS(SELECT 1 FROM pg_constraint"
						+ " WHERE conrelid='bms.calibration_audit_fact'::regclass AND conname='" + link[0] + "') THEN"
						+ " ALTER TABLE bms.calibration_audit_fact ADD CONSTRAINT " + link[0] + " FOREIGN KEY("
						+ link[1] + ") REFERENCES bms." + link[2] + "(id); END IF; END $$");
			}
			statement.execute("""
					CREATE OR REPLACE FUNCTION bms.guard_calibration_audit_fact_owner() RETURNS trigger
					LANGUAGE plpgsql AS $$
					DECLARE owner_event BIGINT; owner_stage BIGINT; owner_process BIGINT;
					BEGIN
					 SELECT calibration_event_id,calibration_stage_id,calibration_process_id
					 INTO owner_event,owner_stage,owner_process FROM bms.calibration_transition WHERE id=NEW.transition_id;
					 IF NOT FOUND THEN
					  RAISE EXCEPTION 'Missing calibration action owner' USING ERRCODE='23503';
					 END IF;
					 IF NEW.telemetry_sample_id IS NOT NULL
					  AND EXISTS(SELECT 1 FROM bms.calibration_sample WHERE id=NEW.telemetry_sample_id)
					  AND NOT EXISTS(SELECT 1 FROM bms.calibration_sample WHERE id=NEW.telemetry_sample_id
					   AND calibration_event_id=owner_event AND calibration_stage_id=owner_stage) THEN
					  RAISE EXCEPTION 'Calibration audit telemetry owner mismatch' USING ERRCODE='23514';
					 END IF;
					 IF NEW.fact_calibration_sample_id IS NOT NULL
					  AND EXISTS(SELECT 1 FROM bms.calibration_sample WHERE id=NEW.fact_calibration_sample_id)
					  AND NOT EXISTS(SELECT 1 FROM bms.calibration_sample WHERE id=NEW.fact_calibration_sample_id
					   AND calibration_event_id=owner_event AND calibration_stage_id=owner_stage) THEN
					  RAISE EXCEPTION 'Calibration audit sample owner mismatch' USING ERRCODE='23514';
					 END IF;
					 IF NEW.fact_calibration_process_id IS NOT NULL
					  AND EXISTS(SELECT 1 FROM bms.calibration_process WHERE id=NEW.fact_calibration_process_id)
					  AND (NOT EXISTS(SELECT 1 FROM bms.calibration_process WHERE id=NEW.fact_calibration_process_id
					   AND calibration_event_id=owner_event AND calibration_stage_id=owner_stage)
					   OR (owner_process IS NOT NULL AND NEW.fact_calibration_process_id<>owner_process)) THEN
					  RAISE EXCEPTION 'Calibration audit process fact owner mismatch' USING ERRCODE='23514';
					 END IF;
					 IF NEW.fact_previous_current_stage_id IS NOT NULL
					  AND EXISTS(SELECT 1 FROM bms.calibration_stage WHERE id=NEW.fact_previous_current_stage_id)
					  AND NOT EXISTS(SELECT 1 FROM bms.calibration_stage WHERE id=NEW.fact_previous_current_stage_id
					   AND calibration_event_id=owner_event) THEN
					  RAISE EXCEPTION 'Calibration audit previous stage owner mismatch' USING ERRCODE='23514';
					 END IF;
					 RETURN NEW;
					END $$
					""");
			statement.execute("DROP TRIGGER IF EXISTS calibration_audit_fact_owner ON bms.calibration_audit_fact");
			statement.execute("""
					CREATE TRIGGER calibration_audit_fact_owner BEFORE INSERT OR UPDATE ON bms.calibration_audit_fact
					FOR EACH ROW EXECUTE FUNCTION bms.guard_calibration_audit_fact_owner()
					""");
			statement.execute("""
					CREATE TABLE IF NOT EXISTS bms.calibration_audit_acknowledgement (
					transition_id BIGINT NOT NULL REFERENCES bms.calibration_audit_fact(transition_id) ON DELETE CASCADE,
					ordinal INTEGER NOT NULL CHECK(ordinal>=0), evidence_type TEXT NOT NULL,
					PRIMARY KEY(transition_id,ordinal))
					""");
			// This mapping is migration state only and is removed with the old parent table.
			statement.execute("""
					CREATE TABLE IF NOT EXISTS bms.calibration_audit_migration (
					process_transition_id BIGINT PRIMARY KEY,
					transition_id BIGINT NOT NULL UNIQUE REFERENCES bms.calibration_transition(id))
					""");
			statement.execute("""
					CREATE OR REPLACE FUNCTION bms.calibration_sample_evidence(BIGINT) RETURNS JSONB
					LANGUAGE plpgsql STABLE AS $$
					DECLARE payload JSONB;
					BEGIN
					 IF to_regclass('bms.calibration_evidence_sample') IS NOT NULL THEN
					  EXECUTE 'SELECT to_jsonb(s)||jsonb_build_object(''cells'',COALESCE((SELECT jsonb_agg(to_jsonb(c) ORDER BY cell_index)
					   FROM bms.calibration_evidence_cell c WHERE c.calibration_sample_id=s.id),''[]''::jsonb))
					   FROM bms.calibration_evidence_sample s WHERE s.id=$1' INTO payload USING $1;
					 ELSE
					  EXECUTE 'SELECT to_jsonb(s)||jsonb_build_object(''cells'',COALESCE((SELECT jsonb_agg(to_jsonb(c) ORDER BY cell_index)
					   FROM bms.calibration_cell_sample c WHERE c.calibration_sample_id=s.id),''[]''::jsonb))
					   FROM bms.calibration_sample s WHERE s.id=$1' INTO payload USING $1;
					 END IF;
					 RETURN payload;
					END $$
					""");
			statement.execute(CalibrationAuditFactsRepository.readFunctionSql());
		}
	}

	/** Must run after canonical sample projections are available, before legacy columns are dropped. */
	public static void backfill(Connection connection) throws SQLException {
		requireTransaction(connection);
		if (hasColumn(connection, "calibration_transition", "evidence")) {
			var pending = new ArrayList<LegacyFact>();
			try (var query = connection.createStatement(); var rows = query.executeQuery("""
					SELECT id,evidence::text FROM bms.calibration_transition t
					WHERE NOT EXISTS(SELECT 1 FROM bms.calibration_audit_fact f WHERE f.transition_id=t.id) ORDER BY id
					""")) {
				while (rows.next()) {
					pending.add(new LegacyFact(rows.getLong(1), JsonParser.parseString(rows.getString(2))));
				}
			}
			for (var row : pending) {
				CalibrationAuditFactsRepository.saveFacts(connection, row.id(), row.evidence());
			}
		}
		if (hasColumn(connection, "calibration_process_transition", "id")) {
			var pending = new ArrayList<LegacyProcess>();
			try (var query = connection.createStatement(); var rows = query.executeQuery("""
					SELECT id,calibration_event_id,calibration_stage_id,calibration_process_id,from_state,to_state,
					action,reason,actor_id,actor_name,resulting_event_version,occurred_at,evidence::text
					FROM bms.calibration_process_transition t WHERE NOT EXISTS
					(SELECT 1 FROM bms.calibration_audit_migration m WHERE m.process_transition_id=t.id)
					ORDER BY occurred_at,id
					""")) {
				while (rows.next()) {
					var evidence = rows.getString(13) == null ? new JsonObject() : JsonParser.parseString(rows.getString(13));
					Integer attempt = null;
					if (evidence.isJsonObject() && evidence.getAsJsonObject().has("attemptNumber")
							&& !evidence.getAsJsonObject().get("attemptNumber").isJsonNull()) {
						attempt = evidence.getAsJsonObject().get("attemptNumber").getAsBigDecimal().intValueExact();
					}
					pending.add(new LegacyProcess(rows.getLong(1), rows.getLong(2), rows.getLong(3), rows.getLong(4),
							attempt, rows.getString(5), rows.getString(6), rows.getString(7), rows.getString(8),
							rows.getObject(9, UUID.class), rows.getString(10), rows.getLong(11),
							rows.getTimestamp(12).toInstant(), evidence));
				}
			}
			for (var row : pending) {
				long id = CalibrationAuditFactsRepository.append(connection, row.eventId(), row.stageId(), row.processId(),
						row.attempt(), row.fromState(), row.toState(), row.action(), row.reason(), row.actorId(),
						row.actorName(), row.version(), 0, row.occurredAt(), row.evidence());
				try (var insert = connection.prepareStatement("INSERT INTO bms.calibration_audit_migration VALUES (?,?)")) {
					insert.setLong(1, row.id());
					insert.setLong(2, id);
					insert.executeUpdate();
				}
			}
		}
	}

	/** Global migration coordinator calls this only after every consumer uses the typed stream. */
	public static void contract(Connection connection) throws SQLException {
		requireTransaction(connection);
		try (var statement = connection.createStatement()) {
			try (var rows = statement.executeQuery("""
					SELECT count(*) FROM bms.calibration_transition t WHERE NOT EXISTS
					(SELECT 1 FROM bms.calibration_audit_fact f WHERE f.transition_id=t.id)
					""")) {
				rows.next();
				if (rows.getLong(1) != 0) {
					throw new SQLException("Unmapped calibration transition prevents contract", "23514");
				}
			}
			if (hasColumn(connection, "calibration_process_transition", "id")) {
				try (var rows = statement.executeQuery("""
						SELECT count(*) FROM bms.calibration_process_transition t WHERE NOT EXISTS
						(SELECT 1 FROM bms.calibration_audit_migration m WHERE m.process_transition_id=t.id)
						""")) {
					rows.next();
					if (rows.getLong(1) != 0) {
						throw new SQLException("Unmapped process audit prevents contract", "23514");
					}
				}
			}
			statement.execute("DROP TABLE IF EXISTS bms.calibration_audit_migration");
			statement.execute("DROP TABLE IF EXISTS bms.calibration_process_transition");
			statement.execute("ALTER TABLE bms.calibration_transition DROP COLUMN IF EXISTS evidence");
			// A parent and its fixed facts are written in one transaction. Enforce the
			// same invariant for direct SQL so a later startup cannot find an unmapped
			// action after the legacy evidence column has already been removed.
			statement.execute("""
					CREATE OR REPLACE FUNCTION bms.require_calibration_audit_fact() RETURNS trigger LANGUAGE plpgsql AS $$
					BEGIN
					 IF EXISTS(SELECT 1 FROM bms.calibration_transition WHERE id=NEW.id)
					  AND NOT EXISTS(SELECT 1 FROM bms.calibration_audit_fact WHERE transition_id=NEW.id) THEN
					  RAISE EXCEPTION 'Calibration action requires typed facts' USING ERRCODE='23514';
					 END IF;
					 RETURN NULL;
					END $$
					""");
			statement.execute("DROP TRIGGER IF EXISTS calibration_audit_fact_required ON bms.calibration_transition");
			statement.execute("""
					CREATE CONSTRAINT TRIGGER calibration_audit_fact_required
					AFTER INSERT ON bms.calibration_transition DEFERRABLE INITIALLY DEFERRED
					FOR EACH ROW EXECUTE FUNCTION bms.require_calibration_audit_fact()
					""");
			// append() writes one fact and its ordered children together before the
			// next action. A transaction-local stamp seals the list at COMMIT without
			// storing a count/trace column. Unlike xmin, the top xid also covers facts
			// inserted in a released savepoint and is safe across xid wraparound.
			statement.execute("""
					CREATE OR REPLACE FUNCTION bms.open_calibration_audit_acknowledgements() RETURNS trigger LANGUAGE plpgsql AS $$
					BEGIN
					 PERFORM set_config('bms.calibration.audit_fact_write',
					  pg_current_xact_id()::text||':'||NEW.transition_id::text,true);
					 RETURN NULL;
					END $$
					""");
			statement.execute("DROP TRIGGER IF EXISTS calibration_audit_acknowledgement_open ON bms.calibration_audit_fact");
			statement.execute("""
					CREATE TRIGGER calibration_audit_acknowledgement_open AFTER INSERT ON bms.calibration_audit_fact
					FOR EACH ROW EXECUTE FUNCTION bms.open_calibration_audit_acknowledgements()
					""");
			statement.execute("""
					CREATE OR REPLACE FUNCTION bms.guard_calibration_audit_acknowledgement_insert() RETURNS trigger LANGUAGE plpgsql AS $$
					BEGIN
					 IF NOT COALESCE(current_setting('bms.calibration.audit_fact_write',true)
					  =pg_current_xact_id()::text||':'||NEW.transition_id::text,false)
					  OR NOT EXISTS(SELECT 1 FROM bms.calibration_audit_fact
					   WHERE transition_id=NEW.transition_id AND acknowledgement_state=2) THEN
					  RAISE EXCEPTION 'Calibration action acknowledgements are immutable' USING ERRCODE='55000';
					 END IF;
					 RETURN NEW;
					END $$
					""");
			statement.execute("DROP TRIGGER IF EXISTS calibration_audit_acknowledgement_insert ON bms.calibration_audit_acknowledgement");
			statement.execute("""
					CREATE TRIGGER calibration_audit_acknowledgement_insert BEFORE INSERT ON bms.calibration_audit_acknowledgement
					FOR EACH ROW EXECUTE FUNCTION bms.guard_calibration_audit_acknowledgement_insert()
					""");
			statement.execute("""
					CREATE OR REPLACE FUNCTION bms.reject_calibration_fact_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
					BEGIN RAISE EXCEPTION 'Calibration action facts are immutable' USING ERRCODE='55000'; END $$
					""");
			for (var table : List.of("calibration_audit_fact", "calibration_audit_acknowledgement")) {
				statement.execute("DROP TRIGGER IF EXISTS calibration_fact_immutable ON bms." + table);
				statement.execute("CREATE TRIGGER calibration_fact_immutable BEFORE UPDATE OR DELETE ON bms." + table
						+ " FOR EACH ROW EXECUTE FUNCTION bms.reject_calibration_fact_mutation()");
			}
		}
	}

	private static boolean hasColumn(Connection connection, String table, String column) throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema='bms' AND table_name=? AND column_name=?)
				""")) {
			query.setString(1, table);
			query.setString(2, column);
			try (var rows = query.executeQuery()) {
				rows.next();
				return rows.getBoolean(1);
			}
		}
	}

	private static void requireTransaction(Connection connection) throws SQLException {
		if (connection.getAutoCommit()) {
			throw new SQLException("Calibration audit migration requires caller-owned transaction");
		}
	}

	private record LegacyFact(long id, JsonElement evidence) {
	}

	private record LegacyProcess(long id, long eventId, long stageId, long processId, Integer attempt, String fromState,
			String toState, String action, String reason, UUID actorId, String actorName, long version,
			java.time.Instant occurredAt, JsonElement evidence) {
	}
}
