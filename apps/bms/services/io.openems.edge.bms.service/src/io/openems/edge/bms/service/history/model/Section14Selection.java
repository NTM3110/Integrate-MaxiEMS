package io.openems.edge.bms.service.history.model;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Explicit selection facts; a poll alone is never a persistence reason. */
public record Section14Selection(List<Reason> reasons, State nextState, boolean dischargeEligible) {
	public Section14Selection { reasons = List.copyOf(reasons); }
	public enum Code {
		PERIODIC_30M, CURRENT_5M, CURRENT_ABOVE_0_1C, CURRENT_RESUMED,
		VOLTAGE_OUTSIDE_FLOAT_BAND, FLOAT_VOLTAGE_ALARM, DISCHARGING_30M, DISCHARGE_10AH, DISCHARGE_TEST_RESULT
	}
	public record Reason(Code code, long occurrenceNumber, Instant dueAt, Double thresholdValue,
			Double observedValue, Double referenceValue, Double milestoneAh) { }
	public record State(UUID generation, long sequence, Instant capturedAt, Instant nextPeriodicDueAt,
			Instant nextCurrentDueAt, long currentEpisode, long voltageEpisode, String currentPhase,
			boolean currentAbove, boolean voltageOutside, Instant currentExcursionStartedAt,
			Instant voltageExcursionStartedAt, Instant nextVoltageDueAt) {
		public static State empty() { return new State(null, -1, null, null, null, 0, 0, "UNKNOWN", false, false, null, null, null); }
	}
}
