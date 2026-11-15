package io.openems.edge.bms.service.monitoring.model;

/** Immutable projection of the process policy that can affect live monitoring. */
public record ActiveCalibrationContext(Long calibrationEventId, Long calibrationStageId,
		Long calibrationProcessId, String eventType, String stageType, String processType,
		Double chargeCurrentLimitA, Integer processAttemptNumber) {

	public ActiveCalibrationContext(Long calibrationEventId, Long calibrationStageId, Long calibrationProcessId,
			String eventType, String stageType, String processType, Double chargeCurrentLimitA) {
		this(calibrationEventId, calibrationStageId, calibrationProcessId, eventType, stageType, processType,
				chargeCurrentLimitA, null);
	}

	public static ActiveCalibrationContext none() {
		return new ActiveCalibrationContext(null, null, null, null, null, null, null);
	}

	public boolean active() {
		return this.calibrationEventId != null;
	}
}
