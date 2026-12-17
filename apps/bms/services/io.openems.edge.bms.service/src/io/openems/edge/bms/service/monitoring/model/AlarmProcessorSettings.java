package io.openems.edge.bms.service.monitoring.model;

import java.util.EnumMap;
import java.util.Map;

import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.Alarm;

/** Devices store these raw, operator-facing margins with the singleton alarm processor. */
public record AlarmProcessorSettings(boolean enabled, int pollSeconds, int clearSamples,
		Map<Margin, Double> recoveryMargins) {

	public AlarmProcessorSettings {
		if (pollSeconds < 1 || clearSamples < 1) {
			throw new IllegalArgumentException("Alarm poll interval and clear samples must be positive integers");
		}
		var margins = new EnumMap<Margin, Double>(Margin.class);
		for (var margin : Margin.values()) {
			double value = recoveryMargins.getOrDefault(margin, 0.0);
			if (!Double.isFinite(value) || value < 0) {
				throw new IllegalArgumentException(margin.property() + " must be finite and non-negative");
			}
			margins.put(margin, value == 0.0 ? 0.0 : value);
		}
		recoveryMargins = Map.copyOf(margins);
	}

	public static AlarmProcessorSettings defaults() {
		return new AlarmProcessorSettings(true, 1, 1, Map.of());
	}

	public enum Margin {
		LOW_CELL_VOLTAGE(Alarm.LOW_CELL_VOLTAGE, "lowCellVoltageClearHysteresisPct"),
		HIGH_CELL_VOLTAGE(Alarm.HIGH_CELL_VOLTAGE, "highCellVoltageClearHysteresisPct"),
		BATTERY_VOLTAGE_LOW(Alarm.BATTERY_VOLTAGE_LOW, "batteryVoltageLowClearHysteresisV"),
		BATTERY_VOLTAGE_HIGH(Alarm.BATTERY_VOLTAGE_HIGH, "batteryVoltageHighClearHysteresisV"),
		CELL_RESISTANCE(Alarm.CELL_RESISTANCE, "cellResistanceClearHysteresisPct"),
		CELL_TEMPERATURE(Alarm.CELL_TEMPERATURE, "cellTemperatureClearHysteresisC"),
		FLOAT_CHARGE_OVERCURRENT(Alarm.FLOAT_CHARGE_OVERCURRENT, "floatChargeOvercurrentClearHysteresisPct"),
		CHARGE_OVERCURRENT(Alarm.CHARGE_OVERCURRENT, "chargeOvercurrentClearHysteresisPct"),
		LOW_SOC(Alarm.LOW_SOC, "lowSocClearHysteresisPercentagePoints"),
		HIGH_AMBIENT_TEMPERATURE(Alarm.HIGH_AMBIENT_TEMPERATURE, "highAmbientTemperatureClearHysteresisC"),
		MIDPOINT_VOLTAGE(Alarm.MIDPOINT_VOLTAGE, "midpointVoltageClearHysteresisV");

		private final Alarm alarm;
		private final String property;

		Margin(Alarm alarm, String property) {
			this.alarm = alarm;
			this.property = property;
		}

		public Alarm alarm() {
			return this.alarm;
		}

		public String property() {
			return this.property;
		}
	}
}
