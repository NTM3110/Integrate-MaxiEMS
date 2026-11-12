package io.openems.edge.bms.service.measurement.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/** Fixed relational schema; no document or metric/value storage. */
public final class MeasurementSchemaMigration {

	private static final List<String> HEADER_NUMBERS = List.of("raw_current_a", "domain_current_a", "battery_voltage_v",
			"midpoint_voltage_v", "battery_current_a", "battery_power_w", "float_current_a", "min_cell_voltage_v",
			"max_cell_voltage_v", "average_cell_voltage_v", "max_cell_resistance_uohm", "average_cell_resistance_uohm",
			"ambient_temperature_c", "max_cell_temperature_c", "average_cell_temperature_c", "battery_soc_pct",
			"remaining_discharge_hours", "battery_soh_average_pct", "minimum_cell_soh_pct");
	private static final List<String> EXTREMA = List.of("min_voltage_cell_index", "max_voltage_cell_index",
			"max_resistance_cell_index", "max_temperature_cell_index", "minimum_soh_cell_index");
	private static final List<String> CELL_NUMBERS = List.of("voltage_v", "resistance_uohm", "temperature_c", "soc_pct",
			"soh_pct", "ir");

	private MeasurementSchemaMigration() {
	}

	/** Run in the central BMS migration transaction, before migrating business bindings. */
	public static void migrate(Connection connection) throws SQLException {
		if (connection.getAutoCommit()) {
			throw new SQLException("Measurement schema requires caller-owned migration transaction");
		}
		var header = new StringBuilder("""
				CREATE TABLE IF NOT EXISTS bms.measurement_sample (
				id BIGSERIAL PRIMARY KEY,
				string_id UUID NOT NULL REFERENCES bms.bms_string(id),
				source_generation UUID NOT NULL, source_sequence BIGINT NOT NULL CHECK(source_sequence>=0),
				measured_at TIMESTAMPTZ NOT NULL,
				configured_cell_count INTEGER NOT NULL CHECK(configured_cell_count>=0),
				current_measured_at_epoch_ms BIGINT, current_quality VARCHAR(32),
				current_direction VARCHAR(16) CHECK(current_direction IN ('POSITIVE','NEGATIVE')),
				mapping_version BIGINT NOT NULL CHECK(mapping_version>=0),
				quality_code VARCHAR(64), current_warning TEXT, string_warning TEXT,
				soc_method VARCHAR(128), soh_method VARCHAR(128), stale BOOLEAN NOT NULL,
				valid_cell_count INTEGER CHECK(valid_cell_count>=0 AND valid_cell_count<=configured_cell_count),
				UNIQUE(id,string_id)
				""");
		for (var column : HEADER_NUMBERS) {
			header.append(',').append(number(column));
		}
		for (var column : EXTREMA) {
			header.append(',').append(column).append(" INTEGER CHECK(").append(column)
					.append(">0 AND ").append(column).append("<=configured_cell_count)");
		}
		header.append(')');
		var cells = new StringBuilder("""
				CREATE TABLE IF NOT EXISTS bms.measurement_cell_sample (
				sample_id BIGINT NOT NULL REFERENCES bms.measurement_sample(id) ON DELETE CASCADE,
				cell_index INTEGER NOT NULL CHECK(cell_index>0),
				quality_code VARCHAR(64), availability_warning TEXT, measured_at_epoch_ms BIGINT,
				soc_method VARCHAR(128), soh_method VARCHAR(128), PRIMARY KEY(sample_id,cell_index)
				""");
		for (var column : CELL_NUMBERS) {
			cells.append(',').append(number(column));
		}
		cells.append(')');
		try (var statement = connection.createStatement()) {
			statement.execute(header.toString());
			statement.execute("ALTER TABLE bms.measurement_sample ADD COLUMN IF NOT EXISTS config_version_id BIGINT");

			statement.execute(cells.toString());
			statement.execute("""
					CREATE INDEX IF NOT EXISTS measurement_sample_source_idx
					ON bms.measurement_sample(string_id,source_generation,source_sequence,measured_at)
					""");
			statement.execute("""
					CREATE INDEX IF NOT EXISTS measurement_sample_time_idx
					ON bms.measurement_sample(string_id,measured_at DESC,id DESC)
					""");
		}
	}

