package io.openems.edge.bms.service.history.implement.persistence;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import io.openems.edge.bms.service.history.contracts.Section14HistoryService;
import io.openems.edge.bms.service.history.model.Section14Selection.Code;
import io.openems.edge.bms.service.history.model.Section14Selection.Reason;
import io.openems.edge.bms.service.measurement.implement.persistence.MeasurementSampleStore;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;
import io.openems.edge.bms.service.persistence.implement.StringConfigVersionStore;

/** Read operating history from the R3 measurement ownership and reason tables. */
public final class R3HistoryReader implements Section14HistoryService {

	private static final String HISTORY = """
			SELECT m.id, s.string_key, m.measured_at, u.id AS use_id, u.eligibility_current_inferred
			FROM bms.measurement_use u JOIN bms.measurement m ON m.id = u.measurement_id
			JOIN bms.battery_string s ON s.id = m.string_id
			WHERE u.purpose = 'HISTORY'
			""";

	private final BmsDatabase database;

	public R3HistoryReader(BmsDatabase database) {
		this.database = database;
	}

	@Override
	public Page list(Filter filter) throws SQLException {
		var cursor = Cursor.decode(filter.cursor());
		// Event samples are queried through the event report in R3.
		if (filter.eventId() != null) {
			return new Page(List.of(), null);
		}
		try (var connection = this.readConnection();
				var query = connection.prepareStatement(HISTORY + """
					AND (CAST(? AS text) IS NULL OR s.string_key = ?)
					AND (CAST(? AS timestamptz) IS NULL OR m.measured_at >= ?)
					AND (CAST(? AS timestamptz) IS NULL OR m.measured_at <= ?)
					AND (CAST(? AS text) IS NULL OR m.quality_code = ?)
					AND (CAST(? AS text) IS NULL OR EXISTS (
					    SELECT 1 FROM bms.measurement_reason r WHERE r.use_id = u.id AND r.reason_code = ?
					))
					AND (CAST(? AS timestamptz) IS NULL OR (m.measured_at, m.id) < (?, ?))
					ORDER BY m.measured_at DESC, m.id DESC LIMIT ?
					""")) {
			query.setString(1, filter.stringKey());
			query.setString(2, filter.stringKey());
			query.setTimestamp(3, timestamp(filter.from()));
			query.setTimestamp(4, timestamp(filter.from()));
			query.setTimestamp(5, timestamp(filter.to()));
			query.setTimestamp(6, timestamp(filter.to()));
			query.setString(7, filter.quality());
			query.setString(8, filter.quality());
			query.setString(9, filter.reason());
			query.setString(10, filter.reason());
			query.setTimestamp(11, timestamp(cursor == null ? null : cursor.measuredAt()));
			query.setTimestamp(12, timestamp(cursor == null ? null : cursor.measuredAt()));
			query.setObject(13, cursor == null ? null : cursor.id());
			query.setInt(14, filter.limit() + 1);
			var records = new ArrayList<Row>();
			String next = null;
			try (var rows = query.executeQuery()) {
				while (rows.next()) {
					if (records.size() == filter.limit()) {
						var last = records.getLast();
						next = new Cursor(last.measuredAt(), last.id()).encode();
						break;
					}
					records.add(readRow(connection, rows, false).record());
				}
			}
			connection.commit();
			return new Page(records, next);
		}
	}

	@Override
	public Detail get(long id) throws SQLException {
		if (id < 1) {
			throw new IllegalArgumentException("Invalid recordId");
		}
		try (var connection = this.readConnection();
				var query = connection.prepareStatement(HISTORY + " AND m.id = ?")) {
			query.setLong(1, id);
			try (var rows = query.executeQuery()) {
				if (!rows.next()) {
					throw new IllegalArgumentException("Measurement history record not found");
				}
				var detail = readRow(connection, rows, true);
				connection.commit();
				return detail;
			}
		}
	}

	private Connection readConnection() throws SQLException {
		var connection = this.database.getConnection();
		try {
			connection.setReadOnly(true);
			connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
			connection.setAutoCommit(false);
			return connection;
		} catch (SQLException e) {
			try {
				connection.close();
			} catch (SQLException close) {
				e.addSuppressed(close);
			}
			throw e;
		}
	}

	private static Detail readRow(Connection connection, ResultSet result, boolean detail) throws SQLException {
		var id = result.getLong("id");
		var sample = MeasurementSampleStore.loadR3(connection, id);
		var context = sample.context();
		var count = sample.values().validCellCount();
		var eligibility = result.getObject("eligibility_current_inferred", Boolean.class);
		var row = new Row(id, result.getString("string_key"), sample.source().measuredAt(), sample.values(),
				context.qualityCode(), count == null ? 0 : count, context.configuredCellCount(),
				Boolean.TRUE.equals(eligibility) ? "CURRENT_INFERRED" : null,
				readReasons(connection, result.getLong("use_id")), Section14Store.availabilityWarning(context),
				context.socMethod(), context.sohMethod());
		return detail
				? new Detail(row, sample.cells(),
						StringConfigVersionStore.settingsUsed(connection, sample.stringId(), context.configVersionId()))
				: new Detail(row, List.of());
	}

	private static List<Reason> readReasons(Connection connection, long useId) throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT reason_code, occurrence_number, due_at, threshold_value, observed_value, reference_value,
				    milestone_value FROM bms.measurement_reason WHERE use_id = ? ORDER BY ordinal
				""")) {
			query.setLong(1, useId);
			try (var rows = query.executeQuery()) {
				var reasons = new ArrayList<Reason>();
				while (rows.next()) {
					var due = rows.getTimestamp("due_at");
					reasons.add(new Reason(Code.valueOf(rows.getString("reason_code")),
							rows.getLong("occurrence_number"), due == null ? null : due.toInstant(),
							number(rows, "threshold_value"), number(rows, "observed_value"),
							number(rows, "reference_value"), number(rows, "milestone_value")));
				}
				return reasons;
			}
		}
	}

	private static Double number(ResultSet rows, String column) throws SQLException {
		var value = rows.getBigDecimal(column);
		return value == null ? null : value.doubleValue();
	}

	private static Timestamp timestamp(Instant value) {
		return value == null ? null : Timestamp.from(value);
	}

	private record Cursor(Instant measuredAt, long id) {
		static Cursor decode(String token) {
			if (token == null) {
				return null;
			}
			try {
				if (token.length() > 160) {
					throw new IllegalArgumentException();
				}
				var parts = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8).split("\\|", -1);
				if (parts.length != 2 || Long.parseLong(parts[1]) < 1) {
					throw new IllegalArgumentException();
				}
				return new Cursor(Instant.parse(parts[0]), Long.parseLong(parts[1]));
			} catch (RuntimeException e) {
				throw new IllegalArgumentException("Invalid history cursor", e);
			}
		}

		String encode() {
			return Base64.getUrlEncoder().withoutPadding()
					.encodeToString((this.measuredAt + "|" + this.id).getBytes(StandardCharsets.UTF_8));
		}
	}
}
