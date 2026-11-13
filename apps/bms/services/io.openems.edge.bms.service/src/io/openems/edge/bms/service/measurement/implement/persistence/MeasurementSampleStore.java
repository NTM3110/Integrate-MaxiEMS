package io.openems.edge.bms.service.measurement.implement.persistence;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import io.openems.edge.bms.service.measurement.model.CanonicalMeasurement;
import io.openems.edge.bms.service.measurement.model.CanonicalMeasurement.Cell;
import io.openems.edge.bms.service.measurement.model.CanonicalMeasurement.Context;
import io.openems.edge.bms.service.measurement.model.CanonicalMeasurement.Source;
import io.openems.edge.bms.service.measurement.model.CanonicalMeasurement.Values;

/** JDBC canonical observations; callers own the transaction and business binding. */
public final class MeasurementSampleStore {

	static final List<String> HEADER_COLUMNS = List.of("string_id", "source_generation", "source_sequence",
			"measured_at", "configured_cell_count", "current_measured_at_epoch_ms", "current_quality",
			"current_direction", "mapping_version", "quality_code", "current_warning", "string_warning",
			"soc_method", "soh_method", "raw_current_a", "domain_current_a", "stale", "battery_voltage_v",
			"midpoint_voltage_v", "battery_current_a", "battery_power_w", "float_current_a", "min_cell_voltage_v",
			"max_cell_voltage_v", "average_cell_voltage_v", "max_cell_resistance_uohm", "average_cell_resistance_uohm",
			"ambient_temperature_c", "max_cell_temperature_c", "average_cell_temperature_c", "battery_soc_pct",
			"remaining_discharge_hours", "battery_soh_average_pct", "minimum_cell_soh_pct", "min_voltage_cell_index",
			"max_voltage_cell_index", "max_resistance_cell_index", "max_temperature_cell_index",
			"minimum_soh_cell_index", "valid_cell_count", "config_version_id");
	private static final String INSERT = "INSERT INTO bms.measurement_sample (" + String.join(",", HEADER_COLUMNS)
			+ ") VALUES (" + String.join(",", Collections.nCopies(HEADER_COLUMNS.size(), "?")) + ") RETURNING id";

	private static final String INSERT_R3 = "INSERT INTO bms.measurement ("
			+ String.join(",", HEADER_COLUMNS.stream().filter(column -> !"configured_cell_count".equals(column)).toList())
			+ ", used_baseline_run_id, used_baseline_capacity_ah) VALUES ("
			+ String.join(",", Collections.nCopies(HEADER_COLUMNS.size() + 1, "?")) + ") RETURNING id";

	private MeasurementSampleStore() {
	}

	/** Acquire this before any event/stage/process/log-state locks in the same transaction. */
	public static void lockString(Connection connection, UUID stringId) throws SQLException {
		lockString(connection, stringId, false);
	}

	private static void lockString(Connection connection, UUID stringId, boolean r3) throws SQLException {
		requireTransaction(connection);
		try (var statement = connection.prepareStatement(r3
				? "SELECT id FROM bms.battery_string WHERE id=? FOR UPDATE"
				: "SELECT id FROM bms.bms_string WHERE id=? FOR UPDATE")) {
			statement.setObject(1, stringId);
			try (var rows = statement.executeQuery()) {
				if (!rows.next()) {
					throw new SQLException("Measurement string does not exist", "23503");
				}
			}
		}
	}

	/**
	 * Reuse only an entirely equal observation, including all nullable fields and cells.
	 * The returned row must receive a section-14 or calibration binding before commit.
	 */
	public static long findOrInsert(Connection connection, CanonicalMeasurement measurement) throws SQLException {
		return findOrInsert(connection, measurement, null);
	}

	/** The R3 calculation context captured before this observation was queued for persistence. */
	public record R3Context(long sourceConfigEpoch, Long baselineRunId, Double baselineCapacityAh) {
	}

	public static long findOrInsertR3(Connection connection, CanonicalMeasurement measurement, R3Context context)
			throws SQLException {
		if (measurement.context().configVersionId() == null) {
			throw new SQLException("R3 measurement requires the configuration version used by calculation", "23502");
		}
		try (var query = connection.prepareStatement("""
				SELECT cell_count,source_config_epoch FROM bms.battery_string_config_version
				WHERE string_id=? AND id=?
				""")) {
			query.setObject(1, measurement.stringId());
			query.setLong(2, measurement.context().configVersionId());
			try (var row = query.executeQuery()) {
				if (!row.next() || row.getInt(1) != measurement.context().configuredCellCount()
						|| row.getLong(2) != context.sourceConfigEpoch()) {
					throw new SQLException("Measurement does not match its configuration version", "23514");
				}
			}
		}
		return findOrInsert(connection, measurement, context);
	}

