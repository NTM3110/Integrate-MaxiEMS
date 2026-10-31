package io.openems.edge.bms.service.calibration.implement.persistence;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Fixed action facts. JSON is accepted/returned at the boundary, never stored. */
public final class CalibrationAuditFactsRepository {

	private record Field(String name, String column, String type) {
	}

	private record Group(String path, String prefix, List<Field> fields) {
	}

	private static final List<Field> POLICY = List.of(
			field("boostTargetVoltageV", "boost_target_voltage_v", "NUMERIC"),
			field("floatTargetVoltageV", "float_target_voltage_v", "NUMERIC"),
			field("floatVoltageToleranceV", "float_voltage_tolerance_v", "NUMERIC"),
			field("floatCurrentMinA", "float_current_min_a", "NUMERIC"),
			field("floatCurrentMaxA", "float_current_max_a", "NUMERIC"),
			field("floatStableDurationMinutes", "float_stable_duration_minutes", "INTEGER"),
			field("chargeCurrentLimitA", "charge_current_limit_a", "NUMERIC"),
			field("dischargeSamplingIntervalSeconds", "discharge_sampling_interval_seconds", "INTEGER"),
			field("safetyFloorVoltagePerCell", "safety_floor_cell_voltage_v", "NUMERIC"),
			field("maxWrongCurrentDirectionSamples", "max_wrong_direction_samples", "INTEGER"),
			field("vocCurrentDeadbandA", "voc_current_deadband_a", "NUMERIC"),
			field("policyRevision", "policy_revision", "BIGINT"));
	private static final List<Field> PROCESS = List.of(field("processType", "process_type", "TEXT"),
			field("attemptNumber", "attempt_number", "INTEGER"), field("policyRevision", "policy_revision", "BIGINT"));
	private static final List<Field> ROOT = List.of(
			field("processType", "process_type", "TEXT"), field("attemptNumber", "attempt_number", "INTEGER"),
			field("policyRevision", "policy_revision", "BIGINT"), field("stableWindowReset", "stable_window_reset", "BOOLEAN"),
			field("calibrationSampleId", "calibration_sample_id", "BIGINT"),
			field("calibrationProcessId", "calibration_process_id", "BIGINT"),
			field("domainCurrentA", "domain_current_a", "NUMERIC"), field("evidenceType", "evidence_type", "TEXT"),
			field("status", "evidence_status", "TEXT"), field("demoTimeScaleFactor", "demo_time_scale_factor", "INTEGER"),
			field("dischargeSamplingIntervalSeconds", "discharge_sampling_interval_seconds", "INTEGER"),
			field("safetyFloorVoltagePerCell", "safety_floor_cell_voltage_v", "NUMERIC"),
			field("cutoffVoltagePerCell", "cutoff_cell_voltage_v", "NUMERIC"),
			field("maxWrongCurrentDirectionSamples", "max_wrong_direction_samples", "INTEGER"),
			field("floatStableDurationMinutes", "float_stable_duration_minutes", "INTEGER"),
			field("floatVoltageToleranceV", "float_voltage_tolerance_v", "NUMERIC"),
			field("floatCurrentMinA", "float_current_min_a", "NUMERIC"),
			field("floatCurrentMaxA", "float_current_max_a", "NUMERIC"),
			field("previousCurrentStageId", "previous_current_stage_id", "BIGINT"));
	private static final List<Group> GROUPS = List.of(new Group("", "fact_", ROOT),
			new Group("appliedPolicy", "policy_", POLICY),
			new Group("finalMeasurement", "final_", List.of(field("snapshotSequence", "snapshot_sequence", "BIGINT"),
					field("domainCurrentA", "domain_current_a", "NUMERIC"), field("stringVoltageV", "string_voltage_v", "NUMERIC"),
					field("configuredCellCount", "configured_cell_count", "INTEGER"))),
			new Group("startedProcessPolicy", "started_", PROCESS),
			new Group("startedProcessPolicy.appliedPolicy", "started_policy_", POLICY));

	private CalibrationAuditFactsRepository() {
	}

