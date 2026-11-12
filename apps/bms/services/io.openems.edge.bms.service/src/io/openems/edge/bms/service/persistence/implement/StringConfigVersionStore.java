package io.openems.edge.bms.service.persistence.implement;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/** Immutable versions of the string settings used by the calculation pipeline. */
public final class StringConfigVersionStore {

	private static final List<String> FIELDS = List.of("string_index", "display_name", "cell_count", "brand", "model",
			"capacity_ah", "bridge_id", "start_ta_unit_id", "cutoff_voltage", "float_voltage", "boost_voltage",
			"rated_resistance_uohm", "soc_checkpoint_policy", "float_voltage_tolerance_v", "boost_voltage_tolerance_v");

	private static final String CAPTURE = """
			WITH current_config AS (
				SELECT s.*, CAST(? AS UUID) AS actor FROM bms.bms_string s WHERE id = ? AND config_present FOR UPDATE
			), new_version AS (
				INSERT INTO bms.battery_string_config_version (string_id, version_number, created_by, previous_version_id, %s)
				SELECT s.id, COALESCE(v.version_number, 0) + 1, s.actor, v.id, %s
				FROM current_config s
				LEFT JOIN bms.battery_string_config_version v ON v.id = s.current_config_version_id
				WHERE v.id IS NULL OR s.actor IS NOT NULL OR ROW(%s) IS DISTINCT FROM ROW(%s)
				RETURNING string_id, id
			)
			UPDATE bms.bms_string s SET current_config_version_id = v.id
			FROM new_version v WHERE s.id = v.string_id
			""".formatted(String.join(", ", FIELDS), qualifiedFields("s"), qualifiedFields("s"), qualifiedFields("v"));

	private StringConfigVersionStore() {
	}

	static void migrate(Connection connection) throws SQLException {
		try (var statement = connection.createStatement()) {
			statement.execute("""
					CREATE TABLE IF NOT EXISTS bms.battery_string_config_version (
						id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
						string_id UUID NOT NULL REFERENCES bms.bms_string(id),
						version_number BIGINT NOT NULL CHECK (version_number > 0),
						created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
						string_index INTEGER,
						display_name VARCHAR(160) NOT NULL,
						cell_count INTEGER NOT NULL,
						brand VARCHAR(160),
						model VARCHAR(160),
						capacity_ah NUMERIC,
						bridge_id VARCHAR(128),
						start_ta_unit_id INTEGER,
						cutoff_voltage NUMERIC,
						float_voltage NUMERIC,
						boost_voltage NUMERIC,
						rated_resistance_uohm NUMERIC,
						soc_checkpoint_policy VARCHAR(32) NOT NULL,
						float_voltage_tolerance_v NUMERIC NOT NULL,
						boost_voltage_tolerance_v NUMERIC NOT NULL,
						UNIQUE (string_id, version_number),
						UNIQUE (string_id, id)
					)
					""");
			statement.execute("""
					ALTER TABLE bms.battery_string_config_version
					ADD COLUMN IF NOT EXISTS created_by UUID,
					ADD COLUMN IF NOT EXISTS previous_version_id BIGINT
					""");
			statement.execute("""
					DO $$ BEGIN
						ALTER TABLE bms.battery_string_config_version ADD CONSTRAINT string_config_previous_owner_fk
						FOREIGN KEY (string_id, previous_version_id)
						REFERENCES bms.battery_string_config_version (string_id, id);
					EXCEPTION WHEN duplicate_object THEN NULL;
					END $$
					""");
			statement.execute("""
					ALTER TABLE bms.bms_string ADD COLUMN IF NOT EXISTS config_present BOOLEAN NOT NULL DEFAULT true
					""");
			statement.execute("""
					ALTER TABLE bms.bms_string ADD COLUMN IF NOT EXISTS current_config_version_id BIGINT
					""");
			statement.execute("""
					DO $$ BEGIN
						ALTER TABLE bms.bms_string ADD CONSTRAINT bms_string_current_config_owner_fk
						FOREIGN KEY (id, current_config_version_id)
						REFERENCES bms.battery_string_config_version (string_id, id);
					EXCEPTION WHEN duplicate_object THEN NULL;
					END $$
					""");
			statement.execute("""
					CREATE OR REPLACE FUNCTION bms.reject_string_config_version_mutation()
					RETURNS trigger LANGUAGE plpgsql AS $$
					BEGIN
						RAISE EXCEPTION 'Battery string configuration versions are immutable' USING ERRCODE = '55000';
					END $$
					""");
			statement.execute("""
					CREATE OR REPLACE TRIGGER battery_string_config_version_immutable
					BEFORE UPDATE OR DELETE ON bms.battery_string_config_version
					FOR EACH ROW EXECUTE FUNCTION bms.reject_string_config_version_mutation()
					""");
		}
	}

	/** Call in the transaction that owns the configuration update. */
	public static void captureCurrent(Connection connection, UUID stringId) throws SQLException {
		captureCurrent(connection, stringId, null);
	}

	public static void captureCurrent(Connection connection, UUID stringId, UUID actor) throws SQLException {
		try (var statement = connection.prepareStatement(CAPTURE)) {
			statement.setObject(1, actor);
			statement.setObject(2, stringId);
			statement.executeUpdate();
		}
	}

	public static Map<String, Object> settingsUsed(Connection connection, UUID stringId, Long configVersionId)
			throws SQLException {
		if (configVersionId == null) return Map.of();
		try (var query = connection.prepareStatement("SELECT " + String.join(", ", FIELDS)
				+ " FROM bms.battery_string_config_version WHERE string_id=? AND id=?")) {
			query.setObject(1, stringId);
			query.setLong(2, configVersionId);
			try (var row = query.executeQuery()) {
				var settings = new LinkedHashMap<String, Object>();
				if (row.next()) {
					for (var field : FIELDS) {
						var value = row.getObject(field);
						if (value != null) settings.put(field, value);
					}
				}
				return settings;
			}
		}
	}

	private static String qualifiedFields(String alias) {
		return FIELDS.stream().map(field -> alias + "." + field).collect(Collectors.joining(", "));
	}
}
