package io.openems.edge.bms.service.history.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

import io.openems.edge.bms.service.history.model.Section14Selection.Code;
import io.openems.edge.bms.service.history.model.Section14Selection.Reason;
import io.openems.edge.bms.service.measurement.implement.persistence.MeasurementSampleStore;
import io.openems.edge.bms.service.measurement.implement.persistence.MeasurementSampleStore.R3Context;
import io.openems.edge.bms.service.measurement.model.CanonicalMeasurement;

/** Stores a history selection in the same transaction as its caller's cadence checkpoint. */
public final class R3HistoryStore {
	private R3HistoryStore() {
	}

	public static long record(Connection connection, CanonicalMeasurement measurement, R3Context context,
			Instant selectedAt, boolean inferredDischarge, List<Reason> reasons) throws SQLException {
		if (reasons.isEmpty()) {
			throw new IllegalArgumentException("History requires at least one reason");
		}
		for (var reason : reasons) {
			switch (reason.code()) {
			case PERIODIC_30M, CURRENT_ABOVE_0_1C, VOLTAGE_OUTSIDE_FLOAT_BAND, FLOAT_VOLTAGE_ALARM,
					DISCHARGING_30M -> {
			}
			default -> throw new IllegalArgumentException("Reason cannot be written to R3 history: " + reason.code());
			}
		}
		var measurementId = MeasurementSampleStore.findOrInsertR3(connection, measurement, context);
		long useId;
		try (var statement = connection.prepareStatement("""
				INSERT INTO bms.measurement_use (measurement_id, selected_at, purpose, eligibility_current_inferred)
				VALUES (?, ?, 'HISTORY', ?)
				ON CONFLICT (measurement_id) WHERE purpose='HISTORY' DO UPDATE SET
				    eligibility_current_inferred = COALESCE(bms.measurement_use.eligibility_current_inferred, false)
				        OR EXCLUDED.eligibility_current_inferred
				RETURNING id
				""")) {
			statement.setLong(1, measurementId);
			statement.setTimestamp(2, Timestamp.from(selectedAt));
			statement.setBoolean(3, inferredDischarge);
			try (var rows = statement.executeQuery()) {
				rows.next();
				useId = rows.getLong(1);
			}
		}
		try (var insert = connection.prepareStatement("""
				INSERT INTO bms.measurement_reason (use_id, ordinal, reason_code, occurrence_number,
				    due_at, threshold_value, observed_value, reference_value, milestone_value, alarm_occurrence_id)
				SELECT ?, (SELECT COALESCE(max(ordinal), 0) + 1 FROM bms.measurement_reason WHERE use_id=?),
				    ?, ?, ?, ?, ?, ?, ?, ?
				WHERE NOT EXISTS (
				    SELECT 1 FROM bms.measurement_reason
				    WHERE use_id=? AND reason_code=? AND occurrence_number IS NOT DISTINCT FROM ?
				        AND due_at IS NOT DISTINCT FROM ? AND threshold_value IS NOT DISTINCT FROM ?
				        AND observed_value IS NOT DISTINCT FROM ? AND reference_value IS NOT DISTINCT FROM ?
				        AND milestone_value IS NOT DISTINCT FROM ?
				)
				""")) {
			for (var reason : reasons) {
				insert.setLong(1, useId);
				insert.setLong(2, useId);
				setReason(insert, 3, reason);
				insert.setObject(10, reason.code() == Code.FLOAT_VOLTAGE_ALARM ? reason.occurrenceNumber() : null,
						java.sql.Types.BIGINT);
				insert.setLong(11, useId);
				setReason(insert, 12, reason);
				insert.executeUpdate();
			}
		}
		return measurementId;
	}

	private static void setReason(java.sql.PreparedStatement statement, int start, Reason reason)
			throws SQLException {
		statement.setString(start, reason.code().name());
		statement.setLong(start + 1, reason.occurrenceNumber());
		statement.setTimestamp(start + 2, reason.dueAt() == null ? null : Timestamp.from(reason.dueAt()));
		setNumber(statement, start + 3, reason.thresholdValue());
		setNumber(statement, start + 4, reason.observedValue());
		setNumber(statement, start + 5, reason.referenceValue());
		setNumber(statement, start + 6, reason.milestoneAh());
	}

	private static void setNumber(java.sql.PreparedStatement statement, int index, Double value) throws SQLException {
		statement.setBigDecimal(index, value == null ? null : java.math.BigDecimal.valueOf(value));
	}
}