	/** One append-only parent for stage and process actions, within the event lock. */
	public static long append(Connection connection, long eventId, long stageId, Long processId, Integer processAttempt,
			String fromState, String toState, String action, String reason, UUID actorId, String actorName,
			long version, int requestedOrder, Instant occurredAt, JsonElement evidence) throws SQLException {
		if (connection.getAutoCommit()) {
			throw new SQLException("Calibration audit append requires caller-owned transaction", "25000");
		}
		if (processAttempt != null && (processId == null || processAttempt < 0)) {
			throw invalid("process attempt ownership");
		}
		if (processId != null) {
			try (var query = connection.prepareStatement("""
					SELECT 1 FROM bms.calibration_process
					WHERE id=? AND calibration_event_id=? AND calibration_stage_id=?
					""")) {
				query.setLong(1, processId);
				query.setLong(2, eventId);
				query.setLong(3, stageId);
				try (var rows = query.executeQuery()) {
					if (!rows.next()) {
						throw invalid("process ownership");
					}
				}
			}
		}
		try (var insert = connection.prepareStatement("""
				INSERT INTO bms.calibration_transition
				(calibration_event_id,calibration_stage_id,calibration_process_id,process_attempt_number,scope,
				 from_state,to_state,action,reason,actor_id,actor_name,resulting_event_version,transition_order,occurred_at)
				SELECT ?,?,?,?,?,?,?,?,?,?,?,?,GREATEST(?,COALESCE(MAX(transition_order)+1,0)),?
				FROM bms.calibration_transition WHERE calibration_event_id=? AND resulting_event_version=? RETURNING id
				""")) {
			bind(insert, java.util.Arrays.asList(eventId, stageId, processId, processAttempt,
					processId == null ? "STAGE" : "PROCESS", fromState, toState, action, reason, actorId, actorName,
					version, requestedOrder, Timestamp.from(occurredAt == null ? Instant.now() : occurredAt), eventId, version));
			try (var rows = insert.executeQuery()) {
				rows.next();
				long id = rows.getLong(1);
				saveFacts(connection, id, evidence == null ? new JsonObject() : evidence);
				return id;
			}
		}
	}

	/** Map only enumerated action fields; unknown keys or types abort the transaction. */
	public static void saveFacts(Connection connection, long transitionId, JsonElement evidence) throws SQLException {
		if (connection.getAutoCommit()) {
			throw new SQLException("Calibration audit facts require caller-owned transaction");
		}
		var root = evidence == null ? JsonNull.INSTANCE : evidence;
		validate(root);
		verifyBusinessOwners(connection, transitionId, root);
		var columns = new ArrayList<String>(List.of("transition_id", "document_state", "acknowledgement_state",
				"telemetry_state", "telemetry_sample_id"));
		var values = new ArrayList<Object>();
		values.add(transitionId);
		values.add(state(root));
		var acknowledgement = child(root, "acknowledgedEvidence");
		values.add(state(acknowledgement));
		var telemetry = child(root, "telemetry");
		values.add(state(telemetry));
		Long telemetryId = null;
		if (telemetry != null && !telemetry.isJsonNull()) {
			var id = telemetry.getAsJsonObject().get("id");
			if (id == null || id.isJsonNull()) {
				throw invalid("telemetry.id");
			}
			telemetryId = integer(id, "telemetry.id").longValueExact();
			verifyTelemetryOwner(connection, transitionId, telemetryId);
			verifySubset(telemetry, telemetry(connection, telemetryId), "telemetry");
		}
		values.add(telemetryId);
		for (var group : GROUPS) {
			var object = group.path().isEmpty() ? root : child(root, group.path());
			if (!group.path().isEmpty()) {
				columns.add(group.prefix() + "state");
				values.add(state(object));
			}
			for (var field : group.fields()) {
				var value = object != null && object.isJsonObject() ? object.getAsJsonObject().get(field.name()) : null;
				columns.add(group.prefix() + field.column() + "_present");
				values.add(value != null);
				columns.add(group.prefix() + field.column());
				values.add(scalar(value, field.type(), group.path() + "." + field.name()));
			}
		}
		try (var insert = connection.prepareStatement("INSERT INTO bms.calibration_audit_fact ("
				+ String.join(",", columns) + ") VALUES (" + String.join(",", java.util.Collections.nCopies(values.size(), "?")) + ")")) {
			bind(insert, values);
			insert.executeUpdate();
		}
		if (acknowledgement != null && acknowledgement.isJsonArray()) {
			try (var insert = connection.prepareStatement("""
					INSERT INTO bms.calibration_audit_acknowledgement(transition_id,ordinal,evidence_type) VALUES (?,?,?)
					""")) {
				for (int index = 0; index < acknowledgement.getAsJsonArray().size(); index++) {
					insert.setLong(1, transitionId);
					insert.setInt(2, index);
					insert.setString(3, (String) scalar(acknowledgement.getAsJsonArray().get(index), "TEXT", "acknowledgedEvidence"));
					insert.addBatch();
				}
				insert.executeBatch();
			}
		}
	}

