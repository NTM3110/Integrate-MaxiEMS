package io.openems.edge.bms.service.history.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;

import io.openems.edge.bms.service.persistence.implement.BmsDatabase;

/** Removes expired observations selected solely by the regular operating-history cadence. */
public final class OperatingHistoryRetentionStore {

	private static final int BATCH_SIZE = 500;
	private static final String ELIGIBLE = """
			m.measured_at < ?
			AND EXISTS (SELECT 1 FROM bms.section14_record_reason reason
				WHERE reason.record_id=m.id AND reason.reason_code='PERIODIC_30M')
			AND NOT EXISTS (SELECT 1 FROM bms.section14_record_reason reason
				WHERE reason.record_id=m.id AND reason.reason_code<>'PERIODIC_30M')
			AND NOT EXISTS (SELECT 1 FROM bms.calibration_sample evidence WHERE evidence.measurement_sample_id=m.id)
			""";

	private static final String R3_ELIGIBLE = """
			m.measured_at < ?
			AND EXISTS (SELECT 1 FROM bms.measurement_use u JOIN bms.measurement_reason reason ON reason.use_id=u.id
			    WHERE u.measurement_id=m.id AND u.purpose='HISTORY' AND reason.reason_code='PERIODIC_30M')
			AND NOT EXISTS (SELECT 1 FROM bms.measurement_use u JOIN bms.measurement_reason reason ON reason.use_id=u.id
			    WHERE u.measurement_id=m.id AND reason.reason_code<>'PERIODIC_30M')
			AND NOT EXISTS (SELECT 1 FROM bms.measurement_use u
			    WHERE u.measurement_id=m.id AND u.purpose='CALIBRATION')
			""";

	private final BmsDatabase database;

	public OperatingHistoryRetentionStore(BmsDatabase database) {
		this.database = database;
	}

	public long countExpired(Instant cutoff) throws SQLException {
		try (var connection = this.database.getConnection()) {
			var from = isR3(connection) ? "bms.measurement m WHERE " + R3_ELIGIBLE
					: "bms.measurement_sample m WHERE " + ELIGIBLE;
			try (var query = connection.prepareStatement("SELECT count(*) FROM " + from)) {
				query.setTimestamp(1, Timestamp.from(cutoff));
				try (var row = query.executeQuery()) {
					row.next();
					return row.getLong(1);
				}
			}
		}
	}

	private static boolean isR3(Connection connection) throws SQLException {
		try (var query = connection.prepareStatement("SELECT to_regclass('bms.measurement_use') IS NOT NULL");
				var result = query.executeQuery()) {
			result.next();
			return result.getBoolean(1);
		}
	}

	public long deleteExpired(Instant cutoff) throws SQLException {
		long deleted = 0;
		Batch batch;
		do {
			batch = deleteBatch(cutoff);
			deleted += batch.deleted();
		} while (batch.full());
		return deleted;
	}

	private Batch deleteBatch(Instant cutoff) throws SQLException {
		try (var connection = this.database.getConnection()) {
			connection.setAutoCommit(false);
			try {
				if (isR3(connection)) {
					var removed = deleteR3Batch(connection, cutoff);
					connection.commit();
					return removed;
				}
				var ids = new ArrayList<Long>();
				try (var lock = connection.prepareStatement("SELECT m.id FROM bms.measurement_sample m WHERE "
						+ ELIGIBLE + " ORDER BY m.id LIMIT ? FOR UPDATE OF m SKIP LOCKED")) {
					lock.setTimestamp(1, Timestamp.from(cutoff));
					lock.setInt(2, BATCH_SIZE);
					try (var rows = lock.executeQuery()) {
						while (rows.next()) ids.add(rows.getLong(1));
					}
				}
				int deleted = 0;
				if (!ids.isEmpty()) {
					var selected = connection.createArrayOf("bigint", ids.toArray(Long[]::new));
					try (var delete = connection.prepareStatement(
							"DELETE FROM bms.measurement_sample m WHERE " + ELIGIBLE + " AND m.id=ANY(?)")) {
						delete.setTimestamp(1, Timestamp.from(cutoff));
						delete.setArray(2, selected);
						deleted = delete.executeUpdate();
					} finally {
						selected.free();
					}
				}
				connection.commit();
				return new Batch(deleted, ids.size() == BATCH_SIZE);
			} catch (SQLException | RuntimeException error) {
				connection.rollback();
				throw error;
			}
		}
	}
	private static Batch deleteR3Batch(Connection connection, Instant cutoff) throws SQLException {
		var candidates = new ArrayList<Long>();
		try (var query = connection.prepareStatement("SELECT m.id FROM bms.measurement m WHERE " + R3_ELIGIBLE
				+ " ORDER BY m.id LIMIT ?")) {
			query.setTimestamp(1, Timestamp.from(cutoff));
			query.setInt(2, BATCH_SIZE);
			try (var rows = query.executeQuery()) {
				while (rows.next()) {
					candidates.add(rows.getLong(1));
				}
			}
		}
		if (candidates.isEmpty()) {
			return new Batch(0, false);
		}
		var selected = connection.createArrayOf("bigint", candidates.toArray(Long[]::new));
		try {
			// A concurrent selector locks the string before finding or attaching a measurement.
			try (var lock = connection.prepareStatement("""
					SELECT s.id FROM bms.battery_string s
					WHERE EXISTS (SELECT 1 FROM bms.measurement m WHERE m.string_id=s.id AND m.id=ANY(?))
					ORDER BY s.id FOR UPDATE OF s
					""")) {
				lock.setArray(1, selected);
				try (var rows = lock.executeQuery()) {
					while (rows.next()) {
						// Consume all locks before rechecking the candidates.
					}
				}
			}
			var eligible = new ArrayList<Long>();
			try (var recheck = connection.prepareStatement("SELECT m.id FROM bms.measurement m WHERE "
					+ R3_ELIGIBLE + " AND m.id=ANY(?) ORDER BY m.id FOR UPDATE OF m")) {
				recheck.setTimestamp(1, Timestamp.from(cutoff));
				recheck.setArray(2, selected);
				try (var rows = recheck.executeQuery()) {
					while (rows.next()) {
						eligible.add(rows.getLong(1));
					}
				}
			}
			var ids = connection.createArrayOf("bigint", eligible.toArray(Long[]::new));
			try {
				deleteIds(connection, """
						DELETE FROM bms.measurement_reason
						WHERE use_id IN (SELECT id FROM bms.measurement_use WHERE measurement_id=ANY(?))
						""", ids);
				deleteIds(connection, "DELETE FROM bms.measurement_use WHERE measurement_id=ANY(?)", ids);
				deleteIds(connection, "DELETE FROM bms.measurement_cell WHERE measurement_id=ANY(?)", ids);
				var deleted = deleteIds(connection, "DELETE FROM bms.measurement WHERE id=ANY(?)", ids);
				return new Batch(deleted, candidates.size() == BATCH_SIZE);
			} finally {
				ids.free();
			}
		} finally {
			selected.free();
		}
	}

	private record Batch(int deleted, boolean full) {
	}

	private static int deleteIds(Connection connection, String sql, java.sql.Array ids) throws SQLException {
		try (var delete = connection.prepareStatement(sql)) {
			delete.setArray(1, ids);
			return delete.executeUpdate();
		}
	}

}
