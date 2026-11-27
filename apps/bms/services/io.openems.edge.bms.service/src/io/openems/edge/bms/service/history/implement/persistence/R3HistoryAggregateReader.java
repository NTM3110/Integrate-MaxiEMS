package io.openems.edge.bms.service.history.implement.persistence;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;

import io.openems.edge.bms.service.history.contracts.Section14HistoryService;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.AggregateFilter;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.AggregatePage;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.AggregateRow;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Aggregation;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Period;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;

/** Calculates calendar-period statistics over the complete filtered R3 history. */
public final class R3HistoryAggregateReader {
	private static final ZoneId ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
	private static final List<String> COLUMNS = List.of("battery_voltage_v", "midpoint_voltage_v", "battery_current_a",
			"battery_power_w", "float_current_a", "min_cell_voltage_v", "max_cell_voltage_v", "average_cell_voltage_v",
			"max_cell_resistance_uohm", "average_cell_resistance_uohm", "ambient_temperature_c", "max_cell_temperature_c",
			"average_cell_temperature_c", "battery_soc_pct", "remaining_discharge_hours", "battery_soh_average_pct", "minimum_cell_soh_pct");
	private final BmsDatabase database;

	public R3HistoryAggregateReader(BmsDatabase database) {
		this.database = database;
	}

	public AggregatePage aggregate(AggregateFilter request) throws SQLException {
		var filter = request.filter();
		var cursor = Cursor.decode(filter.cursor());
		if (filter.eventId() != null) return new AggregatePage(List.of(), null);
		var function = request.aggregation() == Aggregation.AVERAGE ? "AVG" : "MAX";
		var unit = request.period() == Period.MONTH ? "month" : "year";
		var projections = new StringBuilder();
		for (var column : COLUMNS) {
			projections.append(", ").append(function).append("(m.").append(column).append(") AS ").append(column);
			projections.append(", COUNT(m.").append(column).append(") AS ").append(column).append("_count");
		}
		// Unit, function and identifiers above come only from enums and the fixed metric list.
		var sql = """
				WITH grouped AS (
				  SELECT date_trunc('%s', m.measured_at AT TIME ZONE 'Asia/Ho_Chi_Minh')
				      AT TIME ZONE 'Asia/Ho_Chi_Minh' AS period_start, s.string_key %s
				  FROM bms.measurement_use u JOIN bms.measurement m ON m.id=u.measurement_id
				  JOIN bms.battery_string s ON s.id=m.string_id
				  WHERE u.purpose='HISTORY'
				    AND (CAST(? AS text) IS NULL OR s.string_key=?)
				    AND (CAST(? AS timestamptz) IS NULL OR m.measured_at>=?)
				    AND (CAST(? AS timestamptz) IS NULL OR m.measured_at<=?)
				    AND (CAST(? AS text) IS NULL OR m.quality_code=?)
				    AND (CAST(? AS text) IS NULL OR EXISTS (
				      SELECT 1 FROM bms.measurement_reason r WHERE r.use_id=u.id AND r.reason_code=?))
				  GROUP BY period_start, s.string_key
				)
				SELECT * FROM grouped
				WHERE CAST(? AS timestamptz) IS NULL OR (period_start,string_key)>(?,?)
				ORDER BY period_start,string_key LIMIT ?
				""".formatted(unit, projections);
		try (var connection = this.database.getConnection()) {
			connection.setReadOnly(true);
			connection.setTransactionIsolation(java.sql.Connection.TRANSACTION_REPEATABLE_READ);
			connection.setAutoCommit(false);
			try (var query = connection.prepareStatement(sql)) {
				query.setString(1, filter.stringKey()); query.setString(2, filter.stringKey());
				query.setTimestamp(3, timestamp(filter.from())); query.setTimestamp(4, timestamp(filter.from()));
				query.setTimestamp(5, timestamp(filter.to())); query.setTimestamp(6, timestamp(filter.to()));
				query.setString(7, filter.quality()); query.setString(8, filter.quality());
				query.setString(9, filter.reason()); query.setString(10, filter.reason());
				query.setTimestamp(11, timestamp(cursor == null ? null : cursor.start()));
				query.setTimestamp(12, timestamp(cursor == null ? null : cursor.start()));
				query.setString(13, cursor == null ? null : cursor.key());
				query.setInt(14, filter.limit() + 1);
				var values = new ArrayList<AggregateRow>();
				String next = null;
				try (var rows = query.executeQuery()) {
					while (rows.next()) {
						if (values.size() == filter.limit()) {
							var last = values.getLast();
							next = new Cursor(last.periodStart(), last.stringKey()).encode();
							break;
						}
						var numbers = new LinkedHashMap<String, Double>();
						var counts = new LinkedHashMap<String, Long>();
						for (int index = 0; index < COLUMNS.size(); index++) {
							var column = COLUMNS.get(index);
							var key = Section14HistoryService.AGGREGATE_FIELDS.get(index);
							var number = rows.getBigDecimal(column);
							numbers.put(key, number == null ? null : number.doubleValue());
							counts.put(key, rows.getLong(column + "_count"));
						}
						var start = rows.getTimestamp("period_start").toInstant();
						var label = DateTimeFormatter.ofPattern(request.period() == Period.MONTH ? "MM/yyyy" : "yyyy")
								.withZone(ZONE).format(start);
						values.add(new AggregateRow(start, label, rows.getString("string_key"), numbers, counts));
					}
				}
				connection.commit();
				return new AggregatePage(values, next);
			}
		}
	}

	private static Timestamp timestamp(Instant value) {
		return value == null ? null : Timestamp.from(value);
	}

	private record Cursor(Instant start, String key) {
		static Cursor decode(String value) {
			if (value == null) return null;
			try {
				if (value.length() > 512) throw new IllegalArgumentException();
				var parts = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8).split("\\|", -1);
				if (parts.length != 2 || parts[1].isBlank() || parts[1].length() > 128) throw new IllegalArgumentException();
				return new Cursor(Instant.parse(parts[0]), parts[1]);
			} catch (RuntimeException error) {
				throw new IllegalArgumentException("Invalid aggregate history cursor", error);
			}
		}

		String encode() {
			return Base64.getUrlEncoder().withoutPadding().encodeToString((start + "|" + key).getBytes(StandardCharsets.UTF_8));
		}
	}
}
