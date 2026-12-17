package io.openems.edge.bms.service.alarms.implement;

import java.util.Comparator;

import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.CurrentQuality;
import io.openems.edge.bms.service.monitoring.model.BmsCurrentDirectionMapping;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.Alarm;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.AlarmDetail;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.ModeQuality;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.OperatingMode;
import io.openems.edge.bms.service.alarms.implement.AlarmLifecycleStateMachine.Observation;

/** Resolves the condition using the current frame's measurements and applied thresholds. */
public final class AlarmConditionResolver {

	public record Result(Observation observation, Double observed, Double threshold, String reason) {
	}

	private AlarmConditionResolver() {
	}

	public static Observation instantaneous(BmsMonitoringSnapshot frame, Alarm alarm, int cellIndex) {
		return resolve(frame, alarm, cellIndex).observation();
	}

	public static Result resolve(BmsMonitoringSnapshot frame, Alarm alarm, Integer cellIndex) {
		return resolve(frame, alarm, cellIndex, null);
	}

	/** Supplies a recovery rule only when this subject already has an open occurrence. */
	public static Result resolve(BmsMonitoringSnapshot frame, Alarm alarm, Integer cellIndex,
			AlarmLifecyclePolicy.Rule recoveryRule) {
		/*
		 * Quality and applicability are authoritative lifecycle gates. Do not trust an
		 * alarm detail from a degraded frame or from a producer that accidentally
		 * emitted a current alarm while its operating mode was unavailable.
		 */
		if (alarm == Alarm.SENSOR_MODULE_FAILURE) {
			var active = activeDetail(frame, alarm, cellIndex);
			if (active != null) {
				return new Result(Observation.ACTIVE, active.observedValue(), active.thresholdValue(), active.reason());
			}
			if (cellIndex != null) {
				var subject = cell(frame, cellIndex);
				if (frame.stale() || subject == null) {
					return new Result(Observation.SUSPENDED, null, null,
							"No current TA cell observation");
				}
				var warning = subject.availabilityWarning();
				var quality = subject.quality();
				if (warning != null || quality == BmsMonitoringSnapshot.CellMeasurementQuality.STALE
						|| quality == BmsMonitoringSnapshot.CellMeasurementQuality.UNAVAILABLE) {
					return new Result(Observation.ACTIVE, null, null,
							warning == null ? "CELL_DATA_" + quality.name() : warning);
				}
				if (quality != BmsMonitoringSnapshot.CellMeasurementQuality.FRESH) {
					return new Result(Observation.SUSPENDED, null, null, "TA cell data is retained");
				}
				return new Result(Observation.CLEAR, null, null, "TA cell quality recovered");
			}
			if (degraded(frame)) {
				return new Result(Observation.ACTIVE, null, null, "Frame or current quality is degraded");
			}
			if (frame.currentQuality() != CurrentQuality.FRESH) {
				return new Result(Observation.SUSPENDED, null, null, "Waiting for fresh module observations");
			}
			return new Result(Observation.CLEAR, null, null, "Frame and module quality recovered");
		}
		if (frame.stale()) {
			return new Result(Observation.SUSPENDED, null, null, "Frame quality is degraded");
		}
		var evaluation = frame.alarmEvaluations().get(alarm);
		if (evaluation == BmsMonitoringSnapshot.AlarmEvaluation.INVALID) {
			return new Result(Observation.SUSPENDED, null, null, "Required reference is missing or invalid");
		}
		if (evaluation == BmsMonitoringSnapshot.AlarmEvaluation.UNAVAILABLE) {
			return new Result(Observation.SUSPENDED, null, null,
					"Required reference or input is unavailable");
		}
		if (cellIndex != null && cellAlarm(alarm)) {
			var subject = cell(frame, cellIndex);
			if (subject == null || subject.quality() != BmsMonitoringSnapshot.CellMeasurementQuality.FRESH) {
				return new Result(Observation.SUSPENDED, null, null,
						"Cell has no fresh measurement in this batch");
			}
			if (alarm == Alarm.CELL_RESISTANCE) {
				var resistanceEvaluation = subject.resistanceAlarmEvaluation();
				if (resistanceEvaluation != BmsMonitoringSnapshot.AlarmEvaluation.AVAILABLE) {
					var reason = resistanceEvaluation == BmsMonitoringSnapshot.AlarmEvaluation.INVALID
							? "Cell resistance reference is missing or invalid" : "Cell resistance measurement is unavailable";
					return new Result(Observation.SUSPENDED, subject.resistanceUohm(), null, reason);
				}
			}
		}
		boolean currentAlarm = alarm == Alarm.FLOAT_CHARGE_OVERCURRENT || alarm == Alarm.CHARGE_OVERCURRENT;
		boolean outsideAlarmMode = false;
		if (currentAlarm) {
			var mode = frame.operatingMode();
			if (mode.quality() != ModeQuality.VALID || mode.mode() == OperatingMode.UNKNOWN) {
				return new Result(Observation.SUSPENDED, null, null,
						"Operating mode is unavailable; current alarm is suspended");
			}
			boolean applicable = alarm == Alarm.FLOAT_CHARGE_OVERCURRENT
					? mode.mode() == OperatingMode.FLOAT
					: mode.mode() == OperatingMode.FLOAT || mode.mode() == OperatingMode.CHARGING;
			outsideAlarmMode = !applicable;
		}
		var active = outsideAlarmMode ? null : activeDetail(frame, alarm, cellIndex);
		if (active != null) {
			return new Result(Observation.ACTIVE, active.observedValue(), active.thresholdValue(), active.reason());
		}
		if (currentAlarm && frame.currentQuality() != CurrentQuality.FRESH) {
			return new Result(Observation.SUSPENDED, null, null, "Waiting for a fresh current measurement");
		}
		if (outsideAlarmMode) {
			return new Result(Observation.CLEAR, frame.string().batteryCurrentA(), threshold(frame, alarm, cellIndex),
					"Operating mode is outside alarm applicability");
		}
		Double observed = observed(frame, alarm, cellIndex);
		Double threshold = threshold(frame, alarm, cellIndex);
		if (!finite(observed) || !finite(threshold)) {
			return new Result(Observation.SUSPENDED, observed, threshold, "Required measurement or threshold is unavailable");
		}
		if (recoveryRule != null && recoveryRule.hysteresis() > 0) {
			double margin = recoveryRule.hysteresisUnit() == AlarmLifecyclePolicy.HysteresisUnit.ABSOLUTE
					? recoveryRule.hysteresis() : Math.abs(threshold) * recoveryRule.hysteresis();
			boolean recovered = isLowAlarm(alarm) ? observed >= threshold + margin : observed <= threshold - margin;
			if (!recovered) {
				return new Result(Observation.ACTIVE, observed, threshold, "Condition remains within the recovery margin");
			}
		}
		return new Result(Observation.CLEAR, observed, threshold, "Raise condition is no longer active");
	}

