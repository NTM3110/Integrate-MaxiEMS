package io.openems.edge.bms.service.assets.implement;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Types;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.UUID;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import io.openems.edge.bms.service.reference.implement.persistence.R3ApprovedTestReferenceReader;
import io.openems.edge.bms.service.assets.contracts.AssetManagementService;
import io.openems.edge.bms.service.persistence.implement.AuditChangeEntries;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;

/** One transaction for the site and selected string profile. */
@Component(name = "io.openems.edge.bms.platform.assets.PostgresAssetManagementService", service = AssetManagementService.class)
public class PostgresAssetManagementService implements AssetManagementService {
	private static final String TYPE = "BMS_STRING_PROFILE";
	private static final String[] SITE_FIELDS = { "owner", "operationalTeam", "substation", "coordinates",
			"maxicomSerial" };
	private static final String[] SITE_COLUMNS = { "owner", "operational_team", "substation", "coordinates",
			"maxicom_serial" };
	private static final String[] STRING_FIELDS = { "dcLevel", "batteryBankId", "manufacturer", "technology",
			"normalVoltage", "batchLotNumber", "manufacturingDate", "commissioningDate", "installationDate",
			"responsiblePerson", "sensorMapping", "sensorCalibrationStatus", "currentLimit", "testOcv",
			"testFloatVoltage", "testIr", "testNegativeTerminalTemp", "sohWarningThreshold",
			"sohReplaceThreshold", "replacementDate", "model" };
	private static final String[] NUMERIC_FIELDS = { "normalVoltage", "currentLimit", "testOcv", "testFloatVoltage",
			"testIr", "testNegativeTerminalTemp", "sohWarningThreshold", "sohReplaceThreshold" };
	private static final Set<String> R3_READ_ONLY_FIELDS = Set.of("manufacturer", "normalVoltage", "currentLimit",
			"testOcv", "testFloatVoltage", "testIr", "testNegativeTerminalTemp");
	private static final String[] DATE_FIELDS = { "manufacturingDate", "commissioningDate", "installationDate",
			"replacementDate" };
	private static final String[] STRING_COLUMNS = { "dc_level", "battery_bank_id", "manufacturer", "technology",
			"normal_voltage", "batch_lot_number", "manufacture_date", "commissioning_date",
			"installation_date", "responsible_person", "sensor_mapping", "sensor_calibration_status",
			"current_limit", "test_ocv", "test_float_voltage", "test_ir", "test_negative_terminal_temp",
			"soh_warning_threshold", "replacement_soh_threshold", "replacement_date", "model" };

	@Reference
	private BmsDatabase database;

	@Override
	public JsonObject getSite() throws SQLException {
		try (var connection = this.database.getConnection()) {
			return site(connection, this.database.usesR3Schema());
		}
	}

	@Override
	public JsonObject getString(int stringIndex) throws SQLException {
		try (var connection = this.database.getConnection()) {
			return string(connection, stringIndex, this.database.usesR3Schema());
		}
	}

