package io.openems.edge.bms.service.calculation.implement.checkpoint.persistence;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import io.openems.edge.bms.service.calculation.model.SocEstimatorCheckpoint;
import io.openems.edge.bms.service.calculation.model.SocEstimatorCheckpoint.BaselineSelection;
import io.openems.edge.bms.service.calculation.model.SocEstimatorCheckpoint.CellState;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;

/** Persists only the SoC block of R3's shared string runtime. */
public final class R3SocEstimatorCheckpointRepository {

	private static final String REFERENCE_FIELDS = """
			s.id AS string_id, s.string_key, s.current_config_version_id, s.config_epoch, s.baseline_selection_epoch,
			v.cell_count, e.id AS baseline_event_id, p.id AS baseline_process_id, r.attempt_number, a.recorded_at
			""";

	private static final String REFERENCE_SOURCE = """
			FROM bms.battery_string s
			JOIN bms.battery_string_config_version v ON (v.string_id,v.id)=(s.id,s.current_config_version_id)
				AND v.source_config_epoch=s.config_epoch AND v.soc_checkpoint_policy='PERSIST_DATABASE'
			JOIN bms.calibration_run r ON r.id=s.active_baseline_run_id
				AND r.approved_at IS NOT NULL AND r.result_published_at IS NOT NULL
			JOIN bms.calibration_step p ON p.id=r.step_id AND p.step_type='CONTROLLED_DISCHARGE'
			JOIN bms.calibration_step stage ON stage.id=p.parent_stage_id AND stage.step_type='DISCHARGE'
			JOIN bms.calibration_event e ON e.id=stage.event_id AND e.string_id=s.id
				AND e.event_type='INITIAL_BASELINE' AND e.status='COMPLETED'
			JOIN bms.string_change selection ON selection.string_id=s.id AND selection.change_kind='BASELINE'
				AND selection.after_baseline_run_id=r.id AND selection.after_selection_epoch=s.baseline_selection_epoch
			JOIN bms.audit_action a ON a.id=selection.action_id
			""";

	private final BmsDatabase database;

	R3SocEstimatorCheckpointRepository(BmsDatabase database) {
		this.database = database;
	}

	Map<String, SocEstimatorCheckpoint> loadAll() throws SQLException {
		var checkpoints = new LinkedHashMap<String, SocEstimatorCheckpoint>();
		try (var connection = this.database.getConnection()) {
			connection.setAutoCommit(false);
			connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
			connection.setReadOnly(true);
			try (var query = connection.prepareStatement("SELECT " + REFERENCE_FIELDS + """
					, soc.soc_estimator_schema_version, soc.soc_source_generation, soc.soc_source_sequence,
					    soc.soc_measurement_time
					""" + REFERENCE_SOURCE + """
					JOIN bms.string_runtime soc ON soc.string_id=s.id AND soc.soc_initialized
					    AND soc.soc_baseline_selection_epoch=s.baseline_selection_epoch
					    AND soc.soc_config_epoch=s.config_epoch AND soc.soc_cell_count=v.cell_count
					WHERE s.config_present
					"""); var rows = query.executeQuery()) {
				while (rows.next()) {
					var reference = reference(rows);
					var measuredAt = rows.getTimestamp("soc_measurement_time");
					var generation = rows.getObject("soc_source_generation", UUID.class);
					var sequence = rows.getObject("soc_source_sequence", Long.class);
					if (rows.getInt("soc_estimator_schema_version") != SocEstimatorCheckpoint.CURRENT_SCHEMA_VERSION
							|| measuredAt == null || generation == null || sequence == null || sequence < 0) {
						continue;
					}
					var cells = loadCells(connection, reference.stringId());
					long measurementTimestamp = measuredAt.toInstant().toEpochMilli();
					if (completeCells(cells, reference.cellCount(), measurementTimestamp)) {
						var checkpoint = new SocEstimatorCheckpoint(SocEstimatorCheckpoint.CURRENT_SCHEMA_VERSION,
								rows.getString("string_key"), reference.cellCount(), generation, sequence,
								measurementTimestamp, reference.baseline(), cells, reference.configVersionId());
						checkpoints.put(checkpoint.stringKey(), checkpoint);
					}
				}
			}
			connection.commit();
		}
		return Map.copyOf(checkpoints);
	}