	private static AlarmDetail activeDetail(BmsMonitoringSnapshot frame, Alarm alarm, Integer cellIndex) {
		return frame.alarmDetails().stream()
				.filter(detail -> detail.alarm() == alarm && equals(detail.cellIndex(), cellIndex))
				.max(Comparator.comparingDouble(AlarmConditionResolver::severity)).orElse(null);
	}

	private static double severity(AlarmDetail detail) {
		if (!finite(detail.observedValue()) || !finite(detail.thresholdValue())) return 0;
		return isLowAlarm(detail.alarm()) ? detail.thresholdValue() - detail.observedValue()
				: detail.observedValue() - detail.thresholdValue();
	}

	private static boolean degraded(BmsMonitoringSnapshot frame) {
		return frame.stale() || frame.currentQuality() == CurrentQuality.MISSING
				|| frame.currentQuality() == CurrentQuality.COMMUNICATION_FAILED
				|| frame.currentQuality() == CurrentQuality.TIMESTAMP_MISSING;
	}

	private static boolean cellAlarm(Alarm alarm) {
		return alarm == Alarm.LOW_CELL_VOLTAGE || alarm == Alarm.HIGH_CELL_VOLTAGE
				|| alarm == Alarm.CELL_RESISTANCE || alarm == Alarm.CELL_TEMPERATURE;
	}