	public static JsonElement readFacts(Connection connection, long transitionId) throws SQLException {
		try (var query = connection.prepareStatement("SELECT bms.calibration_transition_evidence(?)")) {
			query.setLong(1, transitionId);
			try (var rows = query.executeQuery()) {
				rows.next();
				return JsonParser.parseString(rows.getString(1));
			}
		}
	}

	/** Build schema from the fixed source contract, not from arbitrary document keys. */
	static String factTableSql() {
		var sql = new StringBuilder("""
				CREATE TABLE IF NOT EXISTS bms.calibration_audit_fact (
				transition_id BIGINT PRIMARY KEY REFERENCES bms.calibration_transition(id) ON DELETE CASCADE,
				document_state SMALLINT NOT NULL CHECK(document_state IN (1,2)),
				acknowledgement_state SMALLINT NOT NULL CHECK(acknowledgement_state BETWEEN 0 AND 2),
				telemetry_state SMALLINT NOT NULL CHECK(telemetry_state BETWEEN 0 AND 2),
				telemetry_sample_id BIGINT REFERENCES bms.calibration_sample(id)
				""");
		for (var group : GROUPS) {
			if (!group.path().isEmpty()) {
				sql.append(',').append(group.prefix()).append("state SMALLINT NOT NULL CHECK(")
						.append(group.prefix()).append("state BETWEEN 0 AND 2)");
			}
			for (var field : group.fields()) {
				var name = group.prefix() + field.column();
				sql.append(',').append(name).append("_present BOOLEAN NOT NULL,").append(name).append(' ').append(field.type());
				if ("NUMERIC".equals(field.type())) {
					sql.append(" CHECK(").append(name).append(" NOT IN ('NaN'::NUMERIC,'Infinity'::NUMERIC,'-Infinity'::NUMERIC))");
				}
			}
		}
		return sql.append(')').toString();
	}

	static String readFunctionSql() {
		var expression = projection(GROUPS.get(0));
		expression += nested("appliedPolicy", "policy_state", projection(GROUPS.get(1)));
		expression += nested("finalMeasurement", "final_state", projection(GROUPS.get(2)));
		expression += nested("startedProcessPolicy", "started_state", projection(GROUPS.get(3))
				+ nested("appliedPolicy", "started_policy_state", projection(GROUPS.get(4))));
		expression += nested("acknowledgedEvidence", "acknowledgement_state", "COALESCE((SELECT jsonb_agg(evidence_type ORDER BY ordinal)"
				+ " FROM bms.calibration_audit_acknowledgement a WHERE a.transition_id=f.transition_id),'[]'::jsonb)");
		expression += nested("telemetry", "telemetry_state", "bms.calibration_sample_evidence(f.telemetry_sample_id)");
		return "CREATE OR REPLACE FUNCTION bms.calibration_transition_evidence(BIGINT) RETURNS JSONB LANGUAGE SQL STABLE AS $$"
				+ " SELECT COALESCE((SELECT CASE WHEN f.document_state=1 THEN 'null'::jsonb ELSE " + expression
				+ " END FROM bms.calibration_audit_fact f WHERE f.transition_id=$1),'{}'::jsonb) $$";
	}