	@Override
	public JsonObject save(JsonObject siteProfile, Integer stringIndex, JsonObject stringProfile, UUID updatedBy)
			throws SQLException {
		var r3 = this.database.usesR3Schema();
		if (stringIndex != null && stringIndex < 1) throw new IllegalArgumentException("Invalid stringIndex");
		if (stringIndex != null && stringProfile == null) throw new IllegalArgumentException("stringProfile is required");
		if (stringIndex == null && stringProfile != null) throw new IllegalArgumentException("stringIndex is required");
		var site = validate(siteProfile, SITE_FIELDS, Set.of());
		var device = stringIndex == null ? null : validate(stringProfile, STRING_FIELDS,
				r3 ? R3_READ_ONLY_FIELDS : Set.of());
		if (device != null) {
			for (var field : NUMERIC_FIELDS) {
				if (device.has(field)) numeric(device, field);
			}
			for (var field : DATE_FIELDS) date(device, field);
			var warning = numeric(device, "sohWarningThreshold");
			var replacement = numeric(device, "sohReplaceThreshold");
			if (warning != null && (warning < 0 || warning > 100)
					|| replacement != null && (replacement < 0 || replacement > 100)) {
				throw new IllegalArgumentException("SoH thresholds must be between 0 and 100");
			}
		}
		try (var connection = this.database.getConnection()) {
			connection.setAutoCommit(false);
			try {
				if (r3) {
					var result = saveR3(connection, site, stringIndex, device, updatedBy);
					connection.commit();
					return result;
				}
				UUID stringId = stringIndex == null ? null : findStringId(connection, stringIndex, false);
				try (var statement = connection.prepareStatement("""
						INSERT INTO bms.asset_site_profile(id,owner,operational_team,substation,coordinates,maxicom_serial,updated_at,updated_by)
						VALUES (1,?,?,?,?,?,now(),?)
						ON CONFLICT (id) DO UPDATE SET owner=EXCLUDED.owner,
						operational_team=EXCLUDED.operational_team,substation=EXCLUDED.substation,
						coordinates=EXCLUDED.coordinates,maxicom_serial=EXCLUDED.maxicom_serial,
						updated_at=EXCLUDED.updated_at,updated_by=EXCLUDED.updated_by
						""")) {
					for (int i = 0; i < SITE_FIELDS.length; i++) statement.setString(i + 1, nullable(site, SITE_FIELDS[i]));
					statement.setObject(6, updatedBy);
					statement.executeUpdate();
				}
				if (device != null) upsertAsset(connection, stringId, device);
				var result = site(connection, false);
				if (device != null) {
					var saved = string(connection, stringIndex, false);
					result.add("stringProfile", saved.get("profile"));
					result.add("stringId", saved.get("stringId"));
				}
				result.add("siteProfile", result.remove("profile"));
				connection.commit();
				return result;
			} catch (SQLException | RuntimeException e) {
				connection.rollback();
				throw e;
			}
		}
	}

	private static JsonObject saveR3(Connection connection, JsonObject siteProfile, Integer stringIndex,
			JsonObject stringProfile, UUID actor) throws SQLException {
		// The form saves the singleton site and optionally a string profile together.
		Object[] siteBefore;
		try (var query = connection.prepareStatement("SELECT row_epoch," + String.join(",", SITE_COLUMNS)
				+ " FROM bms.site WHERE id=1 FOR UPDATE"); var row = query.executeQuery()) {
			if (!row.next()) throw new SQLException("R3 site is missing");
			siteBefore = rowValues(row, SITE_COLUMNS.length + 1);
		}
		var siteAfter = Arrays.stream(SITE_FIELDS).map(field -> nullable(siteProfile, field)).toArray();
		try (var update = connection.prepareStatement("UPDATE bms.site SET row_epoch=row_epoch+1,"
				+ assignments(SITE_COLUMNS) + " WHERE id=1")) {
			bind(update, 1, siteAfter);
			update.executeUpdate();
		}
		Object[] assetBefore = new Object[STRING_COLUMNS.length + 2];
		Object[] assetAfter = new Object[STRING_COLUMNS.length];
		UUID assetId = null;
		if (stringProfile != null) {
			var stringId = findStringId(connection, stringIndex, true);
			try (var query = connection.prepareStatement("SELECT id,row_epoch," + String.join(",", STRING_COLUMNS)
					+ " FROM bms.asset WHERE string_id=? AND asset_type=? FOR UPDATE")) {
				query.setObject(1, stringId);
				query.setString(2, TYPE);
				try (var row = query.executeQuery()) {
					if (row.next()) assetBefore = rowValues(row, assetBefore.length);
				}
			}
			for (int i = 0; i < STRING_FIELDS.length; i++) {
				var field = STRING_FIELDS[i];
				assetAfter[i] = stringProfile.has(field) ? profileValue(stringProfile, field) : assetBefore[i + 2];
			}
			assetId = (UUID) assetBefore[0];
			if (assetId == null) {
				assetId = UUID.randomUUID();
				try (var insert = connection.prepareStatement("INSERT INTO bms.asset(id,string_id,asset_type,row_epoch,"
						+ String.join(",", STRING_COLUMNS) + ") VALUES (?,?,?,1," + placeholders(STRING_COLUMNS.length)
						+ ")")) {
					insert.setObject(1, assetId);
					insert.setObject(2, stringId);
					insert.setString(3, TYPE);
					bind(insert, 4, assetAfter);
					insert.executeUpdate();
				}
			} else {
				try (var update = connection.prepareStatement("UPDATE bms.asset SET row_epoch=row_epoch+1,"
						+ assignments(STRING_COLUMNS) + " WHERE id=?")) {
					bind(update, 1, assetAfter);
					update.setObject(STRING_COLUMNS.length + 1, assetId);
					update.executeUpdate();
				}
			}
		}
		long actionId;
		try (var action = connection.prepareStatement("""
				INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
				    actor_role_at_action,command_code,outcome)
				SELECT now(),'ACCOUNT',id,display_name,bms_role,'SAVE_ASSET','SUCCESS'
				FROM bms.account WHERE id=? AND enabled RETURNING id
				""")) {
			action.setObject(1, actor);
			try (var row = action.executeQuery()) {
				if (!row.next()) throw new SQLException("Unable to record Asset save actor");
				actionId = row.getLong(1);
			}
		}
		var before = new JsonObject();
		var after = new JsonObject();
		addAuditValues(before, "site.", SITE_COLUMNS, siteBefore, 1);
		addAuditValues(after, "site.", SITE_COLUMNS, siteAfter, 0);
		if (stringProfile != null) {
			addAuditValues(before, "asset.", STRING_COLUMNS, assetBefore, 2);
			addAuditValues(after, "asset.", STRING_COLUMNS, assetAfter, 0);
		}
		try (var audit = connection.prepareStatement("""
				INSERT INTO bms.asset_change (action_id,asset_id,site_observation,asset_observation,
				    expected_site_epoch,expected_asset_epoch,changes)
				VALUES (?,?,?,?,?,?,bms.audit_jsonb_diff(?::jsonb, ?::jsonb))
				""")) {
			audit.setLong(1, actionId);
			audit.setObject(2, assetId);
			audit.setString(3, "KNOWN");
			audit.setString(4, stringProfile == null ? "NOT_READ" : assetBefore[0] == null ? "ABSENT" : "KNOWN");
			audit.setObject(5, siteBefore[0]);
			audit.setObject(6, assetBefore[1]);
			audit.setString(7, before.toString());
			audit.setString(8, after.toString());
			audit.executeUpdate();
		}
		var result = site(connection, true);
		result.add("siteProfile", result.remove("profile"));
		if (stringIndex != null) {
			var asset = string(connection, stringIndex, true);
			result.add("stringProfile", asset.get("profile"));
			result.add("stringId", asset.get("stringId"));
			result.add("configuration", asset.get("configuration"));
		}
		return result;
	}