	boolean save(SocEstimatorCheckpoint checkpoint) throws SQLException {
		if (checkpoint.configVersionId() == null || checkpoint.sourceGeneration() == null
				|| checkpoint.sourceSequence() < 0
				|| checkpoint.schemaVersion() != SocEstimatorCheckpoint.CURRENT_SCHEMA_VERSION
				|| !completeCells(checkpoint.cells(), checkpoint.cellCount(), checkpoint.measurementTimestamp())) {
			return false;
		}
		try (var connection = this.database.getConnection()) {
			connection.setAutoCommit(false);
			try {
				var stringId = lockString(connection, checkpoint.stringKey());
				var reference = stringId == null ? null : currentReference(connection, stringId);
				if (reference == null || reference.configVersionId() != checkpoint.configVersionId()
						|| reference.cellCount() != checkpoint.cellCount()
						|| !reference.baseline().equals(checkpoint.baseline())
						|| !writeHeader(connection, reference, checkpoint)) {
					connection.rollback();
					return false;
				}
				deleteCells(connection, stringId);
				writeCells(connection, stringId, checkpoint.cells());
				connection.commit();
				return true;
			} catch (SQLException | RuntimeException error) {
				connection.rollback();
				throw error;
			}
		}
	}

	void delete(String stringKey) throws SQLException {
		try (var connection = this.database.getConnection()) {
			connection.setAutoCommit(false);
			try {
				var stringId = lockString(connection, stringKey);
				if (stringId != null) {
					clearLocked(connection, stringId);
				}
				connection.commit();
			} catch (SQLException | RuntimeException error) {
				connection.rollback();
				throw error;
			}
		}
	}

	/** Clears the SoC block after a configuration or baseline change under the battery string row lock. */
	public static void clearLocked(Connection connection, UUID stringId) throws SQLException {
		try (var update = connection.prepareStatement("""
				UPDATE bms.string_runtime SET soc_initialized=false,soc_estimator_schema_version=NULL,
				    soc_cell_count=NULL,soc_source_generation=NULL,soc_source_sequence=NULL,soc_measurement_time=NULL,
				    soc_written_at=NULL,soc_baseline_selection_epoch=NULL,soc_config_epoch=NULL
				WHERE string_id=? AND soc_initialized
				""")) {
			update.setObject(1, stringId);
			update.executeUpdate();
		}
		deleteCells(connection, stringId);
	}

	private static UUID lockString(Connection connection, String stringKey) throws SQLException {
		try (var query = connection.prepareStatement("SELECT id FROM bms.battery_string WHERE string_key=? FOR UPDATE")) {
			query.setString(1, stringKey);
			try (var rows = query.executeQuery()) {
				return rows.next() ? rows.getObject(1, UUID.class) : null;
			}
		}
	}

	private record Reference(UUID stringId, long configVersionId, long configEpoch, long selectionEpoch,
			int cellCount, BaselineSelection baseline) {
	}

	private static Reference reference(ResultSet row) throws SQLException {
		return new Reference(row.getObject("string_id", UUID.class), row.getLong("current_config_version_id"),
				row.getLong("config_epoch"), row.getLong("baseline_selection_epoch"), row.getInt("cell_count"),
				new BaselineSelection(row.getLong("baseline_event_id"), row.getLong("baseline_process_id"),
						row.getInt("attempt_number"), row.getTimestamp("recorded_at").toInstant(),
						row.getLong("baseline_selection_epoch")));
	}

	private static Reference currentReference(Connection connection, UUID stringId) throws SQLException {
		try (var query = connection.prepareStatement("SELECT " + REFERENCE_FIELDS + REFERENCE_SOURCE
				+ "WHERE s.id=? AND s.config_present")) {
			query.setObject(1, stringId);
			try (var rows = query.executeQuery()) {
				return rows.next() ? reference(rows) : null;
			}
		}
	}