	private static String projection(Group group) {
		return "COALESCE((SELECT jsonb_object_agg(p.name,p.value) FROM (VALUES " + group.fields().stream()
				.map(field -> "('" + field.name() + "',f." + group.prefix() + field.column() + "_present,to_jsonb(f."
						+ group.prefix() + field.column() + "))").collect(Collectors.joining(","))
				+ ") p(name,present,value) WHERE p.present),'{}'::jsonb)";
	}

	private static String nested(String name, String state, String value) {
		return " || CASE f." + state + " WHEN 0 THEN '{}'::jsonb WHEN 1 THEN jsonb_build_object('" + name
				+ "',NULL) ELSE jsonb_build_object('" + name + "'," + value + ") END";
	}

	private static void validate(JsonElement root) throws SQLException {
		if (root.isJsonNull()) {
			return;
		}
		for (var group : GROUPS) {
			var object = group.path().isEmpty() ? root : child(root, group.path());
			if (object == null || object.isJsonNull()) {
				continue;
			}
			if (!object.isJsonObject()) {
				throw invalid(group.path());
			}
			var allowed = new HashSet<String>();
			group.fields().forEach(field -> allowed.add(field.name()));
			if (group.path().isEmpty()) {
				allowed.addAll(Set.of("telemetry", "acknowledgedEvidence", "appliedPolicy", "finalMeasurement", "startedProcessPolicy"));
			} else if ("startedProcessPolicy".equals(group.path())) {
				allowed.add("appliedPolicy");
			}
			for (var key : object.getAsJsonObject().keySet()) {
				if (!allowed.contains(key)) {
					throw invalid(group.path() + "." + key);
				}
			}
		}
		var acknowledgement = child(root, "acknowledgedEvidence");
		if (acknowledgement != null && !acknowledgement.isJsonNull() && !acknowledgement.isJsonArray()) {
			throw invalid("acknowledgedEvidence");
		}
		if (acknowledgement != null && acknowledgement.isJsonArray()) {
			for (var code : acknowledgement.getAsJsonArray()) {
				if (code.isJsonNull()) {
					throw invalid("acknowledgedEvidence[]");
				}
				scalar(code, "TEXT", "acknowledgedEvidence[]");
			}
		}
		var telemetry = child(root, "telemetry");
		if (telemetry != null && !telemetry.isJsonNull() && !telemetry.isJsonObject()) {
			throw invalid("telemetry");
		}
	}

	static void verifySubset(JsonElement expected, JsonElement actual, String path) throws SQLException {
		if (expected == null || expected.isJsonNull()) {
			if (actual != null && !actual.isJsonNull()) {
				throw invalid(path);
			}
			return;
		}
		if (actual == null || actual.isJsonNull()) {
			throw invalid(path);
		}
		if (expected.isJsonObject() && actual.isJsonObject()) {
			for (var entry : expected.getAsJsonObject().entrySet()) {
				if (!actual.getAsJsonObject().has(entry.getKey())) {
					throw invalid(path + "." + entry.getKey());
				}
				verifySubset(entry.getValue(), actual.getAsJsonObject().get(entry.getKey()), path + "." + entry.getKey());
			}
		} else if (expected.isJsonArray() && actual.isJsonArray()) {
			if (expected.getAsJsonArray().size() != actual.getAsJsonArray().size()) {
				throw invalid(path);
			}
			for (int index = 0; index < expected.getAsJsonArray().size(); index++) {
				verifySubset(expected.getAsJsonArray().get(index), actual.getAsJsonArray().get(index), path + "[]");
			}
		} else if (!expected.equals(actual)) {
			throw invalid(path);
		}
	}

