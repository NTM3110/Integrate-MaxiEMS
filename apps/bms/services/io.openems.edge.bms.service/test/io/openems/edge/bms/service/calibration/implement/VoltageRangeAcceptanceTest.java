package io.openems.edge.bms.service.calibration.implement;

import static org.junit.Assert.*;

import org.junit.Test;
import com.google.gson.Gson;
import io.openems.edge.bms.service.calibration.model.*;
import io.openems.edge.bms.service.calibration.implement.monitors.*;
import io.openems.edge.bms.service.discharge.model.DischargeCurrentDirection;

/** Range policies are event snapshots; old snapshots retain their original semantics. */
public class VoltageRangeAcceptanceTest {
	private static final Gson GSON = new Gson();

	static CalibrationEventConfiguration range(double floating, double boosting) {
		var json = GSON.toJsonTree(CalibrationTestFixtures.initial(DischargeCurrentDirection.POSITIVE)).getAsJsonObject();
		json.addProperty("floatVoltageTolerancePerCellV", floating);
		json.addProperty("boostVoltageTolerancePerCellV", boosting);
		json.addProperty("floatStableDurationMinutes", 1);
		return GSON.fromJson(json, CalibrationEventConfiguration.class);
	}

	@Test public void boostIncludesBothCompensatedBoundsAndRejectsEitherOutsideIncludingRecovery() {
		var config = range(0.1, 0.1);
		for (var stage : new CalibrationStageType[] { CalibrationStageType.INITIAL_CHARGE, CalibrationStageType.RECHARGE }) {
			for (double temperature : new double[] {15, 25, 35}) {
				double target = CalibrationCalculations.temperatureTargets(config, temperature).boostStringVoltageV() / config.cellCount();
				for (double delta : new double[] {-0.10001, -0.1, 0, 0.1, 0.10001}) {
					var monitor = new ChargeStageMonitor();
					var first = CalibrationTestFixtures.measurement(config, 1, CalibrationTestFixtures.BASE_TIME, -10, temperature, target, target, target);
					var observed = monitor.evaluate(config, stage, first, null, first.capturedAt());
					var next = CalibrationTestFixtures.measurement(config, 2, first.capturedAt()+1000, -10, temperature, target+delta, target+delta, target+delta);
					var result = monitor.evaluate(config, stage, next, observed.checkpoint(), next.capturedAt());
					assertEquals("Boost " + stage + " temperature="+temperature+" delta="+delta,
						Math.abs(delta) <= 0.1, result.recommendation() == CalibrationStageEvaluation.Recommendation.READY_TO_COMPLETE);
				}
			}
		}
	}

	@Test public void floatUsesPerCellBandAndKeepsItThroughProcessPolicyOverride() {
		var config = range(0.1, 0.1).withFloatStablePolicy(1, 0.001, 0, 0.1);
		assertEquals(0.3, config.effectiveFloatVoltageToleranceV(), 1e-9);
		for (var stage : new CalibrationStageType[] { CalibrationStageType.INITIAL_CHARGE, CalibrationStageType.RECHARGE }) {
			for (double temperature : new double[] {15, 25, 35}) {
				double target = CalibrationCalculations.temperatureTargets(config, temperature).floatStringVoltageV()/config.cellCount();
				for (double delta : new double[] {-0.10001, -0.1, 0.1, 0.10001}) {
					var monitor = new FloatChargeStageMonitor();
					var first = CalibrationTestFixtures.measurement(config, 1, CalibrationTestFixtures.BASE_TIME, -0.05, temperature, target+delta,target+delta,target+delta);
					var observed = monitor.evaluate(config, stage, first, null, first.capturedAt());
					var next = CalibrationTestFixtures.measurement(config, 2, first.capturedAt()+60_000, -0.05, temperature, target+delta,target+delta,target+delta);
					var result = monitor.evaluate(config, stage, next, observed.checkpoint(), next.capturedAt());
					assertEquals(Math.abs(delta)<=0.1, result.recommendation()==CalibrationStageEvaluation.Recommendation.READY_TO_COMPLETE);
				}
			}
		}
	}

	@Test public void legacySnapshotRetainsUnboundedBoostAndStringFloatTolerance() {
		var config = CalibrationTestFixtures.initial(DischargeCurrentDirection.POSITIVE);
		assertNull(config.boostVoltageTolerancePerCellV());
		assertEquals(1, config.effectiveFloatVoltageToleranceV(), 0);
		var monitor = new ChargeStageMonitor();
		var first = CalibrationTestFixtures.measurement(config, 1, CalibrationTestFixtures.BASE_TIME, -10,25,2.8,2.8,2.8);
		var checkpoint = monitor.evaluate(config,CalibrationStageType.INITIAL_CHARGE,first,null,first.capturedAt()).checkpoint();
		var next = CalibrationTestFixtures.measurement(config,2,first.capturedAt()+1000,-10,25,2.8,2.8,2.8);
		assertEquals(CalibrationStageEvaluation.Recommendation.READY_TO_COMPLETE, monitor.evaluate(config,CalibrationStageType.INITIAL_CHARGE,next,checkpoint,next.capturedAt()).recommendation());
	}

	@Test public void rejectsInvalidBoundsAndAllowsZeroTolerance() {
		assertNotNull(range(0,0));
		for (double invalid : new double[] {-0.1, 2.3, Double.NaN, Double.POSITIVE_INFINITY}) {
			assertThrows(RuntimeException.class, () -> range(invalid,0.1));
		}
	}
}