	/**
	 * Install only after section14_record and calibration_sample.measurement_sample_id
	 * exist and backfill has attached every canonical observation to a business owner.
	 */
	public static void installOwnershipGuard(Connection connection) throws SQLException {
		if (connection.getAutoCommit()) {
			throw new SQLException("Measurement binding guard requires caller-owned migration transaction");
		}
		try (var statement = connection.createStatement()) {
			try (var rows = statement.executeQuery("""
					SELECT EXISTS (
					 SELECT 1 FROM bms.measurement_sample m
					 WHERE NOT EXISTS(SELECT 1 FROM bms.section14_record s WHERE s.sample_id=m.id)
					 AND NOT EXISTS(SELECT 1 FROM bms.calibration_sample c WHERE c.measurement_sample_id=m.id))
					""")) {
				rows.next();
				if (rows.getBoolean(1)) {
					throw new SQLException("Unbound canonical measurement prevents migration cutover", "23514");
				}
			}
			statement.execute("""
					CREATE OR REPLACE FUNCTION bms.check_measurement_owner() RETURNS trigger LANGUAGE plpgsql AS $$
					DECLARE sample_key BIGINT;
					BEGIN
					 IF TG_TABLE_NAME='measurement_sample' THEN sample_key := NEW.id;
					 ELSIF TG_TABLE_NAME='section14_record' THEN sample_key := OLD.sample_id;
					 ELSE sample_key := OLD.measurement_sample_id; END IF;
					 IF EXISTS(SELECT 1 FROM bms.measurement_sample WHERE id=sample_key)
					  AND NOT EXISTS(SELECT 1 FROM bms.section14_record WHERE sample_id=sample_key)
					  AND NOT EXISTS(SELECT 1 FROM bms.calibration_sample WHERE measurement_sample_id=sample_key) THEN
					  RAISE EXCEPTION 'Canonical measurement requires selected history or calibration evidence'
					   USING ERRCODE='23514';
					 END IF;
					 RETURN NULL;
					END $$
					""");
			statement.execute("DROP TRIGGER IF EXISTS measurement_owner_check ON bms.measurement_sample");
			statement.execute("""
					CREATE CONSTRAINT TRIGGER measurement_owner_check AFTER INSERT ON bms.measurement_sample
					DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION bms.check_measurement_owner()
					""");
			for (var table : List.of("section14_record", "calibration_sample")) {
				statement.execute("DROP TRIGGER IF EXISTS measurement_owner_check ON bms." + table);
				statement.execute("CREATE CONSTRAINT TRIGGER measurement_owner_check AFTER DELETE OR UPDATE ON bms."
						+ table + " DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION bms.check_measurement_owner()");
			}
			statement.execute("""
					CREATE OR REPLACE FUNCTION bms.prevent_measurement_update() RETURNS trigger LANGUAGE plpgsql AS $$
					BEGIN
					 IF NEW IS NOT DISTINCT FROM OLD THEN RETURN NEW; END IF;
					 RAISE EXCEPTION 'Persisted measurement observations are immutable' USING ERRCODE='23514';
					END $$
					""");
			for (var table : List.of("measurement_sample", "measurement_cell_sample")) {
				statement.execute("DROP TRIGGER IF EXISTS measurement_immutable ON bms." + table);
				statement.execute("CREATE TRIGGER measurement_immutable BEFORE UPDATE ON bms." + table
						+ " FOR EACH ROW EXECUTE FUNCTION bms.prevent_measurement_update()");
			}
			// A real tuple write serializes competing bindings, including REPEATABLE READ.
			// A plain row lock would not refresh that isolation level's stale snapshot.
			statement.execute("""
					CREATE OR REPLACE FUNCTION bms.serialize_measurement_binding() RETURNS trigger LANGUAGE plpgsql AS $$
					DECLARE old_key BIGINT; new_key BIGINT; sample_key BIGINT;
					BEGIN
					 IF TG_TABLE_NAME='section14_record' THEN
					  IF TG_OP<>'INSERT' THEN old_key := OLD.sample_id; END IF;
					  IF TG_OP<>'DELETE' THEN new_key := NEW.sample_id; END IF;
					 ELSE
					  IF TG_OP<>'INSERT' THEN old_key := OLD.measurement_sample_id; END IF;
					  IF TG_OP<>'DELETE' THEN new_key := NEW.measurement_sample_id; END IF;
					 END IF;
					 FOR sample_key IN SELECT DISTINCT k FROM unnest(ARRAY[old_key,new_key]) AS keys(k)
					  WHERE k IS NOT NULL ORDER BY k LOOP
					  UPDATE bms.measurement_sample SET id=id WHERE id=sample_key;
					 END LOOP;
					 IF TG_OP='DELETE' THEN RETURN OLD; ELSE RETURN NEW; END IF;
					END $$
					""");
			for (var table : List.of("section14_record", "calibration_sample")) {
				statement.execute("DROP TRIGGER IF EXISTS measurement_binding_serialized ON bms." + table);
				statement.execute("CREATE TRIGGER measurement_binding_serialized BEFORE INSERT OR UPDATE OR DELETE ON bms."
						+ table + " FOR EACH ROW EXECUTE FUNCTION bms.serialize_measurement_binding()");
			}
			statement.execute("""
					CREATE OR REPLACE FUNCTION bms.protect_measurement_cells() RETURNS trigger LANGUAGE plpgsql AS $$
					DECLARE sample_key BIGINT;
					BEGIN
					 IF TG_OP='INSERT' THEN sample_key := NEW.sample_id; ELSE sample_key := OLD.sample_id; END IF;
					 IF TG_OP='INSERT' AND EXISTS(SELECT 1 FROM bms.measurement_sample
					  WHERE id=sample_key AND NEW.cell_index>configured_cell_count) THEN
					  RAISE EXCEPTION 'Measurement cell exceeds configured cell count' USING ERRCODE='23514';
					 END IF;
					 IF EXISTS(SELECT 1 FROM bms.measurement_sample WHERE id=sample_key)
					  AND (EXISTS(SELECT 1 FROM bms.section14_record WHERE sample_id=sample_key)
					   OR EXISTS(SELECT 1 FROM bms.calibration_sample WHERE measurement_sample_id=sample_key)) THEN
					  RAISE EXCEPTION 'Selected measurement cell evidence is immutable' USING ERRCODE='23514';
					 END IF;
					 IF TG_OP='INSERT' THEN RETURN NEW; ELSE RETURN OLD; END IF;
					END $$
					""");
			statement.execute("DROP TRIGGER IF EXISTS measurement_cells_immutable ON bms.measurement_cell_sample");
			statement.execute("""
					CREATE TRIGGER measurement_cells_immutable BEFORE INSERT OR DELETE ON bms.measurement_cell_sample
					FOR EACH ROW EXECUTE FUNCTION bms.protect_measurement_cells()
					""");
		}
	}

	private static String number(String column) {
		return column + " NUMERIC CHECK(" + column + " NOT IN ('NaN'::NUMERIC,'Infinity'::NUMERIC,'-Infinity'::NUMERIC))";
	}
}
