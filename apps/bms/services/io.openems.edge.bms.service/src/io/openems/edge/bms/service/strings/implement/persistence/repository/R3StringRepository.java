package io.openems.edge.bms.service.strings.implement.persistence.repository;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import io.openems.edge.bms.service.calculation.implement.checkpoint.persistence.R3SocEstimatorCheckpointRepository;
import io.openems.edge.bms.service.monitoring.model.AlarmPolicy;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;
import io.openems.edge.bms.service.strings.contracts.StringRepository;
import io.openems.edge.bms.service.strings.model.BmsStringModels;
import io.openems.edge.bms.service.strings.model.PersistentStringModels.Definition;

/** R3 persistence for string identity, its current settings and the configuration audit. */
public final class R3StringRepository implements StringRepository {

	private static final String CURRENT = """
			SELECT s.id, s.string_key, v.string_index, v.display_name, v.cell_count, v.brand, v.model,
			    v.capacity_ah, v.cutoff_voltage, v.float_voltage, v.boost_voltage, v.rated_resistance_uohm,
			    v.bridge_id, v.start_ta_unit_id, v.soc_checkpoint_policy, v.float_voltage_tolerance_v,
			    v.boost_voltage_tolerance_v, v.nominal_cell_voltage_v, v.rated_voltage_v
			FROM bms.battery_string s JOIN bms.battery_string_config_version v
			    ON (v.string_id, v.id) = (s.id, s.current_config_version_id)
			WHERE s.config_present
			""";

	private final BmsDatabase database;

	public R3StringRepository(BmsDatabase database) {
		this.database = database;
	}

	@Override
	public boolean requiresNominalVoltages() {
		return true;
	}

	@Override
	public List<Definition> list() throws SQLException {
		try (var connection = this.database.getConnection();
				var query = connection.prepareStatement(CURRENT + " ORDER BY v.string_index");
				var rows = query.executeQuery()) {
			var result = new ArrayList<Definition>();
			while (rows.next()) {
				result.add(map(rows));
			}
			return result;
		}
	}

	@Override
	public Optional<Definition> findByIndex(int index) throws SQLException {
		try (var connection = this.database.getConnection();
				var query = connection.prepareStatement(CURRENT + " AND v.string_index = ?")) {
			query.setInt(1, index);
			try (var rows = query.executeQuery()) {
				return rows.next() ? Optional.of(map(rows)) : Optional.empty();
			}
		}
	}

	@Override
	public Long currentConfigVersion(int index) throws SQLException {
		try (var connection = this.database.getConnection()) {
			var state = findState(connection, index, null);
			return state == null || !state.present() ? null : state.versionId();
		}
	}

	@Override
	public Definition synchronize(BmsStringModels.Definition source) throws SQLException {
		return this.synchronize(source, null, null);
	}

	@Override
	public Definition synchronize(BmsStringModels.Definition source, Long expectedVersion, UUID actor)
			throws SQLException {
		try (var connection = this.database.getConnection()) {
			connection.setAutoCommit(false);
			try {
				lockConfiguration(connection);
				var previous = findState(connection, source.stringIndex(), source.id());
				if (previous != null && (!source.id().equals(previous.key())
						|| previous.present() && previous.index() != source.stringIndex())) {
					throw new SQLException("String identity conflicts with the current configuration", "23505");
				}
				if (expectedVersion != null
						&& (previous == null || !previous.present() || !expectedVersion.equals(previous.versionId()))) {
					throw new SQLException("String configuration changed. Reload the form and try again.", "40001");
				}
				var id = previous == null ? createIdentity(connection, source.id()) : previous.id();
				var expected = new Definition(id, source.stringIndex(), source.id(), source.stringName(), source.cellQty(),
						source.cellBrand(), source.cellModel(), source.ratedCapacity(), source.cutoffVoltage(),
						source.floatVoltage(), source.boostVoltage(), source.rNew(), 0, 0, 0, 0, source.bridgeId(),
						source.startTaUnitId(), source.socCheckpointPolicy(), source.floatVoltageToleranceV(),
						source.boostVoltageToleranceV(), source.nominalCellVoltageV(), source.ratedVoltageV());
				if (previous != null && previous.present() && actor == null && expectedVersion == null
						&& expected.equals(readCurrent(connection, id))) {
					connection.commit();
					return expected;
				}
				var action = audit(connection, actor, "SAVE_STRING_CONFIG");
				var version = insertVersion(connection, id, action, previous, source);
				try (var update = connection.prepareStatement("""
						UPDATE bms.battery_string SET config_present=true, current_config_version_id=?,
						    config_epoch=config_epoch+1 WHERE id=?
						""")) {
					update.setLong(1, version);
					update.setObject(2, id);
					update.executeUpdate();
				}
				recordChange(connection, action, id, source.id(), previous, version, true);
				if (previous != null) {
					R3SocEstimatorCheckpointRepository.clearLocked(connection, id);
				}
				var saved = readCurrent(connection, id);
				connection.commit();
				return saved;
			} catch (SQLException | RuntimeException e) {
				connection.rollback();
				throw e;
			}
		}
	}

