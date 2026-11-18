package io.openems.edge.bms.service.history.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;

import io.openems.edge.bms.service.alarms.implement.AlarmConditionResolver.Result;
import io.openems.edge.bms.service.alarms.implement.AlarmLifecycleStateMachine.Observation;
import io.openems.edge.bms.service.history.implement.Section14Selector;
import io.openems.edge.bms.service.history.model.Section14Selection.Code;
import io.openems.edge.bms.service.history.model.Section14Selection.Reason;
import io.openems.edge.bms.service.measurement.implement.persistence.MeasurementSampleStore.R3Context;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.Alarm;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.ModeQuality;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.OperatingMode;

/** Records Float voltage evidence in the Alarm transaction while the string is locked. */
public final class R3FloatAlarmHistory {
	private R3FloatAlarmHistory() {
	}

	public static void record(Connection connection, BmsMonitoringSnapshot frame, Alarm alarm, long occurrenceId,
			Result observation, Instant previousCapture, double deadband, int freshnessSeconds, Instant now)
			throws SQLException {
		if (alarm != Alarm.BATTERY_VOLTAGE_LOW && alarm != Alarm.BATTERY_VOLTAGE_HIGH) {
			return;
		}
		var calculation = frame.calculationSnapshot();
		var mode = frame.operatingMode();
		var capturedAt = frame.capturedAt();
		if (calculation == null || calculation.configVersionId() == null || mode == null
				|| mode.mode() != OperatingMode.FLOAT || mode.quality() != ModeQuality.VALID
				|| !frame.sourceGeneration().equals(mode.snapshotGeneration())
				|| frame.sourceSequence() != mode.snapshotSequence()
				|| frame.stale() || frame.sourceGeneration().equals(BmsMonitoringSnapshot.NO_SOURCE_GENERATION)
				|| capturedAt.isAfter(now) || !capturedAt.plusSeconds(freshnessSeconds).isAfter(now)
				|| observation.observation() != Observation.ACTIVE) {
			return;
		}
		var voltage = frame.string().batteryVoltageV();
		var threshold = observation.threshold();
		if (voltage == null || !Double.isFinite(voltage) || threshold == null || !Double.isFinite(threshold)
				|| (alarm == Alarm.BATTERY_VOLTAGE_LOW ? voltage >= threshold : voltage <= threshold)) {
			return;
		}

		var lastDue = lastDue(connection, occurrenceId);
		var due = capturedAt;
		if (lastDue != null) {
			var localCapture = capturedAt.atZone(ZoneId.systemDefault()).truncatedTo(ChronoUnit.MINUTES);
			due = localCapture.minusMinutes(localCapture.getMinute() % 30).toInstant();
			// An already observed slot can contain an invalid or in-band frame.
			// Never use a later violation as evidence for that earlier boundary.
			if (!due.isAfter(lastDue) || previousCapture != null && !due.isAfter(previousCapture)) {
				return;
			}
		}
		var configuration = R3HistoryCheckpointStore.lockConfiguration(connection, frame.stringKey(),
				calculation.configVersionId(), calculation.configuredCellCount());
		if (configuration == null) {
			return;
		}
		var reasons = List.of(new Reason(Code.FLOAT_VOLTAGE_ALARM, occurrenceId, due, threshold, voltage, null, null));
		boolean discharge = Section14Selector.validCurrent(frame, freshnessSeconds, now)
				&& frame.string().batteryCurrentA() > deadband;
		var sample = Section14Store.project(configuration.id(), frame, configuration.cellCount(), reasons,
				discharge, false, freshnessSeconds, now);
		R3HistoryStore.record(connection, sample, new R3Context(configuration.configEpoch(), null, null),
				now, discharge, reasons);
	}

	private static Instant lastDue(Connection connection, long occurrenceId) throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT max(due_at)
				FROM bms.measurement_reason
				WHERE alarm_occurrence_id=?
				""")) {
			query.setLong(1, occurrenceId);
			try (var rows = query.executeQuery()) {
				rows.next();
				var timestamp = rows.getTimestamp(1);
				return timestamp == null ? null : timestamp.toInstant();
			}
		}
	}
}
