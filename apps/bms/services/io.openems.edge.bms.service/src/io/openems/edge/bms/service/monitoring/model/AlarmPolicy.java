package io.openems.edge.bms.service.monitoring.model;

import java.time.Instant;

/** Immutable, typed per-string trigger policy; values are never JSON in PostgreSQL. */
public record AlarmPolicy(String stringKey, long version, Mode mode, Thresholds policy,
		Instant updatedAt, String updatedBy) {
	public enum Mode { DEFAULT, CUSTOM }
	public record Thresholds(double lowCellDeviationFraction,
			double highCellDeviationFraction,
			double batteryVoltageLowV,
			double batteryVoltageHighV,
			double resistanceBaselineMultiplier,
			double cellTemperatureAboveAverageC,
			double cellTemperatureAboveAmbientC,
			double floatCurrentBaselineMultiplier,
			double chargeOvercurrentCapacityFraction,
			double lowSocPct,
			double highAmbientTemperatureC,
			double midpointImbalanceV) {
		public Thresholds {
			double[] values = {lowCellDeviationFraction,highCellDeviationFraction,batteryVoltageLowV,batteryVoltageHighV,resistanceBaselineMultiplier,cellTemperatureAboveAverageC,cellTemperatureAboveAmbientC,floatCurrentBaselineMultiplier,chargeOvercurrentCapacityFraction,lowSocPct,highAmbientTemperatureC,midpointImbalanceV};
			for (double value : values) if (!Double.isFinite(value) || value < 0) {
				throw new IllegalArgumentException("Alarm thresholds must be finite and non-negative");
			}
			if (lowCellDeviationFraction >= 1 || highCellDeviationFraction >= 1
					|| batteryVoltageLowV >= batteryVoltageHighV || resistanceBaselineMultiplier < 1
					|| chargeOvercurrentCapacityFraction > 1 || lowSocPct > 100) {
				throw new IllegalArgumentException("Alarm thresholds are out of range");
			}
		}
		public static Thresholds defaults() {
			return new Thresholds(0.15, 0.1, 200.0, 242.0, 1.25, 4.0, 6.0, 3.0, 0.2, 70.0, 40.0, 2.0);
		}
	}
	public static AlarmPolicy defaults(String stringKey) {
		return new AlarmPolicy(stringKey, 0, Mode.DEFAULT, Thresholds.defaults(), null, null);
	}
}
