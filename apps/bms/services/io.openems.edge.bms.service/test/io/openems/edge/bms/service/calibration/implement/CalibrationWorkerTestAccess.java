package io.openems.edge.bms.service.calibration.implement;

import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.WorkerEvent;
import io.openems.edge.bms.service.calibration.model.CalibrationMeasurement;
import io.openems.edge.bms.service.calibration.model.CalibrationStageEvaluation;

/** Test bridge to the real worker dispatcher without widening the production API. */
public final class CalibrationWorkerTestAccess {
	private CalibrationWorkerTestAccess() { }
	public static CalibrationStageEvaluation<?> evaluate(WorkerEvent owner,CalibrationMeasurement measurement,long nowMillis) {
		return CalibrationEventWorker.evaluate(owner,measurement,nowMillis);
	}
}
