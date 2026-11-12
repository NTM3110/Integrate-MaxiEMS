package io.openems.edge.bms.service.history.implement.persistence;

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

	private final BmsDatabase database;

	public OperatingHistoryRetentionStore(BmsDatabase database) {
		this.database = database;
	}

	public long countExpired(Instant cutoff) throws SQLException {
		try (var connection = this.database.getConnection();
				var query = connection.prepareStatement("SELECT count(*) FROM bms.measurement_sample m WHERE " + ELIGIBLE)) {
			query.setTimestamp(1, Timestamp.from(cutoff));
			try (var row = query.executeQuery()) {
				row.next();
				return row.getLong(1);
			}
		}
	}

	public long deleteExpired(Instant cutoff) throws SQLException {
		long deleted = 0;
		int batch;
		do {
			batch = deleteBatch(cutoff);
			deleted += batch;
		} while (batch == BATCH_SIZE);
		return deleted;
	}

	private int deleteBatch(Instant cutoff) throws SQLException {
		try (var connection = this.database.getConnection()) {
			connection.setAutoCommit(false);
			try {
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
				return deleted;
			} catch (SQLException | RuntimeException error) {
				connection.rollback();
				throw error;
			}
		}
	}
}
