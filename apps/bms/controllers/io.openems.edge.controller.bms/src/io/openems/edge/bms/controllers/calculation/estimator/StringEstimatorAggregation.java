package io.openems.edge.bms.controllers.calculation.estimator;

/** String aggregation over finite, available cell estimates. */
public final class StringEstimatorAggregation {

	private StringEstimatorAggregation() {
	}

	public static Double averageValid(Double[] values) {
		double sum = 0;
		int count = 0;
		for (var value : values) {
			if (value == null || !Double.isFinite(value)) continue;
			sum += value;
			count++;
		}
		return count == 0 ? null : sum / count;
	}

	public static Double minimumValid(Double[] values) {
		Double minimum = null;
		for (var value : values) {
			if (value == null || !Double.isFinite(value)) continue;
			minimum = minimum == null ? value : Math.min(minimum, value);
		}
		return minimum;
	}
}
