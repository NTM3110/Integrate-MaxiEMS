package io.openems.edge.bms.service.calibration.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** A report owns scalar final facts and business bindings, not a copy of event/measurement documents. */
public final class CalibrationReportRepository {

	private static final Set<String> FIELDS = Set.of("reportSchemaVersion", "calibrationEventId",
			"resultingEventVersion", "eventType", "stringId", "finalStatus", "configuration", "createdBy",
			"createdByName", "startedAt", "missingEvidence", "stages", "latestTelemetryEvidence");
	private static final Set<String> RETIRED = Set.of("auditManifest", "auditManifestSha256",
			"referenceCalibrationEventId", "referenceEventId", "referenceSampleId", "referenceCurveVersionId",
			"referenceContentHash", "referenceHash", "curveVersionId", "contentHash", "reference_event_id",
			"reference_sample_id", "curve_version_id", "reference_hash");

	private CalibrationReportRepository() {
	}

	public static void save(Connection connection, long eventId, JsonObject report, UUID actor) throws SQLException {
		CalibrationListsRepository.requireTransaction(connection);
		var normalized = normalize(report);
		validateAgainstEvent(connection, eventId, normalized, false);
		writeHeader(connection, eventId, normalized, actor, false);
		bindStages(connection, eventId);
	}

	public static JsonObject readJson(Connection connection, long eventId) throws SQLException {
		try (var query = connection.prepareStatement("SELECT bms.calibration_report_json(?)")) {
			query.setLong(1, eventId);
			try (var rows = query.executeQuery()) {
				rows.next();
				var value = rows.getString(1);
				if (value == null) {
					return null;
				}
				var report = retire(JsonParser.parseString(value)).getAsJsonObject();
				if (!report.get("startedAt").isJsonNull()) {
					report.addProperty("startedAt", Instant.parse(report.get("startedAt").getAsString()).toString());
				}
				return report;
			}
		}
	}

	static void backfill(Connection connection, long eventId, JsonObject report, UUID actor) throws SQLException {
		CalibrationListsRepository.requireTransaction(connection);
		var normalized = normalize(report);
		validateAgainstEvent(connection, eventId, normalized, true);
		try (var query = connection.prepareStatement(
				"SELECT resulting_event_version FROM bms.calibration_report WHERE calibration_event_id=?")) {
			query.setLong(1, eventId);
			try (var rows = query.executeQuery()) {
				if (!rows.next()) {
					throw invalid("missing legacy report header");
				}
				if (rows.getObject(1) != null) {
					CalibrationAuditFactsRepository.verifySubset(normalized, readJson(connection, eventId), "report");
					return;
				}
			}
		}
		writeHeader(connection, eventId, normalized, actor, true);
		bindStages(connection, eventId);
	}

	static JsonObject normalize(JsonElement value) throws SQLException {
		if (value == null || !value.isJsonObject()) {
			throw invalid("report object");
		}
		var original = value.getAsJsonObject();
		for (var key : original.keySet()) {
			if (!FIELDS.contains(key) && !RETIRED.contains(key)) {
				throw invalid("unknown report field " + key);
			}
		}
		for (var key : FIELDS) {
			if (!original.has(key)) {
				throw invalid("missing report field " + key);
			}
		}
		var normalized = retire(original).getAsJsonObject();
		if (!normalized.get("configuration").isJsonObject() || !normalized.get("stages").isJsonArray()
				|| !normalized.get("missingEvidence").isJsonArray()) {
			throw invalid("report configuration/stages/missing evidence");
		}
		for (var stage : normalized.getAsJsonArray("stages")) {
			if (!stage.isJsonObject()
					|| !stage.getAsJsonObject().keySet().equals(Set.of("order", "type", "state", "result", "properties"))) {
				throw invalid("report stage fields");
			}
		}
		integer(normalized.get("calibrationEventId"));
		integer(normalized.get("resultingEventVersion"));
		var version = integer(normalized.get("reportSchemaVersion"));
		// Only the complete, enumerated legacy shape is supported. A version-1
		// document with absent fields is not upgraded by inventing defaults.
		if (version != 1 && version != 2) {
			throw invalid("unsupported report schema version");
		}
		return normalized;
	}