	private static Object profileValue(JsonObject profile, String field) {
		if (isDate(field)) return date(profile, field);
		var value = nullable(profile, field);
		return value != null && isNumeric(field) ? new BigDecimal(value) : value;
	}

	private static Object[] rowValues(java.sql.ResultSet row, int size) throws SQLException {
		var values = new Object[size];
		for (int i = 0; i < size; i++) values[i] = row.getObject(i + 1);
		return values;
	}

	private static int bind(java.sql.PreparedStatement statement, int index, Object[] values) throws SQLException {
		for (var value : values) statement.setObject(index++, value);
		return index;
	}

	private static String assignments(String[] columns) {
		return Arrays.stream(columns).map(column -> column + "=?").collect(Collectors.joining(","));
	}

	private static void addAuditValues(JsonObject target, String prefix, String[] columns, Object[] values, int offset) {
		for (int index = 0; index < columns.length; index++) {
			var value = values[index + offset];
			var key = prefix + columns[index];
			if (value instanceof Number number) target.addProperty(key, number);
			else target.addProperty(key, value == null ? null : value.toString());
		}
	}

	private static String placeholders(int count) {
		return String.join(",", java.util.Collections.nCopies(count, "?"));
	}

	@Override
	public JsonObject listChanges(Integer stringIndex, int limit) throws SQLException {
		AuditChangeEntries.validateLimit(limit);
		if (!this.database.usesR3Schema()) return AuditChangeEntries.empty();
		try (var connection = this.database.getConnection();
				var query = connection.prepareStatement("""
					SELECT a.id,a.recorded_at,a.actor_name_at_action,visible.changes
					FROM bms.asset_change c JOIN bms.audit_action a ON a.id=c.action_id
					CROSS JOIN LATERAL (
					    SELECT jsonb_object_agg(field.key,field.value) AS changes
					    FROM jsonb_each(c.changes) field
					    WHERE field.key LIKE 'site.%' OR c.asset_id IN (
					        SELECT id FROM bms.asset WHERE string_id=? AND asset_type=?
					    )
					) visible
					WHERE visible.changes IS NOT NULL
					ORDER BY a.recorded_at DESC,a.id DESC LIMIT ?
					""")) {
			query.setObject(1, stringIndex == null ? null : findStringId(connection, stringIndex, true));
			query.setString(2, TYPE);
			query.setInt(3, limit);
			return AuditChangeEntries.read(query);
		}
	}