	private static boolean writeHeader(Connection connection, Reference reference, SocEstimatorCheckpoint value)
			throws SQLException {
		try (var statement = connection.prepareStatement("""
				INSERT INTO bms.string_runtime AS rt (string_id,soc_initialized,history_initialized,alarm_initialized,
				    soc_estimator_schema_version,soc_cell_count,soc_source_generation,soc_source_sequence,
				    soc_measurement_time,soc_written_at,soc_baseline_selection_epoch,soc_config_epoch)
				VALUES (?,true,false,false,?,?,?,?,?,now(),?,?)
				ON CONFLICT (string_id) DO UPDATE SET soc_initialized=true,
				    soc_estimator_schema_version=EXCLUDED.soc_estimator_schema_version,
				    soc_cell_count=EXCLUDED.soc_cell_count,soc_source_generation=EXCLUDED.soc_source_generation,
				    soc_source_sequence=EXCLUDED.soc_source_sequence,soc_measurement_time=EXCLUDED.soc_measurement_time,
				    soc_written_at=EXCLUDED.soc_written_at,soc_baseline_selection_epoch=EXCLUDED.soc_baseline_selection_epoch,
				    soc_config_epoch=EXCLUDED.soc_config_epoch
				WHERE NOT rt.soc_initialized
				    OR rt.soc_config_epoch IS DISTINCT FROM EXCLUDED.soc_config_epoch
				    OR rt.soc_baseline_selection_epoch IS DISTINCT FROM EXCLUDED.soc_baseline_selection_epoch
				    OR (rt.soc_source_generation=EXCLUDED.soc_source_generation
				        AND rt.soc_source_sequence<=EXCLUDED.soc_source_sequence
				        AND rt.soc_measurement_time<=EXCLUDED.soc_measurement_time)
				    OR (rt.soc_source_generation<>EXCLUDED.soc_source_generation
				        AND rt.soc_measurement_time<EXCLUDED.soc_measurement_time)
				""")) {
			statement.setObject(1, reference.stringId());
			statement.setInt(2, value.schemaVersion());
			statement.setInt(3, value.cellCount());
			statement.setObject(4, value.sourceGeneration());
			statement.setLong(5, value.sourceSequence());
			statement.setTimestamp(6, Timestamp.from(Instant.ofEpochMilli(value.measurementTimestamp())));
			statement.setLong(7, reference.selectionEpoch());
			statement.setLong(8, reference.configEpoch());
			return statement.executeUpdate() == 1;
		}
	}

	private static Map<Integer, CellState> loadCells(Connection connection, UUID stringId) throws SQLException {
		var cells = new LinkedHashMap<Integer, CellState>();
		try (var query = connection.prepareStatement("""
				SELECT cell_index,soc_pct,current_measured_at FROM bms.string_cell_runtime WHERE string_id=?
				""")) {
			query.setObject(1, stringId);
			try (var rows = query.executeQuery()) {
				while (rows.next()) {
					cells.put(rows.getInt(1), new CellState(rows.getDouble(2), rows.getTimestamp(3).toInstant().toEpochMilli()));
				}
			}
		}
		return cells;
	}

	private static boolean completeCells(Map<Integer, CellState> cells, int count, long timestamp) {
		if (count <= 0 || cells.size() != count || timestamp <= 0) {
			return false;
		}
		for (int index = 1; index <= count; index++) {
			var cell = cells.get(index);
			if (cell == null || !Double.isFinite(cell.socPct()) || cell.socPct() < 0 || cell.socPct() > 100
					|| cell.currentMeasuredAt() == null || cell.currentMeasuredAt() <= 0
					|| cell.currentMeasuredAt() > timestamp) {
				return false;
			}
		}
		return true;
	}

	private static void deleteCells(Connection connection, UUID stringId) throws SQLException {
		try (var statement = connection.prepareStatement("DELETE FROM bms.string_cell_runtime WHERE string_id=?")) {
			statement.setObject(1, stringId);
			statement.executeUpdate();
		}
	}

	private static void writeCells(Connection connection, UUID stringId, Map<Integer, CellState> cells)
			throws SQLException {
		try (var statement = connection.prepareStatement("""
				INSERT INTO bms.string_cell_runtime (string_id,cell_index,soc_pct,current_measured_at) VALUES (?,?,?,?)
				""")) {
			for (var entry : cells.entrySet()) {
				statement.setObject(1, stringId);
				statement.setInt(2, entry.getKey());
				statement.setDouble(3, entry.getValue().socPct());
				statement.setTimestamp(4, Timestamp.from(Instant.ofEpochMilli(entry.getValue().currentMeasuredAt())));
				statement.addBatch();
			}
			statement.executeBatch();
		}
	}
}