	private static void verifyTelemetryOwner(Connection connection, long transition, long sample) throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT 1 FROM bms.calibration_transition t JOIN bms.calibration_sample s
				ON s.calibration_event_id=t.calibration_event_id AND s.calibration_stage_id=t.calibration_stage_id
				WHERE t.id=? AND s.id=?
				""")) {
			query.setLong(1, transition);
			query.setLong(2, sample);
			try (var rows = query.executeQuery()) {
				if (!rows.next()) {
					throw invalid("telemetry ownership");
				}
			}
		}
	}

	private static void verifyBusinessOwners(Connection connection, long transition, JsonElement root) throws SQLException {
		if (!root.isJsonObject()) {
			return;
		}
		for (var field : List.of("calibrationSampleId", "calibrationProcessId", "previousCurrentStageId")) {
			var value = root.getAsJsonObject().get(field);
			if (value == null || value.isJsonNull()) {
				continue;
			}
			long id;
			try {
				id = integer(value, field).longValueExact();
			} catch (ArithmeticException exception) {
				throw invalid(field);
			}
			var table = switch (field) {
			case "calibrationSampleId" -> "calibration_sample";
			case "calibrationProcessId" -> "calibration_process";
			default -> "calibration_stage";
			};
			var stageCondition = "previousCurrentStageId".equals(field) ? "" : " AND owned.calibration_stage_id=t.calibration_stage_id";
			try (var query = connection.prepareStatement("SELECT 1 FROM bms.calibration_transition t JOIN bms." + table
					+ " owned ON owned.calibration_event_id=t.calibration_event_id" + stageCondition + " WHERE t.id=? AND owned.id=?")) {
				query.setLong(1, transition);
				query.setLong(2, id);
				try (var rows = query.executeQuery()) {
					if (!rows.next()) {
						throw invalid(field + " ownership");
					}
				}
			}
		}
	}

	private static JsonElement telemetry(Connection connection, long sample) throws SQLException {
		try (var query = connection.prepareStatement("SELECT bms.calibration_sample_evidence(?)")) {
			query.setLong(1, sample);
			try (var rows = query.executeQuery()) {
				rows.next();
				var value = rows.getString(1);
				return value == null ? JsonNull.INSTANCE : JsonParser.parseString(value);
			}
		}
	}

	private static JsonElement child(JsonElement element, String path) {
		for (var name : path.split("\\.")) {
			if (element == null || !element.isJsonObject()) {
				return null;
			}
			element = element.getAsJsonObject().get(name);
		}
		return element;
	}

	private static int state(JsonElement value) {
		return value == null ? 0 : value.isJsonNull() ? 1 : 2;
	}

	private static Object scalar(JsonElement value, String type, String path) throws SQLException {
		if (value == null || value.isJsonNull()) {
			return null;
		}
		if (!value.isJsonPrimitive()) {
			throw invalid(path);
		}
		var primitive = value.getAsJsonPrimitive();
		try {
			return switch (type) {
			case "TEXT" -> {
				if (!primitive.isString()) throw invalid(path);
				yield primitive.getAsString();
			}
			case "BOOLEAN" -> {
				if (!primitive.isBoolean()) throw invalid(path);
				yield primitive.getAsBoolean();
			}
			case "INTEGER" -> integer(value, path).intValueExact();
			case "BIGINT" -> integer(value, path).longValueExact();
			case "NUMERIC" -> integer(value, path);
			default -> throw invalid(path);
			};
		} catch (ArithmeticException | NumberFormatException exception) {
			throw invalid(path);
		}
	}

	private static BigDecimal integer(JsonElement value, String path) throws SQLException {
		if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
			throw invalid(path);
		}
		try {
			return value.getAsBigDecimal();
		} catch (NumberFormatException exception) {
			throw invalid(path);
		}
	}

	private static Field field(String name, String column, String type) {
		return new Field(name, column, type);
	}

	private static SQLException invalid(String path) {
		return new SQLException("Unmapped, conflicting or invalid calibration audit field: " + path, "23514");
	}

	static void bind(PreparedStatement statement, List<Object> values) throws SQLException {
		for (int index = 0; index < values.size(); index++) {
			if (values.get(index) == null) statement.setNull(index + 1, Types.NULL);
			else statement.setObject(index + 1, values.get(index));
		}
	}
}
