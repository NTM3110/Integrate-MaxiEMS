package io.openems.edge.bms.service.calibration.implement.persistence;

import static org.junit.Assert.assertEquals;

import java.util.List;

import org.junit.Test;

import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ManualCompletionCriterion;

public class ManualCompletionAssessmentTest {

	@Test
	public void distinguishesUnknownStabilityFromARecordedCriteriaFailure() {
		var voltageWithinRange = new ManualCompletionCriterion("Float voltage", "V", 253.0, 252.0, 254.0, true);
		var voltageOutsideRange = new ManualCompletionCriterion("Float voltage", "V", 255.0, 252.0, 254.0, false);
		var stabilityNotMeasured = new ManualCompletionCriterion("Automatic stability duration", "min",
				null, 60.0, null, null);

		assertEquals("CRITERIA_MET", CalibrationEventStore.manualCompletionAssessment(List.of(voltageWithinRange)));
		assertEquals("CRITERIA_PARTIALLY_VERIFIED", CalibrationEventStore.manualCompletionAssessment(
				List.of(voltageWithinRange, stabilityNotMeasured)));
		assertEquals("CRITERIA_NOT_MET", CalibrationEventStore.manualCompletionAssessment(
				List.of(voltageOutsideRange, stabilityNotMeasured)));
	}
}
