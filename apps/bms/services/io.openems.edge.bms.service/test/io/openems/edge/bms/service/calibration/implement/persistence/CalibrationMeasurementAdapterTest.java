package io.openems.edge.bms.service.calibration.implement.persistence;

import static org.junit.Assert.*;

import java.util.Map;
import java.util.UUID;

import org.junit.Test;

import io.openems.edge.bms.service.calibration.implement.CalibrationTestFixtures;
import io.openems.edge.bms.service.calibration.model.CalibrationMeasurement;
import io.openems.edge.bms.service.discharge.model.DischargeCurrentDirection;

public class CalibrationMeasurementAdapterTest {
	@Test public void tenAhRecordsActualMeanWithoutConfusingItWithATestMinimum() {
		var config=CalibrationTestFixtures.initial(DischargeCurrentDirection.POSITIVE);
		var measured=CalibrationTestFixtures.measurement(config,1,CalibrationTestFixtures.BASE_TIME,10,25,2.1,2.0,1.9);
		var record=CalibrationMeasurementAdapter.tenAh(UUID.randomUUID(),measured,"VALID");
		assertEquals(94,record.values().batterySohAveragePct(),0);assertNull(record.values().minimumCellSohPct());assertNull(record.values().minimumSohCellIndex());
		assertEquals(10,record.values().batteryCurrentA(),0);assertEquals(3,record.cells().size());
	}
	@Test public void baselineEvidenceStillSuppressesTransientEstimates() {
		var config=CalibrationTestFixtures.initial(DischargeCurrentDirection.POSITIVE);
		var measured=CalibrationTestFixtures.measurement(config,1,CalibrationTestFixtures.BASE_TIME,10,25,2.1,2.0,1.9);
		var record=CalibrationMeasurementAdapter.from(UUID.randomUUID(),measured,"VALID",false);
		assertNull(record.values().batterySohAveragePct());assertNull(record.values().batterySocPct());assertNull(record.cells().get(0).sohPct());
	}
	@Test public void completedTestWithoutFrozenCellBasisHasExplicitUnavailableResultRatherThanIrEstimate() {
		var config=CalibrationTestFixtures.initial(DischargeCurrentDirection.POSITIVE);
		var measured=CalibrationTestFixtures.measurement(config,1,CalibrationTestFixtures.BASE_TIME,10,25,1.8,1.8,1.8);
		var record=CalibrationMeasurementAdapter.testResultWithoutFrozenCellReference(UUID.randomUUID(),measured,"VALID");
		assertNull(record.values().batterySohAveragePct());assertNull(record.values().minimumCellSohPct());assertNull(record.values().minimumSohCellIndex());
		assertTrue(record.cells().stream().allMatch(cell->cell.sohPct()==null));assertEquals("PARTIAL",record.context().qualityCode());
		assertEquals("UNAVAILABLE_NO_FROZEN_CELL_REFERENCE",record.context().sohMethod());assertTrue(record.context().stringWarning().contains("UNAVAILABLE"));
		assertEquals(10,record.values().batteryCurrentA(),0);assertEquals(1.8,record.cells().get(0).voltageV(),0);
	}
	@Test public void estimatorMethodAndCellTimestampArePreservedInsteadOfInvented() {
		var config=CalibrationTestFixtures.initial(DischargeCurrentDirection.POSITIVE);
		var old=CalibrationTestFixtures.measurement(config,1,CalibrationTestFixtures.BASE_TIME,10,25,2.1,2.0,1.9);
		var cell=new CalibrationMeasurement.Cell(1,2.1,25d,1000,90d,80d,1000d,null,"COULOMB_COUNTING","ACTUAL_CAPACITY_METHOD",old.capturedAt(),"FRESH");
		var measured=new CalibrationMeasurement(old.snapshotGeneration(),old.snapshotSequence(),old.capturedAt(),old.configuredCellCount(),old.ambientTemperatureC(),old.rawCurrentA(),old.domainCurrentA(),old.currentMeasuredAt(),old.currentQuality(),old.currentWarning(),old.currentDirection(),old.mappingVersion(),old.stringSocPct(),old.stringSohPct(),old.stringVoltageV(),old.midpointVoltageV(),old.averageVoltageV(),old.averageTemperatureC(),old.averageResistanceUohm(),Map.of(1,cell),old.stringWarning(),"COULOMB_COUNTING","ACTUAL_CAPACITY_METHOD");
		var record=CalibrationMeasurementAdapter.tenAh(UUID.randomUUID(),measured,"VALID");
		assertEquals("ACTUAL_CAPACITY_METHOD",record.context().sohMethod());assertEquals("ACTUAL_CAPACITY_METHOD",record.cells().get(0).sohMethod());assertEquals(Long.valueOf(old.capturedAt()),record.cells().get(0).measuredAtEpochMs());
	}
}