	@Override
	public JsonObject listSohHistory(int stringIndex, Instant from, Instant to, int limit) throws SQLException {
		if (limit < 1 || limit > 500) throw new IllegalArgumentException("limit must be between 1 and 500");
		if (from != null && to != null && from.isAfter(to)) throw new IllegalArgumentException("from must not exceed to");
		try (var connection = this.database.getConnection()) {
			var r3 = this.database.usesR3Schema();
			var stringId = findStringId(connection, stringIndex, r3);
			var points = new JsonArray();
			try (var statement = connection.prepareStatement("""
					SELECT h.%s,h.measured_at,h.source,%s FROM bms.%s h
					JOIN bms.asset a ON a.id=h.asset_id
					WHERE a.string_id=? AND a.asset_type=?
					AND (CAST(? AS timestamptz) IS NULL OR h.measured_at >= ?)
					AND (CAST(? AS timestamptz) IS NULL OR h.measured_at <= ?)
					ORDER BY h.measured_at DESC,h.id DESC LIMIT ?
					""".formatted(r3 ? "soh_pct" : "soh", r3 ? "h.source_event_id" : "NULL::bigint",
							r3 ? "asset_soh_entry" : "asset_soh_history"))) {
				statement.setObject(1, stringId);
				statement.setString(2, TYPE);
				for (int parameter : new int[] { 3, 4 }) {
					if (from == null) statement.setNull(parameter, Types.TIMESTAMP_WITH_TIMEZONE);
					else statement.setTimestamp(parameter, Timestamp.from(from));
				}
				for (int parameter : new int[] { 5, 6 }) {
					if (to == null) statement.setNull(parameter, Types.TIMESTAMP_WITH_TIMEZONE);
					else statement.setTimestamp(parameter, Timestamp.from(to));
				}
				statement.setInt(7, limit);
				try (var rows = statement.executeQuery()) {
					while (rows.next()) {
						var point = new JsonObject();
						point.addProperty("soh", rows.getBigDecimal(1));
						point.addProperty("measuredAt", rows.getTimestamp(2).toInstant().toString());
						point.addProperty("source", rows.getString(3));
						point.addProperty("sourceEventId", rows.getObject(4, Long.class));
						points.add(point);
					}
				}
			}
			var result = new JsonObject();
			result.add("points", points);
			return result;
		}
	}

	private static JsonObject site(Connection connection, boolean r3) throws SQLException {
		var result = new JsonObject();
		result.add("profile", JsonNull.INSTANCE);
		result.add("updatedAt", JsonNull.INSTANCE);
		try (var statement = connection.prepareStatement(r3 ? """
				SELECT owner,operational_team,substation,coordinates,maxicom_serial,
				    (SELECT max(a.recorded_at) FROM bms.asset_change c JOIN bms.audit_action a ON a.id=c.action_id)
				FROM bms.site WHERE id=1
				""" : """
				SELECT owner,operational_team,substation,coordinates,maxicom_serial,updated_at
				FROM bms.asset_site_profile WHERE id=1
				""")) {
			try (var rows = statement.executeQuery()) {
				if (rows.next()) {
					var profile = new JsonObject();
					for (int i = 0; i < SITE_FIELDS.length; i++) addString(profile, SITE_FIELDS[i], rows.getString(i + 1));
					result.add("profile", profile);
					var timestamp = rows.getTimestamp(6);
					if (timestamp != null) result.addProperty("updatedAt", timestamp.toInstant().toString());
				}
			}
		}
		return result;
	}