	@Override
	public void delete(Definition definition) throws SQLException {
		this.delete(definition, null);
	}

	@Override
	public void delete(Definition definition, UUID actor) throws SQLException {
		try (var connection = this.database.getConnection()) {
			connection.setAutoCommit(false);
			try {
				lockConfiguration(connection);
				var previous = findState(connection, definition.stringIndex(), definition.stringKey());
				if (previous != null && previous.present() && previous.id().equals(definition.id())) {
					var action = audit(connection, actor, "DELETE_STRING_CONFIG");
					try (var update = connection.prepareStatement("""
							UPDATE bms.battery_string SET config_present=false, config_epoch=config_epoch+1 WHERE id=?
							""")) {
						update.setObject(1, definition.id());
						update.executeUpdate();
					}
					recordChange(connection, action, definition.id(), previous.key(), previous, previous.versionId(), false);
					R3SocEstimatorCheckpointRepository.clearLocked(connection, definition.id());
				}
				connection.commit();
			} catch (SQLException | RuntimeException e) {
				connection.rollback();
				throw e;
			}
		}
	}

	private static Definition map(ResultSet rows) throws SQLException {
		var cellVoltage = rows.getBigDecimal("nominal_cell_voltage_v");
		return PostgresStringRepository.map(rows, cellVoltage == null ? null : cellVoltage.doubleValue(),
				rows.getObject("rated_voltage_v", Integer.class));
	}

	private static Definition readCurrent(Connection connection, UUID id) throws SQLException {
		try (var query = connection.prepareStatement(CURRENT + " AND s.id = ?")) {
			query.setObject(1, id);
			try (var rows = query.executeQuery()) {
				if (!rows.next()) {
					throw new SQLException("Saved string configuration is missing");
				}
				return map(rows);
			}
		}
	}

	private record State(UUID id, String key, boolean present, int index, Long versionId, long versionNumber) {
	}

	private static void lockConfiguration(Connection connection) throws SQLException {
		try (var lock = connection.prepareStatement("SELECT pg_advisory_xact_lock(7165463149022)")) {
			lock.execute();
		}
	}

