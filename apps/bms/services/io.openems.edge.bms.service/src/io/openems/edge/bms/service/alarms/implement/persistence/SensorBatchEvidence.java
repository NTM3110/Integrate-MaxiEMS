package io.openems.edge.bms.service.alarms.implement.persistence;

import java.util.List;
import java.util.TreeSet;

import io.openems.edge.bms.service.alarms.implement.AlarmConditionResolver;
import io.openems.edge.bms.service.alarms.implement.AlarmLifecycleStateMachine.Observation;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.CurrentQuality;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.Alarm;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.CellMeasurementQuality;

/** Groups module evidence from one atomic acquisition frame, never by wall-clock proximity. */
final class SensorBatchEvidence {
	private SensorBatchEvidence() { }

	static List<Integer> cells(BmsMonitoringSnapshot frame) {
		var result = new TreeSet<Integer>();
		for (var detail : frame.alarmDetails()) {
			if (detail.alarm() == Alarm.SENSOR_MODULE_FAILURE && detail.cellIndex() != null) result.add(detail.cellIndex());
		}
		for (var cell : frame.cells().values()) {
			if (cell.availabilityWarning() != null || cell.quality() == CellMeasurementQuality.STALE
					|| cell.quality() == CellMeasurementQuality.UNAVAILABLE) result.add(cell.cellIndex());
		}
		var calculation = frame.calculationSnapshot();
		if (calculation != null) {
			for (int index = 1; index <= calculation.configuredCellCount(); index++) {
				if (!frame.cells().containsKey(index)) result.add(index);
			}
		}
		return List.copyOf(result);
	}

	static AlarmConditionResolver.Result resolve(BmsMonitoringSnapshot frame) {
		if (frame.alarmEvaluations().get(Alarm.SENSOR_MODULE_FAILURE) != BmsMonitoringSnapshot.AlarmEvaluation.AVAILABLE) {
			return new AlarmConditionResolver.Result(Observation.SUSPENDED, null, null, "Waiting for complete acquisition evidence");
		}
		var details = frame.alarmDetails().stream().filter(value -> value.alarm() == Alarm.SENSOR_MODULE_FAILURE).toList();
		if (!cells(frame).isEmpty() || !details.isEmpty() || frame.stale()
				|| frame.activeAlarms().contains(Alarm.SENSOR_MODULE_FAILURE)
				|| frame.currentQuality() == CurrentQuality.MISSING
				|| frame.currentQuality() == CurrentQuality.COMMUNICATION_FAILED
				|| frame.currentQuality() == CurrentQuality.TIMESTAMP_MISSING) {
			var reason = details.isEmpty() ? "Frame or module quality is degraded" : details.getFirst().reason();
			return new AlarmConditionResolver.Result(Observation.ACTIVE, null, null, reason);
		}
		if (frame.currentQuality() != CurrentQuality.FRESH || frame.cells().values().stream()
				.anyMatch(cell -> cell.quality() != CellMeasurementQuality.FRESH)) {
			return new AlarmConditionResolver.Result(Observation.SUSPENDED, null, null, "Waiting for fresh module observations");
		}
		return new AlarmConditionResolver.Result(Observation.CLEAR, null, null, "Frame and all module quality recovered");
	}
}
