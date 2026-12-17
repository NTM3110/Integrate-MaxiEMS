package io.openems.edge.bms.controllers.calculation.legacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class HuasuTcLegacySocTest {

	@Test
	public void chargingIncreasesSocAndTerminalVoltage() {
		var result = stepAtPredictedVoltage(20.0);
		assertTrue(result.SoC > 0.5);
		assertTrue(result.Vp < 0.0);
		assertTrue(result.y_pred > 2.0);
	}

	@Test
	public void dischargingDecreasesSocAndTerminalVoltage() {
		var result = stepAtPredictedVoltage(-20.0);
		assertTrue(result.SoC < 0.5);
		assertTrue(result.Vp > 0.0);
		assertTrue(result.y_pred < 2.0);
	}

	private static EKFSoC.Result stepAtPredictedVoltage(double tcCurrentA) {
		var ekf = new EKFSoC(1.0, 100.0, 1.8, 2.2, 0.001, 20_000.0, 0.0, 0.0001);
		ekf.setSoC(0.5);
		double soc = 0.5 + tcCurrentA / 360_000.0;
		double polarization = -tcCurrentA / 20_000.0;
		double resistance = 0.001;
		double voltage = 1.8 + soc * 0.4 - polarization + tcCurrentA * resistance;
		var result = ekf.step(voltage, tcCurrentA, 25.0, resistance);
		assertEquals(0.0, result.nu, 1e-12);
		assertEquals(soc, result.SoC, 1e-12);
		assertEquals(polarization, result.Vp, 1e-12);
		return result;
	}

	@Test
	public void resistanceTracksPositiveVoltageSlopeOverBothCurrentDirections() {
		var estimator = new R0Estimator(3, 0.0, 1.0, 0.001, 0.0001, 0.1, 1.0);
		for (double tcCurrentA : new double[] { -20.0, -10.0, 10.0, 20.0 }) {
			estimator.update(2.0 + tcCurrentA * 0.002, tcCurrentA);
		}
		assertEquals(0.002, estimator.getR0(), 1e-12);
	}

	@Test
	public void simpleSocUpdateUsesSameCurrentConvention() {
		var estimator = new SoCEngine(100.0, 1.8, 2.2);
		assertEquals(50.2, estimator.updatedSoC(50.0, 20.0, 3600.0), 1e-12);
		assertEquals(49.8, estimator.updatedSoC(50.0, -20.0, 3600.0), 1e-12);
	}
}
