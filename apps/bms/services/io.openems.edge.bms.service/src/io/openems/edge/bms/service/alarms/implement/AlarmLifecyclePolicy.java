package io.openems.edge.bms.service.alarms.implement;

import java.util.EnumMap;
import java.util.Map;

import io.openems.edge.bms.service.monitoring.model.AlarmProcessorSettings;
import io.openems.edge.bms.service.monitoring.model.AlarmProcessorSettings.Margin;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.Alarm;

/** Versioned lifecycle policy applied after instantaneous alarm evaluation. */
public final class AlarmLifecyclePolicy {

	public static final int VERSION = 3;

	public enum HysteresisUnit {
		ABSOLUTE, THRESHOLD_FRACTION
	}

	public record Rule(int raiseSamples, int clearSamples, double hysteresis,
			HysteresisUnit hysteresisUnit, boolean latching) {
		public Rule {
			if (raiseSamples < 1 || clearSamples < 1) {
				throw new IllegalArgumentException("Alarm debounce samples must be positive");
			}
			validateHysteresis(hysteresis);
		}
	}

	private final Map<Alarm, Rule> rules;

	private AlarmLifecyclePolicy(Map<Alarm, Rule> rules) {
		this.rules = Map.copyOf(rules);
		if (this.rules.size() != Alarm.values().length) {
			throw new IllegalArgumentException("Every stable alarm must have one lifecycle rule");
		}
	}

	public static AlarmLifecyclePolicy defaults() {
		return create(1, Map.of());
	}

	static AlarmProcessorSettings settings(AlarmConfig config) {
		return new AlarmProcessorSettings(config.enabled(), config.pollSeconds(), config.clearSamples(), Map.ofEntries(
				Map.entry(Margin.LOW_CELL_VOLTAGE, config.lowCellVoltageClearHysteresisPct()),
				Map.entry(Margin.HIGH_CELL_VOLTAGE, config.highCellVoltageClearHysteresisPct()),
				Map.entry(Margin.BATTERY_VOLTAGE_LOW, config.batteryVoltageLowClearHysteresisV()),
				Map.entry(Margin.BATTERY_VOLTAGE_HIGH, config.batteryVoltageHighClearHysteresisV()),
				Map.entry(Margin.CELL_RESISTANCE, config.cellResistanceClearHysteresisPct()),
				Map.entry(Margin.CELL_TEMPERATURE, config.cellTemperatureClearHysteresisC()),
				Map.entry(Margin.FLOAT_CHARGE_OVERCURRENT, config.floatChargeOvercurrentClearHysteresisPct()),
				Map.entry(Margin.CHARGE_OVERCURRENT, config.chargeOvercurrentClearHysteresisPct()),
				Map.entry(Margin.LOW_SOC, config.lowSocClearHysteresisPercentagePoints()),
				Map.entry(Margin.HIGH_AMBIENT_TEMPERATURE, config.highAmbientTemperatureClearHysteresisC()),
				Map.entry(Margin.MIDPOINT_VOLTAGE, config.midpointVoltageClearHysteresisV())));
	}

	static AlarmLifecyclePolicy fromSettings(AlarmProcessorSettings settings) {
		var margins = new EnumMap<Alarm, Double>(Alarm.class);
		settings.recoveryMargins().forEach((margin, value) -> margins.put(margin.alarm(), value));
		return create(settings.clearSamples(), margins);
	}

	private static AlarmLifecyclePolicy create(int clearSamples, Map<Alarm, Double> margins) {
		var rules = new EnumMap<Alarm, Rule>(Alarm.class);
		for (var alarm : Alarm.values()) {
			var unit = switch (alarm) {
			case LOW_CELL_VOLTAGE, HIGH_CELL_VOLTAGE, CELL_RESISTANCE,
					FLOAT_CHARGE_OVERCURRENT, CHARGE_OVERCURRENT -> HysteresisUnit.THRESHOLD_FRACTION;
			default -> HysteresisUnit.ABSOLUTE;
			};
			double margin = margins.getOrDefault(alarm, 0.0);
			validateHysteresis(margin);
			double normalized = unit == HysteresisUnit.THRESHOLD_FRACTION ? margin / 100.0 : margin;
			int raiseSamples = alarm == Alarm.SENSOR_MODULE_FAILURE ? 1 : 3;
			rules.put(alarm, new Rule(raiseSamples, clearSamples, normalized, unit, false));
		}
		return new AlarmLifecyclePolicy(rules);
	}

	private static void validateHysteresis(double value) {
		if (!Double.isFinite(value) || value < 0) {
			throw new IllegalArgumentException("Alarm hysteresis must be finite and non-negative");
		}
	}

	public Rule rule(Alarm alarm) {
		return this.rules.get(alarm);
	}

	public Map<Alarm, Rule> rules() {
		return this.rules;
	}
}
