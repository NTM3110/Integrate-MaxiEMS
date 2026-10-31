package io.openems.edge.bms.controllers.monitoring;

/** Configurable alarm thresholds applied by the monitoring evaluator. */
public record BmsMonitoringPolicy(int snapshotFreshnessSeconds, double cellVoltageDeviationFraction,
		double batteryVoltageLowV, double batteryVoltageHighV, double resistanceBaselineMultiplier,
		double cellTemperatureAboveAverageC, double cellTemperatureAboveAmbientC,
		double floatCurrentBaselineMultiplier, double chargeOvercurrentCapacityFraction,
		double lowSocPct, double highAmbientTemperatureC, double midpointImbalanceV,
		double currentDeadbandA, double floatVoltageToleranceV, int modeStableSeconds, double highCellDeviationFraction, long alarmPolicyVersion, double ratedCapacityAh) {

    /** Compatibility constructor for ConfigAdmin and existing callers. */
    public BmsMonitoringPolicy(int freshness, double deviation, double lowV, double highV, double resistance,
            double tempAverage, double tempAmbient, double floatMultiplier, double chargeFraction, double soc,
            double ambient, double midpoint, double deadband, double floatTolerance, int stableSeconds) {
        this(freshness, deviation, lowV, highV, resistance, tempAverage, tempAmbient, floatMultiplier, chargeFraction,
                soc, ambient, midpoint, deadband, floatTolerance, stableSeconds, 0.10, 0, Double.NaN);
    }
    public BmsMonitoringPolicy with(io.openems.edge.bms.service.monitoring.model.AlarmPolicy value,double capacityAh) {
        var p=value.policy();
        return new BmsMonitoringPolicy(snapshotFreshnessSeconds, p.lowCellDeviationFraction(), p.batteryVoltageLowV(),
                p.batteryVoltageHighV(), p.resistanceBaselineMultiplier(), p.cellTemperatureAboveAverageC(),
                p.cellTemperatureAboveAmbientC(), p.floatCurrentBaselineMultiplier(), p.chargeOvercurrentCapacityFraction(),
                p.lowSocPct(), p.highAmbientTemperatureC(), p.midpointImbalanceV(), currentDeadbandA,
                floatVoltageToleranceV, modeStableSeconds, p.highCellDeviationFraction(),value.version(),capacityAh);
    }
	public static BmsMonitoringPolicy defaults() {
		return new BmsMonitoringPolicy(60, 0.15, 200.0, 242.0, 1.25, 4.0, 6.0, 3.0, 0.20, 70.0, 40.0, 2.0,
				0.2, 1.0, 60, 0.10, 0, Double.NaN);
	}
}
