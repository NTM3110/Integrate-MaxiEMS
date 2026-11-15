package io.openems.edge.bms.service.history.implement.persistence;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import io.openems.edge.bms.service.history.implement.Section14Selector;
import io.openems.edge.bms.service.history.model.Section14Selection.State;
import io.openems.edge.bms.service.measurement.implement.persistence.MeasurementSampleStore.R3Context;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;

/** Commits the selected history measurement and its scheduling checkpoint together. */
public final class R3HistoryCheckpointStore {

	private final BmsDatabase database;

	public R3HistoryCheckpointStore(BmsDatabase database) {
		this.database = database;
	}

	public void persist(BmsMonitoringSnapshot frame, double deadband, int freshness, Instant now,
			int fastMinutes, int fastLimitMinutes) throws SQLException {
		var calculation = frame.calculationSnapshot();
		if (calculation == null || calculation.configVersionId() == null) {
			return;
		}
		try (var connection = this.database.getConnection()) {
			connection.setAutoCommit(false);
			try {
				var configuration = lockConfiguration(connection, frame.stringKey(), calculation.configVersionId(),
						calculation.configuredCellCount());
				if (configuration != null && configuration.capacityAh() > 0) {
					var previous = readCheckpoint(connection, configuration.id());
					var selection = Section14Selector.select(frame, previous, new Section14Selector.Context(
							configuration.capacityAh(), configuration.floatVoltageV(), deadband, configuration.cellCount(),
							freshness, fastMinutes, fastLimitMinutes), now);
					if (!selection.nextState().equals(previous)) {
						if (!selection.reasons().isEmpty()) {
							var sample = Section14Store.project(configuration.id(), frame, configuration.cellCount(),
									selection.reasons(), selection.dischargeEligible(), false, freshness, now);
							R3HistoryStore.record(connection, sample, new R3Context(configuration.configEpoch(), null, null),
									now, selection.dischargeEligible(), selection.reasons());
						}
						saveCheckpoint(connection, configuration.id(), selection.nextState());
					}
				}
				connection.commit();
			} catch (SQLException | RuntimeException e) {
				connection.rollback();
				throw e;
			}
		}
	}

	private record Configuration(UUID id, int cellCount, double capacityAh, double floatVoltageV, long configEpoch) {
	}

	private static Configuration lockConfiguration(Connection connection, String key, long version, int capturedCellCount)
			throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT s.id, v.cell_count, v.capacity_ah, v.float_voltage, v.source_config_epoch
				FROM bms.battery_string s JOIN bms.battery_string_config_version v ON v.string_id = s.id
				WHERE s.string_key = ? AND s.config_present AND v.id = ? FOR UPDATE OF s
				""")) {
			query.setString(1, key);
			query.setLong(2, version);
			try (var rows = query.executeQuery()) {
				if (!rows.next()) {
					return null;
				}
				var cells = rows.getInt(2);
				if (cells != capturedCellCount) {
					throw new SQLException("History frame cell count does not match its configuration version", "23514");
				}
				return new Configuration(rows.getObject(1, UUID.class), cells, rows.getDouble(3),
						rows.getDouble(4) * cells, rows.getLong(5));
			}
		}
	}

	private static State readCheckpoint(Connection connection, UUID id) throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT history_last_source_generation, history_last_source_sequence, history_last_captured_at,
				    history_next_periodic_due_at, history_next_current_due_at, history_current_episode_number,
				    history_voltage_episode_number, history_current_phase, history_current_above,
				    history_voltage_outside, history_current_excursion_started_at,
				    history_voltage_excursion_started_at, history_next_voltage_due_at
				FROM bms.string_runtime WHERE string_id = ? AND history_initialized FOR UPDATE
				""")) {
			query.setObject(1, id);
			try (var rows = query.executeQuery()) {
				return rows.next()
						? new State(rows.getObject(1, UUID.class), rows.getLong(2), instant(rows, 3), instant(rows, 4),
								instant(rows, 5), rows.getLong(6), rows.getLong(7), rows.getString(8), rows.getBoolean(9),
								rows.getBoolean(10), instant(rows, 11), instant(rows, 12), instant(rows, 13))
						: State.empty();
			}
		}
	}

	private static void saveCheckpoint(Connection connection, UUID id, State state) throws SQLException {
		try (var update = connection.prepareStatement("""
				INSERT INTO bms.string_runtime (string_id, soc_initialized, history_initialized, alarm_initialized,
				    history_last_source_generation, history_last_source_sequence, history_last_captured_at,
				    history_next_periodic_due_at, history_next_current_due_at, history_current_episode_number,
				    history_voltage_episode_number, history_current_phase, history_current_above,
				    history_voltage_outside, history_current_excursion_started_at,
				    history_voltage_excursion_started_at, history_next_voltage_due_at)
				VALUES (?, false, true, false, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
				ON CONFLICT (string_id) DO UPDATE SET history_initialized = true,
				    history_last_source_generation = excluded.history_last_source_generation,
				    history_last_source_sequence = excluded.history_last_source_sequence,
				    history_last_captured_at = excluded.history_last_captured_at,
				    history_next_periodic_due_at = excluded.history_next_periodic_due_at,
				    history_next_current_due_at = excluded.history_next_current_due_at,
				    history_current_episode_number = excluded.history_current_episode_number,
				    history_voltage_episode_number = excluded.history_voltage_episode_number,
				    history_current_phase = excluded.history_current_phase,
				    history_current_above = excluded.history_current_above,
				    history_voltage_outside = excluded.history_voltage_outside,
				    history_current_excursion_started_at = excluded.history_current_excursion_started_at,
				    history_voltage_excursion_started_at = excluded.history_voltage_excursion_started_at,
				    history_next_voltage_due_at = excluded.history_next_voltage_due_at
				""")) {
			update.setObject(1, id);
			update.setObject(2, state.generation());
			update.setLong(3, state.sequence());
			update.setTimestamp(4, timestamp(state.capturedAt()));
			update.setTimestamp(5, timestamp(state.nextPeriodicDueAt()));
			update.setTimestamp(6, timestamp(state.nextCurrentDueAt()));
			update.setLong(7, state.currentEpisode());
			update.setLong(8, state.voltageEpisode());
			update.setString(9, state.currentPhase());
			update.setBoolean(10, state.currentAbove());
			update.setBoolean(11, state.voltageOutside());
			update.setTimestamp(12, timestamp(state.currentExcursionStartedAt()));
			update.setTimestamp(13, timestamp(state.voltageExcursionStartedAt()));
			update.setTimestamp(14, timestamp(state.nextVoltageDueAt()));
			update.executeUpdate();
		}
	}

	private static Instant instant(ResultSet row, int column) throws SQLException {
		var value = row.getTimestamp(column);
		return value == null ? null : value.toInstant();
	}

	private static Timestamp timestamp(Instant value) {
		return value == null ? null : Timestamp.from(value);
	}
}