	private static long findOrInsert(Connection connection, CanonicalMeasurement measurement, R3Context context)
			throws SQLException {
		var r3 = context != null;
		lockString(connection, measurement.stringId(), r3);
		var candidates = new ArrayList<Long>();
		try (var statement = connection.prepareStatement(r3 ? """
				SELECT id FROM bms.measurement
				WHERE string_id=? AND source_generation=? AND source_sequence=? AND measured_at=?
				AND config_version_id=? AND used_baseline_run_id IS NOT DISTINCT FROM CAST(? AS bigint)
				AND used_baseline_capacity_ah IS NOT DISTINCT FROM CAST(? AS numeric) ORDER BY id
				""" : """
				SELECT id FROM bms.measurement_sample
				WHERE string_id=? AND source_generation=? AND source_sequence=? AND measured_at=? ORDER BY id
				""")) {
			statement.setObject(1, measurement.stringId());
			statement.setObject(2, measurement.source().generation());
			statement.setLong(3, measurement.source().sequence());
			statement.setTimestamp(4, Timestamp.from(measurement.source().measuredAt()));
			if (r3) {
				statement.setLong(5, measurement.context().configVersionId());
				statement.setObject(6, context.baselineRunId());
				statement.setObject(7, context.baselineCapacityAh() == null
						? null : BigDecimal.valueOf(context.baselineCapacityAh()));
			}
			try (var rows = statement.executeQuery()) {
				while (rows.next()) {
					candidates.add(rows.getLong(1));
				}
			}
		}
		for (var id : candidates) {
			if (measurement.equals(load(connection, id, r3))) {
				return id;
			}
		}
		long id;
		try (var statement = connection.prepareStatement(r3 ? INSERT_R3 : INSERT)) {
			var values = new ArrayList<>(headerValues(measurement));
			if (r3) {
				values.remove(HEADER_COLUMNS.indexOf("configured_cell_count"));
				values.add(context.baselineRunId());
				values.add(context.baselineCapacityAh());
			}
			bind(statement, values);
			try (var rows = statement.executeQuery()) {
				if (!rows.next()) {
					throw new SQLException("Measurement insert returned no ID");
				}
				id = rows.getLong(1);
			}
		}
		try (var statement = connection.prepareStatement(r3 ? """
				INSERT INTO bms.measurement_cell
				(measurement_id,cell_index,voltage_v,resistance_uohm,temperature_c,soc_pct,soh_pct,ir,quality_code,
				 availability_warning,measured_at_epoch_ms,soc_method,soh_method) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
				""" : """
				INSERT INTO bms.measurement_cell_sample
				(sample_id,cell_index,voltage_v,resistance_uohm,temperature_c,soc_pct,soh_pct,ir,quality_code,
				 availability_warning,measured_at_epoch_ms,soc_method,soh_method) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
				""")) {
			for (var cell : measurement.cells()) {
				bind(statement, Arrays.asList(id, cell.cellIndex(), cell.voltageV(), cell.resistanceUohm(),
						cell.temperatureC(), cell.socPct(), cell.sohPct(), cell.ir(), cell.qualityCode(),
						cell.availabilityWarning(), cell.measuredAtEpochMs(), cell.socMethod(), cell.sohMethod()));
				statement.addBatch();
			}
			statement.executeBatch();
		}
		return id;
	}

	/** Load header and children in the caller's transaction; null means absent. */
	public static CanonicalMeasurement load(Connection connection, long id) throws SQLException {
		return load(connection, id, false);
	}

	/** Read the canonical measurement and cells stored in the R3 schema. */
	public static CanonicalMeasurement loadR3(Connection connection, long id) throws SQLException {
		return load(connection, id, true);
	}

