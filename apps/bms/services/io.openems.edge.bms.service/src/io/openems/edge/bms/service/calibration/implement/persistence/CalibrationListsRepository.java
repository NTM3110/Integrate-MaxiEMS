package io.openems.edge.bms.service.calibration.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/** Ordered codes in four explicit child relations; never a serialized document. */
public final class CalibrationListsRepository {

	private enum Relation {
		EVENT_BLOCKERS("calibration_event_blocker", "event_id", "calibration_event"),
		MISSING_EVIDENCE("calibration_event_missing_evidence", "event_id", "calibration_event"),
		STAGE_BLOCKERS("calibration_stage_blocker", "stage_id", "calibration_stage"),
		RUNTIME_BLOCKERS("calibration_runtime_blocker", "runtime_id", "calibration_runtime");

		private final String table;
		private final String ownerColumn;
		private final String parent;

		Relation(String table, String ownerColumn, String parent) {
			this.table = table;
			this.ownerColumn = ownerColumn;
			this.parent = parent;
		}
	}

	private CalibrationListsRepository() {
	}

	public static List<String> readEventBlockers(Connection connection, long eventId) throws SQLException {
		return read(connection, Relation.EVENT_BLOCKERS, eventId);
	}

	public static void writeEventBlockers(Connection connection, long eventId, List<String> codes)
			throws SQLException {
		write(connection, Relation.EVENT_BLOCKERS, eventId, codes);
	}

	public static List<String> readEventMissingEvidence(Connection connection, long eventId) throws SQLException {
		return read(connection, Relation.MISSING_EVIDENCE, eventId);
	}

	public static void writeEventMissingEvidence(Connection connection, long eventId, List<String> codes)
			throws SQLException {
		write(connection, Relation.MISSING_EVIDENCE, eventId, codes);
	}

	/** SQL NULL and an explicitly present empty list remain different states. */
	public static List<String> readStageBlockers(Connection connection, long stageId) throws SQLException {
		try (var query = connection.prepareStatement(
				"SELECT blocker_detail_present FROM bms.calibration_stage WHERE id=?")) {
			query.setLong(1, stageId);
			try (var rows = query.executeQuery()) {
				if (!rows.next()) {
					throw missingOwner(Relation.STAGE_BLOCKERS, stageId);
				}
				return rows.getBoolean(1) ? read(connection, Relation.STAGE_BLOCKERS, stageId) : null;
			}
		}
	}

	public static void writeStageBlockers(Connection connection, long stageId, List<String> codes) throws SQLException {
		requireTransaction(connection);
		lockOwner(connection, Relation.STAGE_BLOCKERS, stageId);
		write(connection, Relation.STAGE_BLOCKERS, stageId, codes == null ? List.of() : codes);
		try (var update = connection.prepareStatement(
				"UPDATE bms.calibration_stage SET blocker_detail_present=? WHERE id=?")) {
			update.setBoolean(1, codes != null);
			update.setLong(2, stageId);
			update.executeUpdate();
		}
	}

	public static List<String> readRuntimeBlockers(Connection connection, long runtimeId) throws SQLException {
		return read(connection, Relation.RUNTIME_BLOCKERS, runtimeId);
	}

	public static void writeRuntimeBlockers(Connection connection, long runtimeId, List<String> codes)
			throws SQLException {
		write(connection, Relation.RUNTIME_BLOCKERS, runtimeId, codes);
	}

	static void requireTransaction(Connection connection) throws SQLException {
		if (connection.getAutoCommit()) {
			throw new SQLException("Calibration ordered lists require an explicit transaction", "25000");
		}
	}

	private static List<String> read(Connection connection, Relation relation, long ownerId) throws SQLException {
		// Table and column names are internal enum constants, never request fields.
		try (var query = connection.prepareStatement("SELECT code FROM bms." + relation.table + " WHERE "
				+ relation.ownerColumn + "=? ORDER BY ordinal")) {
			query.setLong(1, ownerId);
			try (var rows = query.executeQuery()) {
				var values = new ArrayList<String>();
				while (rows.next()) {
					values.add(rows.getString(1));
				}
				return List.copyOf(values);
			}
		}
	}

	private static void write(Connection connection, Relation relation, long ownerId, List<String> codes)
			throws SQLException {
		requireTransaction(connection);
		if (codes == null || codes.stream().anyMatch(code -> code == null || code.isBlank())) {
			throw new SQLException("Calibration list must contain nonblank string codes", "22023");
		}
		lockOwner(connection, relation, ownerId);
		try (var delete = connection.prepareStatement(
				"DELETE FROM bms." + relation.table + " WHERE " + relation.ownerColumn + "=?")) {
			delete.setLong(1, ownerId);
			delete.executeUpdate();
		}
		try (var insert = connection.prepareStatement(
				"INSERT INTO bms." + relation.table + "(" + relation.ownerColumn + ",ordinal,code) VALUES(?,?,?)")) {
			for (var ordinal = 0; ordinal < codes.size(); ordinal++) {
				insert.setLong(1, ownerId);
				insert.setInt(2, ordinal);
				insert.setString(3, codes.get(ordinal));
				insert.addBatch();
			}
			insert.executeBatch();
		}
	}

	private static void lockOwner(Connection connection, Relation relation, long ownerId) throws SQLException {
		try (var query = connection.prepareStatement("SELECT id FROM bms." + relation.parent + " WHERE id=? FOR UPDATE")) {
			query.setLong(1, ownerId);
			try (var rows = query.executeQuery()) {
				if (!rows.next()) {
					throw missingOwner(relation, ownerId);
				}
			}
		}
	}

	private static SQLException missingOwner(Relation relation, long ownerId) {
		return new SQLException("Calibration list owner does not exist: " + relation.parent + " " + ownerId, "23503");
	}
}
