package io.openems.edge.bms.service.calculation.implement.checkpoint.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import io.openems.edge.bms.service.persistence.implement.BmsDatabase;
import io.openems.edge.bms.service.calculation.model.SocEstimatorCheckpoint;
import io.openems.edge.bms.service.calculation.model.SocEstimatorCheckpoint.BaselineSelection;

/** Typed parent/children. A baseline lock fences delayed asynchronous writes. */
public final class SocEstimatorCheckpointRepository {
	private final BmsDatabase database;

	public SocEstimatorCheckpointRepository(BmsDatabase database) {
		this.database = database;
	}

	public Map<String, SocEstimatorCheckpoint> loadAll() throws SQLException {
		if (this.database.usesR3Schema()) {
			return new R3SocEstimatorCheckpointRepository(this.database).loadAll();
		}
		var values = new LinkedHashMap<String, SocEstimatorCheckpoint>();
		try (var connection = this.database.getConnection()) {
			connection.setAutoCommit(false);
			connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
			connection.setReadOnly(true);
			try (var statement = connection.prepareStatement("""
				SELECT checkpoint.* FROM bms.soc_estimator_checkpoint checkpoint
				JOIN bms.calibration_active_baseline active ON active.string_id=checkpoint.string_id
					AND active.calibration_event_id=checkpoint.baseline_event_id
					AND active.activated_at=checkpoint.baseline_selected_at
				JOIN bms.calibration_discharge_result curve ON curve.process_id=active.process_id AND curve.attempt_number=active.process_attempt_number
					AND curve.process_id=checkpoint.baseline_process_id
					AND curve.attempt_number=checkpoint.baseline_process_attempt
				"""); var result = statement.executeQuery()) {
				while (result.next()) {
					var cells = new LinkedHashMap<Integer, SocEstimatorCheckpoint.CellState>();
					try (var query = connection.prepareStatement("""
						SELECT cell_index,soc_pct,current_measured_at FROM bms.soc_estimator_cell_checkpoint
						WHERE string_id=? ORDER BY cell_index
						""")) {
						query.setObject(1, result.getObject("string_id"));
						try (var rows = query.executeQuery()) {
							while (rows.next()) cells.put(rows.getInt(1), new SocEstimatorCheckpoint.CellState(
									rows.getDouble(2), rows.getTimestamp(3).toInstant().toEpochMilli()));
						}
					}
					var value = new SocEstimatorCheckpoint(result.getInt("schema_version"),
							result.getString("string_key"), result.getInt("cell_count"),
							result.getObject("source_generation", UUID.class), result.getLong("source_sequence"),
							result.getTimestamp("measurement_time").toInstant().toEpochMilli(),
							new BaselineSelection(result.getLong("baseline_event_id"), result.getLong("baseline_process_id"),
									result.getInt("baseline_process_attempt"), result.getTimestamp("baseline_selected_at").toInstant()), cells);
					values.put(value.stringKey(), value);
				}
			}
			connection.commit();
		}
		return Map.copyOf(values);
	}

	public boolean save(SocEstimatorCheckpoint value) throws SQLException {
		if (this.database.usesR3Schema()) {
			return new R3SocEstimatorCheckpointRepository(this.database).save(value);
		}
		try (var connection = this.database.getConnection()) {
			connection.setAutoCommit(false);
			try {
				UUID stringId;
				// Both baseline publisher and checkpoint writer lock string, then selection.
				try (var query = connection.prepareStatement("SELECT id FROM bms.bms_string WHERE string_key=? FOR UPDATE")) {
					query.setString(1, value.stringKey());
					try (var rows = query.executeQuery()) {
						if (!rows.next()) { connection.rollback(); return false; }
						stringId = rows.getObject(1, UUID.class);
					}
				}
				try (var query = connection.prepareStatement("""
					SELECT active.calibration_event_id,curve.process_id,curve.attempt_number,active.activated_at
					FROM bms.calibration_active_baseline active
					JOIN bms.calibration_discharge_result curve ON curve.process_id=active.process_id AND curve.attempt_number=active.process_attempt_number
					WHERE active.string_id=? FOR UPDATE OF active
					""")) {
					query.setObject(1, stringId);
					try (var rows = query.executeQuery()) {
						if (!rows.next() || !value.baseline().equals(new BaselineSelection(rows.getLong(1), rows.getLong(2),
								rows.getInt(3), rows.getTimestamp(4).toInstant()))) {
							connection.rollback(); return false;
						}
					}
				}
				try (var upsert = connection.prepareStatement("""
					INSERT INTO bms.soc_estimator_checkpoint(string_id,string_key,schema_version,cell_count,
						source_generation,source_sequence,measurement_time,baseline_event_id,baseline_process_id,
						baseline_process_attempt,baseline_selected_at)
					VALUES (?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT (string_id) DO UPDATE SET
						string_key=EXCLUDED.string_key,schema_version=EXCLUDED.schema_version,cell_count=EXCLUDED.cell_count,
						source_generation=EXCLUDED.source_generation,source_sequence=EXCLUDED.source_sequence,
						measurement_time=EXCLUDED.measurement_time,baseline_event_id=EXCLUDED.baseline_event_id,
						baseline_process_id=EXCLUDED.baseline_process_id,baseline_process_attempt=EXCLUDED.baseline_process_attempt,
						baseline_selected_at=EXCLUDED.baseline_selected_at,updated_at=now()
					WHERE EXCLUDED.measurement_time>=soc_estimator_checkpoint.measurement_time
					""")) {
					upsert.setObject(1, stringId); upsert.setString(2, value.stringKey()); upsert.setInt(3, value.schemaVersion());
					upsert.setInt(4, value.cellCount()); upsert.setObject(5, value.sourceGeneration());
					upsert.setLong(6, value.sourceSequence()); upsert.setTimestamp(7, Timestamp.from(Instant.ofEpochMilli(value.measurementTimestamp())));
					upsert.setLong(8, value.baseline().eventId()); upsert.setLong(9, value.baseline().processId());
					upsert.setInt(10, value.baseline().attemptNumber()); upsert.setTimestamp(11, Timestamp.from(value.baseline().selectedAt()));
					if (upsert.executeUpdate()!=1) { connection.rollback(); return false; }
				}
				try (var delete = connection.prepareStatement("DELETE FROM bms.soc_estimator_cell_checkpoint WHERE string_id=?")) {
					delete.setObject(1, stringId); delete.executeUpdate();
				}
				try (var insert = connection.prepareStatement("""
					INSERT INTO bms.soc_estimator_cell_checkpoint(string_id,cell_index,soc_pct,current_measured_at)
					VALUES (?,?,?,?)
					""")) {
					for (var cell : value.cells().entrySet()) {
						insert.setObject(1, stringId); insert.setInt(2, cell.getKey()); insert.setDouble(3, cell.getValue().socPct());
						insert.setTimestamp(4, Timestamp.from(Instant.ofEpochMilli(cell.getValue().currentMeasuredAt()))); insert.addBatch();
					}
					insert.executeBatch();
				}
				connection.commit(); return true;
			} catch (SQLException | RuntimeException error) { connection.rollback(); throw error; }
		}
	}

	public void delete(String stringKey) throws SQLException {
		if (this.database.usesR3Schema()) {
			new R3SocEstimatorCheckpointRepository(this.database).delete(stringKey);
			return;
		}
		try (var connection = this.database.getConnection();
				var statement = connection.prepareStatement("DELETE FROM bms.soc_estimator_checkpoint WHERE string_key=?")) {
			statement.setString(1, stringKey); statement.executeUpdate();
		}
	}
}