	private static CanonicalMeasurement load(Connection connection, long id, boolean r3) throws SQLException {
		requireTransaction(connection);
		UUID stringId;
		Source source;
		Context context;
		Values values;
		try (var statement = connection.prepareStatement(r3
				? """
						SELECT m.*,v.cell_count AS configured_cell_count FROM bms.measurement m
						JOIN bms.battery_string_config_version v ON (v.string_id,v.id)=(m.string_id,m.config_version_id)
						WHERE m.id=?
						"""
				: "SELECT * FROM bms.measurement_sample WHERE id=?")) {
			statement.setLong(1, id);
			try (var row = statement.executeQuery()) {
				if (!row.next()) {
					return null;
				}
				stringId = row.getObject("string_id", UUID.class);
				source = new Source(row.getObject("source_generation", UUID.class), row.getLong("source_sequence"),
						row.getTimestamp("measured_at").toInstant());
				context = new Context(row.getInt("configured_cell_count"), longValue(row, "current_measured_at_epoch_ms"),
						row.getString("current_quality"), row.getString("current_direction"), row.getLong("mapping_version"),
						row.getString("quality_code"), row.getString("current_warning"), row.getString("string_warning"),
						row.getString("soc_method"), row.getString("soh_method"), doubleValue(row, "raw_current_a"),
						doubleValue(row, "domain_current_a"), row.getBoolean("stale"), longValue(row, "config_version_id"));
				values = new Values(doubleValue(row, "battery_voltage_v"), doubleValue(row, "midpoint_voltage_v"),
						doubleValue(row, "battery_current_a"), doubleValue(row, "battery_power_w"),
						doubleValue(row, "float_current_a"), doubleValue(row, "min_cell_voltage_v"),
						doubleValue(row, "max_cell_voltage_v"), doubleValue(row, "average_cell_voltage_v"),
						doubleValue(row, "max_cell_resistance_uohm"), doubleValue(row, "average_cell_resistance_uohm"),
						doubleValue(row, "ambient_temperature_c"), doubleValue(row, "max_cell_temperature_c"),
						doubleValue(row, "average_cell_temperature_c"), doubleValue(row, "battery_soc_pct"),
						doubleValue(row, "remaining_discharge_hours"), doubleValue(row, "battery_soh_average_pct"),
						doubleValue(row, "minimum_cell_soh_pct"), integerValue(row, "min_voltage_cell_index"),
						integerValue(row, "max_voltage_cell_index"), integerValue(row, "max_resistance_cell_index"),
						integerValue(row, "max_temperature_cell_index"), integerValue(row, "minimum_soh_cell_index"),
						integerValue(row, "valid_cell_count"));
			}
		}
		var cells = new ArrayList<Cell>();
		try (var statement = connection.prepareStatement(r3
				? "SELECT * FROM bms.measurement_cell WHERE measurement_id=? ORDER BY cell_index"
				: "SELECT * FROM bms.measurement_cell_sample WHERE sample_id=? ORDER BY cell_index")) {
			statement.setLong(1, id);
			try (var row = statement.executeQuery()) {
				while (row.next()) {
					cells.add(new Cell(row.getInt("cell_index"), doubleValue(row, "voltage_v"),
							doubleValue(row, "resistance_uohm"), doubleValue(row, "temperature_c"),
							doubleValue(row, "soc_pct"), doubleValue(row, "soh_pct"), doubleValue(row, "ir"),
							row.getString("quality_code"), row.getString("availability_warning"),
							longValue(row, "measured_at_epoch_ms"), row.getString("soc_method"), row.getString("soh_method")));
				}
			}
		}
		return new CanonicalMeasurement(stringId, source, context, values, cells);
	}

	private static List<Object> headerValues(CanonicalMeasurement measurement) {
		var source = measurement.source();
		var context = measurement.context();
		var values = measurement.values();
		return Arrays.asList(measurement.stringId(), source.generation(), source.sequence(),
				Timestamp.from(source.measuredAt()), context.configuredCellCount(), context.currentMeasuredAt(),
				context.currentQuality(), context.currentDirection(), context.mappingVersion(), context.qualityCode(),
				context.currentWarning(), context.stringWarning(), context.socMethod(), context.sohMethod(),
				context.rawCurrentA(), context.domainCurrentA(), context.stale(), values.batteryVoltageV(),
				values.midpointVoltageV(), values.batteryCurrentA(), values.batteryPowerW(), values.floatCurrentA(),
				values.minCellVoltageV(), values.maxCellVoltageV(), values.averageCellVoltageV(),
				values.maxCellResistanceUohm(), values.averageCellResistanceUohm(), values.ambientTemperatureC(),
				values.maxCellTemperatureC(), values.averageCellTemperatureC(), values.batterySocPct(),
				values.remainingDischargeHours(), values.batterySohAveragePct(), values.minimumCellSohPct(),
				values.minVoltageCellIndex(), values.maxVoltageCellIndex(), values.maxResistanceCellIndex(),
				values.maxTemperatureCellIndex(), values.minimumSohCellIndex(), values.validCellCount(), context.configVersionId());
	}

	private static void bind(PreparedStatement statement, List<Object> values) throws SQLException {
		for (int index = 0; index < values.size(); index++) {
			var value = values.get(index);
			if (value instanceof Double number) {
				statement.setBigDecimal(index + 1, BigDecimal.valueOf(number));
			} else if (value == null) {
				statement.setNull(index + 1, Types.NULL);
			} else {
				statement.setObject(index + 1, value);
			}
		}
	}

	private static Double doubleValue(ResultSet row, String column) throws SQLException {
		var value = row.getBigDecimal(column);
		return value == null ? null : value.doubleValue();
	}

	private static Long longValue(ResultSet row, String column) throws SQLException {
		var value = row.getLong(column);
		return row.wasNull() ? null : value;
	}

	private static Integer integerValue(ResultSet row, String column) throws SQLException {
		var value = row.getInt(column);
		return row.wasNull() ? null : value;
	}

	private static void requireTransaction(Connection connection) throws SQLException {
		if (connection.getAutoCommit()) {
			throw new SQLException("Canonical measurement requires caller-owned transaction");
		}
	}
}
