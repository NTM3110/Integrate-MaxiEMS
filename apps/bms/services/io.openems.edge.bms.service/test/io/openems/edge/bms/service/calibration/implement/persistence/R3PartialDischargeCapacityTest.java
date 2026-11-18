package io.openems.edge.bms.service.calibration.implement.persistence;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.util.List;
import java.util.Map;

import org.junit.Test;

import io.openems.edge.bms.service.calibration.implement.persistence.R3PartialDischargeCapacity.Point;
import io.openems.edge.bms.service.calibration.implement.persistence.R3PartialDischargeCapacity.Status;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.CellSample;

public class R3PartialDischargeCapacityTest {

	@Test
	public void interpolatesRemainingCapacityAndUsesLimitingCell() {
		var firstCurve = List.of(new Point(2.4, 0, false), new Point(2.2, 40, false), new Point(1.8, 100, true));
		var secondCurve = List.of(new Point(2.4, 0, false), new Point(2.2, 25, false), new Point(1.8, 80, true));

		var result = R3PartialDischargeCapacity.estimate(42L, 101, 2, 42.,
				List.of(cell(2, 2.0, "VALID"), cell(1, 2.1, "FRESH")), Map.of(1, firstCurve, 2, secondCurve));

		assertEquals("FROZEN_BASELINE_VOLTAGE_V1", result.method());
		assertEquals(Status.ESTIMATED, result.status());
		assertEquals(Long.valueOf(42L), result.baselineRunId());
		assertEquals(101L, result.sampleId());
		assertEquals(Integer.valueOf(2), result.limitingCellIndex());
		assertEquals(27.5, result.remainingCapacityAh(), 1e-9);
		assertEquals(86.875, result.minimumEstimatedSohPct(), 1e-9);
	}

	@Test
	public void acceptsExactMatchesAtDescendingCurvePointsAndCutoff() {
		var curve = List.of(new Point(2.4, 0, false), new Point(2.2, 40, false), new Point(1.8, 100, true));
		assertEquals(60, estimate(2.2, curve).remainingCapacityAh(), 1e-9);
		assertEquals(0, estimate(1.8, curve).remainingCapacityAh(), 1e-9);
	}

	@Test
	public void acceptsUniqueDescendingMatchDespiteUnrelatedVoltageRecovery() {
		var curve = List.of(new Point(2.3, 0, false), new Point(2.4, 5, false), new Point(2.2, 40, false),
				new Point(1.8, 100, true));
		assertEquals(30, estimate(2.0, curve).remainingCapacityAh(), 1e-9);
	}

	@Test
	public void rejectsOutsideCurveAndAmbiguousOrMissingPoints() {
		var normal = List.of(new Point(2.4, 0, false), new Point(1.8, 100, true));
		assertInsufficient(estimate(2.5, normal));
		assertInsufficient(estimate(1.7, normal));
		assertInsufficient(estimate(2.2, List.of(new Point(2.4, 0, false), new Point(2.2, 40, false),
				new Point(2.2, 60, false), new Point(1.8, 100, true))));
		assertInsufficient(estimate(2.15, List.of(new Point(2.4, 0, false), new Point(2.1, 40, false),
				new Point(2.3, 60, false), new Point(1.8, 100, true))));
		assertInsufficient(estimate(2.0, List.of(new Point(2.4, 0, false), new Point(1.8, 100, false))));
		assertInsufficient(estimate(2.0, List.of(new Point(2.4, 100, false), new Point(1.8, 100, true))));
		assertInsufficient(estimate(2.0, List.of(new Point(1.8, 100, true))));
	}

	@Test
	public void neverReportsAStringEstimateFromAnIncompleteOrInvalidCellSet() {
		var curve = List.of(new Point(2.4, 0, false), new Point(1.8, 100, true));
		var curves = Map.of(1, curve, 2, curve);
		assertInsufficient(R3PartialDischargeCapacity.estimate(42L, 101, 2, 42.,
				List.of(cell(1, 2.2, "VALID"), cell(2, 2.2, "UNAVAILABLE")), curves));
		assertInsufficient(R3PartialDischargeCapacity.estimate(42L, 101, 2, 42.,
				List.of(cell(1, 2.2, "VALID")), curves));
		assertInsufficient(R3PartialDischargeCapacity.estimate(42L, 101, 2, 42.,
				List.of(cell(1, 2.2, "VALID"), cell(1, 2.25, "VALID")), curves));
		assertInsufficient(R3PartialDischargeCapacity.estimate(42L, 101, 2, 42.,
				List.of(cell(1, 2.2, "VALID"), cell(2, 2.2, "VALID")), Map.of(1, curve)));
		assertInsufficient(R3PartialDischargeCapacity.estimate(42L, 101, 2, null,
				List.of(cell(1, 2.2, "VALID"), cell(2, 2.2, "VALID")), curves));
	}

	private static CellSample cell(int index, double voltage, String quality) {
		return new CellSample(index, voltage, null, null, null, null, null, null, quality, null);
	}

	private static R3PartialDischargeCapacity.Estimate estimate(double voltage, List<Point> curve) {
		return R3PartialDischargeCapacity.estimate(42L, 101, 1, 42., List.of(cell(1, voltage, "VALID")),
				Map.of(1, curve));
	}

	private static void assertInsufficient(R3PartialDischargeCapacity.Estimate result) {
		assertEquals(Status.INSUFFICIENT_EVIDENCE, result.status());
		assertNull(result.remainingCapacityAh());
		assertNull(result.limitingCellIndex());
		assertNull(result.minimumEstimatedSohPct());
	}
}
