package io.openems.edge.bms.service.calibration.implement;

import java.util.ArrayList;
import java.util.List;

/** Audited persistence cadence for Initial Baseline discharge samples. */
public final class CalibrationDischargeSampling {

	public static final String WALL_CLOCK_SECONDS_PROPERTY = "dischargeSamplingIntervalSeconds";
	public static final int PERIODIC_WALL_CLOCK_SECONDS = 30;
	public static final int DEMO_PERIODIC_WALL_CLOCK_SECONDS = 2;

	private CalibrationDischargeSampling() {
	}

	/** Returns the persistence cadence selected by the authoritative event scale. */
	public static int wallClockSeconds(int demoTimeScaleFactor) {
		CalibrationDemoTimeScale.requireSupported(demoTimeScaleFactor);
		return demoTimeScaleFactor == CalibrationDemoTimeScale.DEMO_MINUTE_PER_SECOND
				? DEMO_PERIODIC_WALL_CLOCK_SECONDS : PERIODIC_WALL_CLOCK_SECONDS;
	}

	/** Milestones are spaced by five percent of the rated capacity, in Ah. */
	public static List<Double> ratedCapacityMilestones(double ratedCapacityAh, double previousAh, double usedAh) {
		if (!Double.isFinite(ratedCapacityAh) || ratedCapacityAh <= 0
				|| ratedCapacityAh * 0.05 == 0 || previousAh < 0 || !Double.isFinite(previousAh) || !Double.isFinite(usedAh) || usedAh <= previousAh) {
			return List.of();
		}
		double stepAh = ratedCapacityAh * 0.05;
		long previous = (long) Math.floor(previousAh / stepAh + 1e-9);
		long reached = (long) Math.floor(usedAh / stepAh + 1e-9);
		var result = new ArrayList<Double>();
		for (long ordinal = previous; ordinal < reached; ordinal++) {
			result.add((ordinal + 1) * stepAh);
		}
		return List.copyOf(result);
	}
}