	/** Only explicitly retired tracing keys are removed; unknown business data must still compare. */
	static JsonElement retire(JsonElement value) {
		if (value == null || value.isJsonNull()) {
			return JsonNull.INSTANCE;
		}
		if (value.isJsonObject()) {
			var result = new JsonObject();
			for (var entry : value.getAsJsonObject().entrySet()) {
				if (!RETIRED.contains(entry.getKey())) {
					result.add(entry.getKey(), retire(entry.getValue()));
				}
			}
			return result;
		}
		if (value.isJsonArray()) {
			var result = new JsonArray();
			value.getAsJsonArray().forEach(item -> result.add(retire(item)));
			return result;
		}
		return value.deepCopy();
	}

	private static void validateAgainstEvent(Connection connection, long eventId, JsonObject report, boolean closed)
			throws SQLException {
		if (integer(report.get("calibrationEventId")) != eventId) {
			throw invalid("event ownership");
		}
		var version = integer(report.get("resultingEventVersion"));
		var canonical = new JsonObject();
		canonical.addProperty("reportSchemaVersion", integer(report.get("reportSchemaVersion")));
		canonical.addProperty("calibrationEventId", eventId);
		canonical.addProperty("resultingEventVersion", version);
		try (var query = connection.prepareStatement("""
			SELECT event_type,string_id,created_by,created_by_name,started_at,event_version,status,closed_at,
				bms.calibration_configuration_json(id),bms.calibration_event_missing_evidence(id)
			FROM bms.calibration_event WHERE id=? FOR UPDATE
			""")) {
			query.setLong(1, eventId);
			try (var rows = query.executeQuery()) {
				if (!rows.next()) {
					throw invalid("missing event");
				}
				var finalStatus = string(report.get("finalStatus"));
				var eventVersion = rows.getLong(6);
				var isClosed = rows.getTimestamp(8) != null;
				if (closed && (!isClosed || version != eventVersion || !finalStatus.equals(rows.getString(7)))) {
					throw invalid("closed event status/version");
				}
				if (!closed && (isClosed || version != eventVersion + 1 || !"COMPLETED".equals(finalStatus))) {
					throw invalid("pending final event status/version");
				}
				canonical.addProperty("eventType", rows.getString(1));
				canonical.addProperty("stringId", rows.getObject(2, UUID.class).toString());
				canonical.addProperty("createdBy", rows.getObject(3, UUID.class).toString());
				canonical.addProperty("createdByName", rows.getString(4));
				canonical.addProperty("startedAt", rows.getTimestamp(5) == null ? null : rows.getTimestamp(5).toInstant().toString());
				canonical.addProperty("finalStatus", finalStatus);
				canonical.add("configuration", parse(rows.getString(9)));
				canonical.add("missingEvidence", parse(rows.getString(10)));
			}
		}
		var stages = new JsonArray();
		try (var query = connection.prepareStatement("""
			SELECT stage_order,stage_type,state,result,bms.calibration_stage_properties(id)
			FROM bms.calibration_stage WHERE calibration_event_id=? ORDER BY stage_order
			""")) {
			query.setLong(1, eventId);
			try (var rows = query.executeQuery()) {
				while (rows.next()) {
					var stage = new JsonObject();
					stage.addProperty("order", rows.getInt(1));
					stage.addProperty("type", rows.getString(2));
					stage.addProperty("state", rows.getString(3));
					stage.addProperty("result", rows.getString(4));
					stage.add("properties", parse(rows.getString(5)));
					stages.add(stage);
				}
			}
		}
		canonical.add("stages", stages);
		var telemetry = report.get("latestTelemetryEvidence");
		if (telemetry.isJsonNull()) {
			try (var query = connection.prepareStatement("SELECT 1 FROM bms.calibration_sample WHERE calibration_event_id=? LIMIT 1")) {
				query.setLong(1, eventId);
				try (var rows = query.executeQuery()) {
					if (rows.next()) {
						throw invalid("missing latest telemetry binding");
					}
				}
			}
			canonical.add("latestTelemetryEvidence", JsonNull.INSTANCE);
		} else {
			if (!telemetry.isJsonObject()) {
				throw invalid("latest telemetry object");
			}
			long sampleId = integer(telemetry.getAsJsonObject().get("id"));
			try (var query = connection.prepareStatement("""
				SELECT bms.calibration_sample_evidence(id) FROM bms.calibration_sample WHERE id=? AND calibration_event_id=?
				""")) {
				query.setLong(1, sampleId);
				query.setLong(2, eventId);
				try (var rows = query.executeQuery()) {
					if (!rows.next()) {
						throw invalid("telemetry ownership");
					}
					canonical.add("latestTelemetryEvidence", parse(rows.getString(1)));
				}
			}
		}
		CalibrationAuditFactsRepository.verifySubset(report, retire(canonical), "report");
	}

