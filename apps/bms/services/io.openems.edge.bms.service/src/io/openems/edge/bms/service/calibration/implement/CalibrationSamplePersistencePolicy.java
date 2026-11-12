package io.openems.edge.bms.service.calibration.implement;

import io.openems.edge.bms.service.calibration.model.CalibrationStageEvaluation;

import java.util.ArrayList;
import java.util.List;

import io.openems.edge.bms.service.calibration.model.CalibrationStageEvaluation.PersistenceReason;

/**
 * Decides whether an automatic evaluation merits a durable sample.  The worker
 * still evaluates every calculator snapshot; this policy only bounds the
 * expensive sample plus per-cell audit write.
 */
public final class CalibrationSamplePersistencePolicy {

	private CalibrationSamplePersistencePolicy() {
	}

	public static List<PersistenceReason> reasonsToPersist(
			CalibrationStageEvaluation<?> evaluation, long evaluatedAtMillis, Long lastPersistedAtMillis,
			boolean qualityChanged, CalibrationProcessDefinition.SamplingPolicy samplingPolicy,
			int persistenceIntervalSeconds) {
		if (samplingPolicy == CalibrationProcessDefinition.SamplingPolicy.NONE) return List.of();
		if (samplingPolicy == CalibrationProcessDefinition.SamplingPolicy.FINAL_SNAPSHOT) {
			return evaluation.persistenceReasons().contains(PersistenceReason.FINAL_SNAPSHOT)
					? List.of(PersistenceReason.FINAL_SNAPSHOT) : List.of();
		}
		if (evaluation.persistenceReasons().isEmpty()) return List.of();
		// Evaluation cadence updates bounded runtime only. Full historical evidence is
		// selected by an endpoint/final result or the section-14 10 Ah selector.
		var reasons = new ArrayList<PersistenceReason>();
		for (var reason : evaluation.persistenceReasons()) {
			boolean include = switch (reason) {
			case PERIODIC_SAMPLE, QUALITY_CHANGE, CURRENT_PEAK, DOD_MILESTONE_5_PERCENT -> false;
			case START_SNAPSHOT, CUTOFF_BRACKET, FINAL_SNAPSHOT, DISCHARGE_10AH, RATED_CAPACITY_MILESTONE, TARGET_DOD, CUTOFF, SAFETY_FLOOR -> true;
			};
			if (include && !reasons.contains(reason)) reasons.add(reason);
		}
		return List.copyOf(reasons);
	}
}
