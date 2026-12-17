package io.openems.edge.bms.service.calculation.model;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** Immutable typed restart state. Baseline selection is a business relationship. */
public record SocEstimatorCheckpoint(int schemaVersion, String stringKey, int cellCount, UUID sourceGeneration,
		long sourceSequence, long measurementTimestamp, BaselineSelection baseline, Map<Integer, CellState> cells,
		Long configVersionId) {

	public SocEstimatorCheckpoint(int schemaVersion, String stringKey, int cellCount, UUID sourceGeneration,
			long sourceSequence, long measurementTimestamp, BaselineSelection baseline, Map<Integer, CellState> cells) {
		this(schemaVersion, stringKey, cellCount, sourceGeneration, sourceSequence, measurementTimestamp, baseline,
				cells, null);
	}

	/** Version 2 could contain SoC accumulated under a different TC sign convention. */
	public static final int CURRENT_SCHEMA_VERSION = 3;

	public SocEstimatorCheckpoint {
		cells = cells == null ? Map.of() : Map.copyOf(cells);
	}

	/** Selection epoch identifies the R3 selection; legacy checkpoints carry the selection time. */
	public record BaselineSelection(long eventId, long processId, int attemptNumber, Instant selectedAt, Long epoch) {
		public BaselineSelection(long eventId, long processId, int attemptNumber, Instant selectedAt) {
			this(eventId, processId, attemptNumber, selectedAt, null);
		}

		public BaselineSelection {
			if (eventId <= 0 || processId <= 0 || attemptNumber < 0 || selectedAt == null)
				throw new IllegalArgumentException("Incomplete active baseline selection");
		}

		/** RAM-only estimator reset key; never serialized into a database column. */
		public String estimatorKey() {
			var selection = this.eventId + ":" + this.processId + ":" + this.attemptNumber + ":" + this.selectedAt;
			return this.epoch == null ? selection : selection + ":" + this.epoch;
		}
	}

	public record CellState(double socPct, Long currentMeasuredAt) {
	}
}