	private static void writeHeader(Connection connection, long eventId, JsonObject report, UUID actor, boolean update)
			throws SQLException {
		var values = "report_schema_version=?,resulting_event_version=?,final_status=?,event_type=?,string_id=?,"
				+ "event_created_by=?,event_created_by_name=?,event_started_at=?,latest_telemetry_sample_id=?";
		var sql = update ? "UPDATE bms.calibration_report SET " + values + " WHERE calibration_event_id=?"
				: "INSERT INTO bms.calibration_report(report_schema_version,resulting_event_version,final_status,event_type,"
						+ "string_id,event_created_by,event_created_by_name,event_started_at,latest_telemetry_sample_id,"
						+ "calibration_event_id,generated_by) VALUES(?,?,?,?,?,?,?,?,?,?,?)";
		try (var statement = connection.prepareStatement(sql)) {
			statement.setInt(1, Math.toIntExact(integer(report.get("reportSchemaVersion"))));
			statement.setLong(2, integer(report.get("resultingEventVersion")));
			statement.setString(3, string(report.get("finalStatus")));
			statement.setString(4, string(report.get("eventType")));
			statement.setObject(5, UUID.fromString(string(report.get("stringId"))));
			statement.setObject(6, UUID.fromString(string(report.get("createdBy"))));
			statement.setString(7, report.get("createdByName").isJsonNull() ? null : string(report.get("createdByName")));
			statement.setTimestamp(8, report.get("startedAt").isJsonNull() ? null
					: Timestamp.from(Instant.parse(string(report.get("startedAt")))));
			var telemetry = report.get("latestTelemetryEvidence");
			if (telemetry.isJsonNull()) {
				statement.setNull(9, Types.BIGINT);
			} else {
				statement.setLong(9, integer(telemetry.getAsJsonObject().get("id")));
			}
			statement.setLong(10, eventId);
			if (!update) {
				statement.setObject(11, actor);
			}
			if (statement.executeUpdate() != 1) {
				throw invalid("report header");
			}
		}
	}

	private static void bindStages(Connection connection, long eventId) throws SQLException {
		try (var insert = connection.prepareStatement("""
			INSERT INTO bms.calibration_report_stage(report_event_id,stage_order,stage_id)
			SELECT calibration_event_id,stage_order,id FROM bms.calibration_stage WHERE calibration_event_id=? ORDER BY stage_order
			""")) {
			insert.setLong(1, eventId);
			insert.executeUpdate();
		}
	}

	static long integer(JsonElement value) throws SQLException {
		try {
			if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
				throw new ArithmeticException();
			}
			return value.getAsBigDecimal().longValueExact();
		} catch (ArithmeticException invalid) {
			throw invalid("integer report field");
		}
	}

	private static String string(JsonElement value) throws SQLException {
		if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
			throw invalid("string report field");
		}
		return value.getAsString();
	}

	private static JsonElement parse(String value) {
		return value == null ? JsonNull.INSTANCE : JsonParser.parseString(value);
	}

	static SQLException invalid(String field) {
		return new SQLException("Calibration report normalization mismatch: " + field, "22023");
	}
}