	private static State findState(Connection connection, int index, String key) throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT s.id, s.string_key, s.config_present, v.string_index, v.id, v.version_number
				FROM bms.battery_string s LEFT JOIN bms.battery_string_config_version v
				    ON (v.string_id, v.id) = (s.id, s.current_config_version_id)
				WHERE (s.config_present AND v.string_index = ?) OR s.string_key = ?
				""")) {
			query.setInt(1, index);
			query.setString(2, key);
			try (var rows = query.executeQuery()) {
				if (!rows.next()) {
					return null;
				}
				var state = new State(rows.getObject(1, UUID.class), rows.getString(2), rows.getBoolean(3),
						rows.getInt(4), rows.getObject(5, Long.class), rows.getLong(6));
				if (rows.next()) {
					throw new SQLException("String index and key point to different identities", "23505");
				}
				return state;
			}
		}
	}

	private static UUID createIdentity(Connection connection, String key) throws SQLException {
		var id = UUID.randomUUID();
		var thresholds = AlarmPolicy.Thresholds.defaults();
		try (var insert = connection.prepareStatement("""
				INSERT INTO bms.battery_string (id, string_key, alarm_mode, alarm_low_cell_deviation_fraction,
				    alarm_high_cell_deviation_fraction, alarm_battery_voltage_low_v, alarm_battery_voltage_high_v,
				    alarm_resistance_baseline_multiplier, alarm_cell_temperature_above_average_c,
				    alarm_cell_temperature_above_ambient_c, alarm_float_current_baseline_multiplier,
				    alarm_charge_overcurrent_capacity_fraction, alarm_low_soc_pct, alarm_high_ambient_temperature_c,
				    alarm_midpoint_imbalance_v, baseline_selection_epoch, config_epoch, alarm_policy_epoch, config_present)
				VALUES (?, ?, 'DEFAULT', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 0, 0, false)
				""")) {
			insert.setObject(1, id);
			insert.setString(2, key);
			insert.setDouble(3, thresholds.lowCellDeviationFraction());
			insert.setDouble(4, thresholds.highCellDeviationFraction());
			insert.setDouble(5, thresholds.batteryVoltageLowV());
			insert.setDouble(6, thresholds.batteryVoltageHighV());
			insert.setDouble(7, thresholds.resistanceBaselineMultiplier());
			insert.setDouble(8, thresholds.cellTemperatureAboveAverageC());
			insert.setDouble(9, thresholds.cellTemperatureAboveAmbientC());
			insert.setDouble(10, thresholds.floatCurrentBaselineMultiplier());
			insert.setDouble(11, thresholds.chargeOvercurrentCapacityFraction());
			insert.setDouble(12, thresholds.lowSocPct());
			insert.setDouble(13, thresholds.highAmbientTemperatureC());
			insert.setDouble(14, thresholds.midpointImbalanceV());
			insert.executeUpdate();
		}
		return id;
	}

	private static long audit(Connection connection, UUID actor, String command) throws SQLException {
		try (var insert = connection.prepareStatement("""
				INSERT INTO bms.audit_action (recorded_at, actor_kind, actor_account_id, actor_name_at_action,
				    actor_role_at_action, command_code, outcome)
				SELECT now(), 'SYSTEM', NULL, 'BMS', NULL, ?, 'SUCCESS' WHERE CAST(? AS uuid) IS NULL
				UNION ALL
				SELECT now(), 'ACCOUNT', id, display_name, bms_role, ?, 'SUCCESS' FROM bms.account WHERE id=?
				RETURNING id
				""")) {
			insert.setString(1, command);
			insert.setObject(2, actor);
			insert.setString(3, command);
			insert.setObject(4, actor);
			try (var rows = insert.executeQuery()) {
				if (!rows.next()) {
					throw new SQLException("String configuration audit actor does not exist", "23503");
				}
				return rows.getLong(1);
			}
		}
	}

	private static long insertVersion(Connection connection, UUID id, long action, State previous,
			BmsStringModels.Definition source) throws SQLException {
		try (var insert = connection.prepareStatement("""
				INSERT INTO bms.battery_string_config_version (string_id, version_number, created_at, action_id,
				    source_config_epoch, display_name, cell_count, brand, model, capacity_ah, string_index, bridge_id, start_ta_unit_id,
				    soc_checkpoint_policy, cutoff_voltage, float_voltage, boost_voltage, float_voltage_tolerance_v,
				    boost_voltage_tolerance_v, rated_resistance_uohm, nominal_cell_voltage_v, rated_voltage_v)
				SELECT ?, ?, now(), ?, config_epoch+1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?
				FROM bms.battery_string WHERE id=? RETURNING id
				""")) {
			insert.setObject(1, id);
			insert.setLong(2, previous == null ? 1 : previous.versionNumber() + 1);
			insert.setLong(3, action);
			insert.setString(4, source.stringName());
			insert.setInt(5, source.cellQty());
			insert.setString(6, source.cellBrand());
			insert.setString(7, source.cellModel());
			insert.setDouble(8, source.ratedCapacity());
			insert.setInt(9, source.stringIndex());
			insert.setString(10, source.bridgeId());
			insert.setInt(11, source.startTaUnitId());
			insert.setString(12, source.socCheckpointPolicy().name());
			insert.setDouble(13, source.cutoffVoltage());
			insert.setDouble(14, source.floatVoltage());
			insert.setDouble(15, source.boostVoltage());
			insert.setDouble(16, source.floatVoltageToleranceV());
			insert.setDouble(17, source.boostVoltageToleranceV());
			insert.setDouble(18, source.rNew());
			insert.setBigDecimal(19, source.nominalCellVoltageV() == null ? null
					: BigDecimal.valueOf(source.nominalCellVoltageV()));
			insert.setObject(20, source.ratedVoltageV());
			insert.setObject(21, id);
			try (var rows = insert.executeQuery()) {
				rows.next();
				return rows.getLong(1);
			}
		}
	}

	private static void recordChange(Connection connection, long action, UUID id, String key, State previous,
			Long version, boolean present) throws SQLException {
		try (var insert = connection.prepareStatement("""
				INSERT INTO bms.string_change (action_id, string_id, change_kind, observation_state,
				    before_string_key, before_config_present, before_config_version_id,
				    after_string_key, after_config_present, after_config_version_id)
				VALUES (?, ?, 'CONFIG', ?, ?, ?, ?, ?, ?, ?)
				""")) {
			insert.setLong(1, action);
			insert.setObject(2, id);
			insert.setString(3, previous == null ? "ABSENT" : "PRESENT");
			insert.setString(4, previous == null ? null : previous.key());
			insert.setObject(5, previous == null ? null : previous.present());
			insert.setObject(6, previous == null ? null : previous.versionId());
			insert.setString(7, key);
			insert.setBoolean(8, present);
			insert.setObject(9, version);
			insert.executeUpdate();
		}
	}
}