	private static JsonObject string(Connection connection, int stringIndex, boolean r3) throws SQLException {
		var stringId = findStringId(connection, stringIndex, r3);
		var result = new JsonObject();
		result.addProperty("stringId", stringId.toString());
		var configuration = r3 ? currentConfiguration(connection, stringId) : null;
		if (r3) result.add("configuration", configuration);
		result.add("reference", r3 ? testReferenceR3(connection, stringId) : testReference(connection, stringId));
		result.add("profile", JsonNull.INSTANCE);
		result.add("updatedAt", JsonNull.INSTANCE);
		var updatedAt = r3 ? """
				(SELECT max(a.recorded_at) FROM bms.asset_change c JOIN bms.audit_action a ON a.id=c.action_id
				    WHERE c.asset_id=asset.id)
				""" : "updated_at";
		var query = "SELECT " + String.join(",", STRING_COLUMNS) + "," + updatedAt
				+ " FROM bms.asset WHERE string_id=? AND asset_type=?";
		try (var statement = connection.prepareStatement(query)) {
			statement.setObject(1, stringId);
			statement.setString(2, TYPE);
			try (var rows = statement.executeQuery()) {
				if (rows.next()) {
					var profile = new JsonObject();
					for (int i = 0; i < STRING_FIELDS.length; i++) {
						var field = STRING_FIELDS[i];
						if (r3 && R3_READ_ONLY_FIELDS.contains(field)) {
							var source = configuration.get(switch (field) {
							case "normalVoltage" -> "ratedVoltageV";
							case "currentLimit" -> "chargeCurrentLimitA";
							default -> field;
							});
							addString(profile, field, source == null || source.isJsonNull() ? null : source.getAsString());
							continue;
						}
						var value = rows.getObject(i + 1);
						if (!r3 && "model".equals(field) && value == null) continue;
						addString(profile, field, value instanceof BigDecimal decimal
								? decimal.toPlainString() : value == null ? null : value.toString());
					}
					result.add("profile", profile);
					var timestamp = rows.getTimestamp(STRING_FIELDS.length + 1);
					if (timestamp != null) result.addProperty("updatedAt", timestamp.toInstant().toString());
				}
			}
		}
		return result;
	}

	private static JsonObject currentConfiguration(Connection connection, UUID stringId) throws SQLException {
		try (var statement = connection.prepareStatement("""
				SELECT v.id,v.brand,v.capacity_ah,v.cell_count,v.float_voltage,v.boost_voltage,
				    v.float_voltage_tolerance_v,v.boost_voltage_tolerance_v,v.nominal_cell_voltage_v,v.rated_voltage_v
				FROM bms.battery_string s JOIN bms.battery_string_config_version v
				    ON v.string_id=s.id AND v.id=s.current_config_version_id
				WHERE s.id=? AND s.config_present
				""")) {
			statement.setObject(1, stringId);
			try (var row = statement.executeQuery()) {
				if (!row.next()) throw new IllegalArgumentException("Battery string does not have a current configuration");
				var configuration = new JsonObject();
				configuration.addProperty("versionId", Long.toString(row.getLong(1)));
				configuration.addProperty("manufacturer", row.getString(2));
				var capacity = row.getBigDecimal(3);
				configuration.addProperty("ratedCapacity", capacity);
				configuration.addProperty("cellQty", row.getObject(4, Integer.class));
				configuration.addProperty("floatVoltage", row.getBigDecimal(5));
				configuration.addProperty("boostVoltage", row.getBigDecimal(6));
				configuration.addProperty("floatVoltageToleranceV", row.getBigDecimal(7));
				configuration.addProperty("boostVoltageToleranceV", row.getBigDecimal(8));
				configuration.addProperty("nominalCellVoltageV", row.getBigDecimal(9));
				configuration.addProperty("ratedVoltageV", row.getObject(10, Integer.class));
				configuration.addProperty("chargeCurrentLimitA",
						capacity == null || capacity.signum() <= 0 ? null : capacity.movePointLeft(1));
				return configuration;
			}
		}
	}

