package io.openems.edge.bms.service.calculation.model;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** Immutable typed restart state. Baseline selection is a business relationship. */
public record SocEstimatorCheckpoint(int schemaVersion, String stringKey, int cellCount, UUID sourceGeneration,
		long sourceSequence, long measurementTimestamp, BaselineSelection baseline, Map<Integer, CellState> cells) {

	public static final int CURRENT_SCHEMA_VERSION = 2;

	public SocEstimatorCheckpoint {
		cells = cells == null ? Map.of() : Map.copyOf(cells);
	}

	/** Selection time also fences same-result republish and A -> B -> A. No hash or curve-version ID. */
	public record BaselineSelection(long eventId, long processId, int attemptNumber, Instant selectedAt) {
		public BaselineSelection {
			if (eventId <= 0 || processId <= 0 || attemptNumber < 0 || selectedAt == null)
				throw new IllegalArgumentException("Incomplete active baseline selection");
		}

		/** RAM-only estimator reset key; never serialized into a database column. */
		public String estimatorKey() {
			return this.eventId + ":" + this.processId + ":" + this.attemptNumber + ":" + this.selectedAt;
		}
	}

	public record CellState(double socPct, Long currentMeasuredAt) {
	}
}