	private static Double observed(BmsMonitoringSnapshot frame, Alarm alarm, Integer cellIndex) {
		var value = frame.string();
		return switch (alarm) {
		case LOW_CELL_VOLTAGE, HIGH_CELL_VOLTAGE -> cell(frame, cellIndex) == null ? null
				: cell(frame, cellIndex).voltageV();
		case BATTERY_VOLTAGE_LOW, BATTERY_VOLTAGE_HIGH -> value.batteryVoltageV();
		case CELL_RESISTANCE -> cell(frame, cellIndex) == null ? null : cell(frame, cellIndex).resistanceUohm();
		case CELL_TEMPERATURE -> cell(frame, cellIndex) == null ? null : cell(frame, cellIndex).temperatureC();
		case FLOAT_CHARGE_OVERCURRENT, CHARGE_OVERCURRENT -> observedChargeCurrent(frame);
		case LOW_SOC -> value.batterySocPct();
		case HIGH_AMBIENT_TEMPERATURE -> value.ambientTemperatureC();
		case MIDPOINT_VOLTAGE -> value.midpointVoltageV() == null || value.batteryVoltageV() == null ? null
				: Math.abs(value.midpointVoltageV() - value.batteryVoltageV() / 2.0);
		case SENSOR_MODULE_FAILURE -> null;
		};
	}

	private static Double observedChargeCurrent(BmsMonitoringSnapshot frame) {
		var source = frame.calculationSnapshot();
		if (source != null && frame.currentDirectionMapping() == BmsCurrentDirectionMapping.HUASU_TC) {
			var tcCurrentA = source.stringCurrent();
			return finite(tcCurrentA) ? Math.max(0d, tcCurrentA) : null;
		}
		var exportedCurrentA = frame.string().batteryCurrentA();
		return finite(exportedCurrentA) ? Math.max(0d, -exportedCurrentA) : null;
	}

	private static Double threshold(BmsMonitoringSnapshot frame, Alarm alarm, Integer cellIndex) {
		var threshold = frame.thresholds();
		if (threshold == null) return null;
		var value = frame.string();
		return switch (alarm) {
		case LOW_CELL_VOLTAGE -> value.averageCellVoltageV() == null ? null
				: value.averageCellVoltageV() * (1.0 - threshold.lowCellDeviationFraction());
		case HIGH_CELL_VOLTAGE -> value.averageCellVoltageV() == null ? null
				: value.averageCellVoltageV() * (1.0 + threshold.highCellDeviationFraction());
		case BATTERY_VOLTAGE_LOW -> threshold.batteryVoltageLowV();
		case BATTERY_VOLTAGE_HIGH -> threshold.batteryVoltageHighV();
		case CELL_RESISTANCE -> cell(frame, cellIndex) == null ? null
				: cell(frame, cellIndex).resistanceAlarmThresholdUohm();
		case CELL_TEMPERATURE -> {
			Double averageLimit = value.averageCellTemperatureC() == null ? null
					: value.averageCellTemperatureC() + threshold.cellTemperatureAboveAverageC();
			Double ambientLimit = value.ambientTemperatureC() == null ? null
					: value.ambientTemperatureC() + threshold.cellTemperatureAboveAmbientC();
			if (averageLimit == null) yield ambientLimit;
			if (ambientLimit == null) yield averageLimit;
			yield Math.min(averageLimit, ambientLimit);
		}
		case FLOAT_CHARGE_OVERCURRENT -> threshold.floatChargeOvercurrentA();
		case CHARGE_OVERCURRENT -> threshold.chargeOvercurrentA();
		case LOW_SOC -> threshold.lowSocPct();
		case HIGH_AMBIENT_TEMPERATURE -> threshold.highAmbientTemperatureC();
		case MIDPOINT_VOLTAGE -> threshold.midpointImbalanceV();
		case SENSOR_MODULE_FAILURE -> null;
		};
	}

	private static BmsMonitoringSnapshot.CellMeasurements cell(BmsMonitoringSnapshot frame, Integer cellIndex) {
		return cellIndex == null ? null : frame.cells().get(cellIndex);
	}

	private static boolean isLowAlarm(Alarm alarm) {
		return alarm == Alarm.LOW_CELL_VOLTAGE || alarm == Alarm.BATTERY_VOLTAGE_LOW || alarm == Alarm.LOW_SOC;
	}

	private static boolean equals(Integer left, Integer right) {
		return left == null ? right == null : left.equals(right);
	}

	private static boolean finite(Double value) {
		return value != null && Double.isFinite(value);
	}
}