	private static com.google.gson.JsonElement testReference(Connection connection, UUID stringId) throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT e.id,e.event_type,e.baseline_approved_at,voc.battery_voltage_v,
					floated.battery_voltage_v,abs(floated.domain_current_a),floated.average_cell_resistance_uohm,
					floated.average_cell_temperature_c,floated.battery_soc_pct,floated.battery_soh_average_pct
				FROM bms.calibration_event e
				JOIN bms.calibration_report report ON report.calibration_event_id=e.id
				LEFT JOIN LATERAL (
					SELECT m.battery_voltage_v
					FROM bms.calibration_report_stage rs JOIN bms.calibration_stage st ON st.id=rs.stage_id
					JOIN bms.calibration_sample s ON s.calibration_stage_id=st.id
					JOIN bms.calibration_process p ON p.id=s.calibration_process_id AND p.attempt_number=s.process_attempt_number
					JOIN bms.measurement_sample m ON m.id=s.measurement_sample_id
					WHERE rs.report_event_id=e.id AND st.stage_type='BASELINE_CAPTURE'
						AND s.persistence_reason='FINAL_SNAPSHOT' AND s.quality='VALID'
					ORDER BY m.measured_at DESC,s.id DESC LIMIT 1
				) voc ON true
				LEFT JOIN LATERAL (
					SELECT m.battery_voltage_v,m.domain_current_a,m.average_cell_resistance_uohm,
						m.average_cell_temperature_c,m.battery_soc_pct,m.battery_soh_average_pct
					FROM bms.calibration_report_stage rs JOIN bms.calibration_stage st ON st.id=rs.stage_id
					JOIN bms.calibration_sample s ON s.calibration_stage_id=st.id
					JOIN bms.calibration_process p ON p.id=s.calibration_process_id AND p.attempt_number=s.process_attempt_number
					JOIN bms.measurement_sample m ON m.id=s.measurement_sample_id
					WHERE rs.report_event_id=e.id AND st.stage_type='POST_RECHARGE_FLOAT'
						AND s.persistence_reason='FINAL_SNAPSHOT' AND s.quality='VALID'
					ORDER BY m.measured_at DESC,s.id DESC LIMIT 1
				) floated ON true
				WHERE e.string_id=? AND e.status='COMPLETED' AND e.baseline_approved_at IS NOT NULL
					AND e.event_type IN ('INITIAL_BASELINE','SIX_MONTH_INSPECTION')
				ORDER BY e.baseline_approved_at DESC,e.id DESC LIMIT 1
				""")) {
			query.setObject(1, stringId);
			return readReference(query);
		}
	}

	private static com.google.gson.JsonElement readReference(java.sql.PreparedStatement query) throws SQLException {
		try (var row = query.executeQuery()) {
			if (!row.next()) return JsonNull.INSTANCE;
			var result = new JsonObject();
			result.addProperty("eventId", row.getLong(1));
			result.addProperty("eventType", row.getString(2));
			result.addProperty("approvedAt", row.getTimestamp(3).toInstant().toString());
			var keys = List.of("vocV", "floatVoltageV", "floatCurrentA", "averageResistanceUohm",
					"averageCellTemperatureC", "socPct", "sohPct");
			for (int index = 0; index < keys.size(); index++) {
				result.addProperty(keys.get(index), row.getBigDecimal(index + 4));
			}
			return result;
		}
	}

	private static com.google.gson.JsonElement testReferenceR3(Connection connection, UUID stringId) throws SQLException {
		var reference = R3ApprovedTestReferenceReader.read(connection, stringId);
		if (reference == null) {
			return JsonNull.INSTANCE;
		}
		var result = new JsonObject();
		result.addProperty("eventId", reference.identity().calibrationEventId());
		result.addProperty("eventType", reference.identity().eventType());
		result.addProperty("approvedAt", reference.identity().approvedAt().toString());
		result.addProperty("vocV", reference.vocV());
		result.addProperty("floatVoltageV", reference.floatVoltageV());
		result.addProperty("floatCurrentA", reference.floatCurrentA());
		result.addProperty("averageResistanceUohm", reference.averageResistanceUohm());
		result.addProperty("averageCellTemperatureC", reference.averageCellTemperatureC());
		result.addProperty("socPct", reference.socPct());
		result.addProperty("sohPct", reference.sohPct());
		return result;
	}

	private static void addString(JsonObject json, String key, String value) {
		json.addProperty(key, value == null ? "" : value);
	}

	private static UUID findStringId(Connection connection, int stringIndex, boolean r3) throws SQLException {
		if (stringIndex < 1) throw new IllegalArgumentException("Invalid stringIndex");
		try (var statement = connection.prepareStatement(r3 ? "SELECT id FROM bms.battery_string WHERE string_key=? AND config_present"
				: "SELECT id FROM bms.bms_string WHERE string_index=?")) {
			if (r3) statement.setString(1, "str" + stringIndex);
			else statement.setInt(1, stringIndex);
			try (var rows = statement.executeQuery()) {
				if (rows.next()) return (UUID) rows.getObject(1);
			}
		}
		throw new IllegalArgumentException("Battery string does not exist");
	}

	private static void upsertAsset(Connection connection, UUID stringId, JsonObject profile) throws SQLException {
		int fieldCount = profile.has("model") ? STRING_FIELDS.length : STRING_FIELDS.length - 1;
		var writtenColumns = Arrays.copyOf(STRING_COLUMNS, fieldCount);
		var columns = String.join(",", writtenColumns);
		var placeholders = placeholders(fieldCount);
		var changes = new StringBuilder();
		for (var column : writtenColumns) {
			if (!changes.isEmpty()) changes.append(',');
			changes.append(column).append("=EXCLUDED.").append(column);
		}
		var sql = "INSERT INTO bms.asset(id,string_id,asset_type," + columns + ") VALUES (?,?,?," + placeholders
				+ ") ON CONFLICT (string_id) WHERE asset_type='BMS_STRING_PROFILE' AND string_id IS NOT NULL "
				+ "DO UPDATE SET " + changes + ",updated_at=now()";
		try (var statement = connection.prepareStatement(sql)) {
			statement.setObject(1, UUID.randomUUID());
			statement.setObject(2, stringId);
			statement.setString(3, TYPE);
			for (int i = 0; i < fieldCount; i++) {
				var field = STRING_FIELDS[i];
				int parameter = i + 4;
				if (isDate(field)) {
					var value = date(profile, field);
					if (value == null) statement.setNull(parameter, Types.DATE);
					else statement.setDate(parameter, Date.valueOf(value));
				} else if (isNumeric(field)) {
					var value = nullable(profile, field);
					if (value == null) statement.setNull(parameter, Types.NUMERIC);
					else statement.setBigDecimal(parameter, new BigDecimal(value));
				} else statement.setString(parameter, nullable(profile, field));
			}
			statement.executeUpdate();
		}
	}

	private static boolean isDate(String field) {
		for (var value : DATE_FIELDS) if (value.equals(field)) return true;
		return false;
	}

	private static boolean isNumeric(String field) {
		for (var value : NUMERIC_FIELDS) if (value.equals(field)) return true;
		return false;
	}

	private static JsonObject validate(JsonObject input, String[] allowed, Set<String> readOnly) {
		if (input == null) throw new IllegalArgumentException("Profile must be an object");
		var normalized = new JsonObject();
		for (var entry : input.entrySet()) {
			boolean known = false;
			for (var field : allowed) if (field.equals(entry.getKey())) known = true;
			if (!known) throw new IllegalArgumentException("Unknown profile field: " + entry.getKey());
		}
		for (var field : allowed) {
			if (readOnly.contains(field)) continue;
			var value = input.get(field);
			if (value == null && "model".equals(field)) continue;
			if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
				throw new IllegalArgumentException(field + " must be a string");
			var text = value.getAsString().trim();
			int maxLength = "manufacturer".equals(field) || "model".equals(field) ? 160 : 512;
			if (text.length() > maxLength) throw new IllegalArgumentException(field + " is too long");
			normalized.addProperty(field, text);
		}
		return normalized;
	}

	private static String nullable(JsonObject profile, String field) {
		var value = profile.get(field).getAsString();
		return value.isBlank() ? null : value;
	}

	private static Double numeric(JsonObject profile, String field) {
		var value = nullable(profile, field);
		if (value == null) return null;
		try {
			var number = Double.parseDouble(value);
			if (!Double.isFinite(number)) throw new NumberFormatException();
			return number;
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException(field + " must be a finite number");
		}
	}

	private static LocalDate date(JsonObject profile, String field) {
		var value = nullable(profile, field);
		if (value == null) return null;
		try {
			return LocalDate.parse(value);
		} catch (RuntimeException e) {
			throw new IllegalArgumentException(field + " must be an ISO date");
		}
	}
}
