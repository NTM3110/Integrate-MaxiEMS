package io.openems.edge.bms.controllers.calculation;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.CompletedBatch;
import io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.Outcome;

import org.junit.Test;

import io.openems.edge.bms.drivers.huasu.ta.BmsHuasuTa;
import io.openems.edge.bms.drivers.huasu.tc.BmsHuasuTc;
import io.openems.edge.bms.drivers.huasu.tc.BmsHuasuTcImpl;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.EstimatorProvenance;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.EstimatorQuality;
import io.openems.edge.bms.service.calibration.model.InitialBaselineReferenceDataset;
import io.openems.edge.bms.service.maintenance.contracts.TcCurrentOffsetService;
import io.openems.edge.bms.service.monitoring.model.BmsCurrentDirectionMapping;
import io.openems.edge.common.channel.value.Value;
import io.openems.edge.common.component.ComponentManager;

public class ControllerBmsHuasuTcBulkCreatorSnapshotTest {
	@Test
	public void allFailedBatchIsAcknowledgedOnceAfterCalculation() throws Exception {
		var controller = spy(new ControllerBmsHuasuTcBulkCreatorImpl());
		var config = mock(Config.class);
		when(config.stringId()).thenReturn("1");
		when(config.modbusId()).thenReturn("modbus0");
		when(config.numberOfCells()).thenReturn(1);
		var manager = mock(ComponentManager.class);
		var bridge = mock(io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.class);
		var batch = new CompletedBatch("generation", 7, 1000, 2000,
				Map.of("bmsHuasuTa-str1-cell1", Outcome.FAILED, "bmsHuasuTc-str1", Outcome.FAILED));
		when(manager.getComponent("modbus0")).thenReturn(bridge);
		when(manager.getComponent("bmsHuasuTa-str1-cell1")).thenReturn(mock(io.openems.edge.bms.drivers.huasu.ta.BmsHuasuTa.class));
		when(manager.getComponent("bmsHuasuTc-str1")).thenReturn(mock(io.openems.edge.bms.drivers.huasu.tc.BmsHuasuTc.class));
		when(bridge.getCompletedBatch()).thenReturn(batch);
		when(bridge.acknowledgeProcessed("generation", 7)).thenReturn(true);
		setField(controller, "config", config);
		setField(controller, "componentManager", manager);
		org.mockito.Mockito.doAnswer(call -> {
			assertFalse("Gate must remain closed while the first calculation is in progress", controller.firstAcquisitionBatchComplete());
			return null;
		}).when(controller).calculateNow(batch);

		controller.run();
		controller.run();

		verify(controller, times(1)).calculateNow(batch);
		assertTrue(controller.firstAcquisitionBatchComplete());
		verify(bridge, times(1)).acknowledgeProcessed("generation", 7);
	}
	@Test
	public void startupRequiresEveryConfiguredAttemptAfterActivationButDoesNotRequireSuccess() {
		var outcomes=new java.util.LinkedHashMap<String,Outcome>();
		outcomes.put("bmsHuasuTc-str1",Outcome.SUCCESS);
		outcomes.put("bmsHuasuTa-str1-cell1",Outcome.FAILED);
		var partial=new CompletedBatch("new",1,1000,2000,outcomes);
		assertFalse(ControllerBmsHuasuTcBulkCreatorImpl.startupBatchReady(partial,"1",2,1000));
		outcomes.put("bmsHuasuTa-str1-cell2",Outcome.SKIPPED);
		assertFalse(ControllerBmsHuasuTcBulkCreatorImpl.startupBatchReady(new CompletedBatch("new",2,1000,2000,outcomes),"1",2,1000));
		outcomes.replaceAll((key,value)->Outcome.FAILED);
		var failed=new CompletedBatch("new",3,1000,2000,outcomes);
		assertTrue(ControllerBmsHuasuTcBulkCreatorImpl.startupBatchReady(failed,"1",2,1000));
		assertFalse(ControllerBmsHuasuTcBulkCreatorImpl.startupBatchReady(failed,"1",2,1001));
	}

	@Test
	public void preliminaryRegistrationBatchIsAcknowledgedWithoutCalculationOrOpeningStartupGate() throws Exception {
		var controller=spy(new ControllerBmsHuasuTcBulkCreatorImpl());var config=mock(Config.class);
		when(config.stringId()).thenReturn("1");when(config.numberOfCells()).thenReturn(2);when(config.modbusId()).thenReturn("modbus0");
		var manager=mock(ComponentManager.class);var bridge=mock(io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.class);
		var batch=new CompletedBatch("new",1,1000,2000,Map.of("bmsHuasuTc-str1",Outcome.SUCCESS,"bmsHuasuTa-str1-cell1",Outcome.SUCCESS));
		when(manager.getComponent("modbus0")).thenReturn(bridge);when(bridge.getCompletedBatch()).thenReturn(batch);when(bridge.acknowledgeProcessed("new",1)).thenReturn(true);
		setField(controller,"config",config);setField(controller,"componentManager",manager);
		controller.run();controller.run();
		assertNull(controller.latestSnapshot());assertFalse(controller.firstAcquisitionBatchComplete());
		verify(controller,times(0)).calculateNow(batch);verify(bridge,times(1)).acknowledgeProcessed("new",1);
		// Complete outcomes do not bypass missing configured OpenEMS components.
		var complete=new CompletedBatch("new",2,2000,3000,Map.of("bmsHuasuTc-str1",Outcome.FAILED,"bmsHuasuTa-str1-cell1",Outcome.FAILED,"bmsHuasuTa-str1-cell2",Outcome.FAILED));
		when(bridge.getCompletedBatch()).thenReturn(complete);when(bridge.acknowledgeProcessed("new",2)).thenReturn(true);
		controller.run();assertFalse(controller.firstAcquisitionBatchComplete());
		verify(controller,times(0)).calculateNow(complete);verify(bridge,times(1)).acknowledgeProcessed("new",2);

	}

	@Test
	public void onlySuccessfulSourcesAreFreshInACompletedBatch() {
		var batch = new CompletedBatch("generation", 1, 1000, 2000,
				Map.of("ta1", Outcome.SUCCESS, "ta2", Outcome.FAILED, "tc", Outcome.SKIPPED));
		assertTrue(ControllerBmsHuasuTcBulkCreatorImpl.sourceFreshInBatch(batch, "ta1", true));
		assertFalse(ControllerBmsHuasuTcBulkCreatorImpl.sourceFreshInBatch(batch, "ta2", false));
		assertFalse(ControllerBmsHuasuTcBulkCreatorImpl.sourceFreshInBatch(batch, "tc", false));
		assertFalse(ControllerBmsHuasuTcBulkCreatorImpl.sourceFreshInBatch(batch, "missing", false));
		assertTrue(ControllerBmsHuasuTcBulkCreatorImpl.sourceFreshInBatch(null, "ta1", false));
	}

	@Test
	@org.junit.jupiter.api.Test
	public void freshTcRefreshesFrameWhileFailedCellsKeepTheirOriginalAges() throws Exception {
		var controller = new ControllerBmsHuasuTcBulkCreatorImpl();
		controller.resetCalculationState();
		var config = mock(Config.class);
		when(config.stringId()).thenReturn("1");
		when(config.numberOfCells()).thenReturn(2);
		when(config.estimatorMode()).thenReturn("LEGACY");
		when(config.dischargeCurrentDirection()).thenReturn("POSITIVE");
		when(config.modbusId()).thenReturn(" modbus2, modbus0 ");
		setField(controller, "config", config);
		var offsets = mock(TcCurrentOffsetService.class);
		when(offsets.offsetRaw("modbus2")).thenReturn(-5);
		setField(controller, "tcCurrentOffsetService", offsets);

		var manager = mock(ComponentManager.class);
		var tc = mock(BmsHuasuTcImpl.class);
		when(tc.id()).thenReturn("bmsHuasuTc-str1");
		when(tc.getUnitId()).thenReturn(TcCurrentOffsetService.TC_UNIT_ID);
		when(tc.getTcCurrentOffsetRaw()).thenReturn(null);
		var sampleTime = LocalDateTime.now().minusSeconds(5);
		var current = currentAt(4, sampleTime);
		when(tc.getStringCurrent()).thenReturn(current);
		when(tc.getAmbientTemperature()).thenReturn(new Value<Integer>(null, 245));
		when(manager.getComponent(tc.id())).thenReturn(tc);
		for (int cell = 1; cell <= 2; cell++) {
			var ta = mock(BmsHuasuTa.class);
			var id = "bmsHuasuTa-str1-cell" + cell;
			when(ta.id()).thenReturn(id);
			when(manager.getComponent(id)).thenReturn(ta);
		}
		setField(controller, "componentManager", manager);

		long oldCapture = measuredAt(current) - 120_000;
		var retainedCell = new BmsCalculationSnapshot.Cell(1, 2.2, 25.0, 1_800, null, null, null, null,
				null, null, oldCapture, BmsCalculationSnapshot.CellQuality.FRESH);
		var previous = new BmsCalculationSnapshot(UUID.randomUUID(), 1, oldCapture, 2, null, 0d, oldCapture,
				BmsCalculationSnapshot.CurrentQuality.FRESH, null, null, null, 2.2, null, 2.2, 25.0,
				1_800.0, 2.2, 1, 2.2, 1, 25.0, 1, 25.0, 1, 1_800, 1, 1_800, 1,
				Map.of(1, retainedCell), null);
		setField(controller, "latestSnapshot", previous);
		setField(controller, "lastSuccessfulCaptureAt", oldCapture);
		setField(controller, "snapshotGenerationStartedAt", oldCapture);

		var tcOnly = new CompletedBatch("generation", 2, 2_000, 3_000,
				Map.of(tc.id(), Outcome.SUCCESS, "bmsHuasuTa-str1-cell1", Outcome.FAILED,
						"bmsHuasuTa-str1-cell2", Outcome.FAILED));
		controller.calculateNow(tcOnly);

		var frame = controller.latestSnapshot();
		assertTrue(frame.capturedAt() >= measuredAt(current));
		assertEquals(Double.valueOf(-0.1), frame.stringCurrent());
		assertEquals(Double.valueOf(0.4), frame.rawTcCurrentA());
		assertEquals(Long.valueOf(measuredAt(current)), frame.currentMeasuredAt());
		verify(offsets).offsetRaw("modbus2");
		assertEquals(Double.valueOf(24.5), frame.ambientTemperature());
		assertEquals(BmsCalculationSnapshot.CurrentQuality.FRESH, frame.currentQuality());
		assertEquals(BmsCalculationSnapshot.CellQuality.RETAINED, frame.cells().get(1).quality());
		assertEquals(Long.valueOf(oldCapture), frame.cells().get(1).measuredAt());
		assertEquals(BmsCalculationSnapshot.CellQuality.UNAVAILABLE, frame.cells().get(2).quality());
		assertNull(frame.cells().get(2).measuredAt());
		assertNull(frame.stringVoltage());
		assertNull(controller.lastCalculationError());

		// An unchanged channel publication cannot advance the capture timestamp.
		controller.calculateNow(tcOnly);
		assertEquals(frame.capturedAt(), controller.latestSnapshot().capturedAt());
		assertEquals(BmsCalculationSnapshot.CurrentQuality.RETAINED, controller.latestSnapshot().currentQuality());
		assertNull(controller.latestSnapshot().ambientTemperature());

		var allFailed = new CompletedBatch("generation", 3, 3_000, 4_000,
				Map.of(tc.id(), Outcome.FAILED, "bmsHuasuTa-str1-cell1", Outcome.FAILED,
						"bmsHuasuTa-str1-cell2", Outcome.FAILED));
		controller.calculateNow(allFailed);
		assertEquals(frame.capturedAt(), controller.latestSnapshot().capturedAt());
		assertEquals(BmsCalculationSnapshot.CurrentQuality.COMMUNICATION_FAILED, controller.latestSnapshot().currentQuality());
		assertEquals("No usable TA/TC measurement", controller.lastCalculationError());

		when(tc.getUnitId()).thenReturn(207);
		when(tc.getStringCurrent()).thenReturn(currentAt(-123, sampleTime.plusSeconds(1)));
		controller.calculateNow(tcOnly);
		assertEquals(Double.valueOf(-12.3), controller.latestSnapshot().stringCurrent());

		when(tc.getUnitId()).thenReturn(TcCurrentOffsetService.TC_UNIT_ID);
		when(tc.getTcCurrentOffsetRaw()).thenReturn(7);
		when(tc.getStringCurrent()).thenReturn(currentAt(-3, sampleTime.plusSeconds(2)));
		controller.calculateNow(tcOnly);
		assertEquals(Double.valueOf(0.4), controller.latestSnapshot().stringCurrent());
		assertEquals(Double.valueOf(-0.3), controller.latestSnapshot().rawTcCurrentA());

		when(tc.getTcCurrentOffsetRaw()).thenReturn(-7);
		when(tc.getStringCurrent()).thenReturn(currentAt(3, sampleTime.plusSeconds(3)));
		controller.calculateNow(tcOnly);
		assertEquals(Double.valueOf(-0.4), controller.latestSnapshot().stringCurrent());
		assertEquals(Double.valueOf(0.3), controller.latestSnapshot().rawTcCurrentA());

		when(tc.getTcCurrentOffsetRaw()).thenReturn(0);
		when(tc.getStringCurrent()).thenReturn(currentAt(-4, sampleTime.plusSeconds(4)));
		controller.calculateNow(tcOnly);
		assertEquals(Double.valueOf(-0.4), controller.latestSnapshot().stringCurrent());
		assertEquals(Double.valueOf(-0.4), controller.latestSnapshot().rawTcCurrentA());
	}

	@Test
	public void freshCellsDoNotKeepMissingOrUnchangedAmbientValues() throws Exception {
		var controller = new ControllerBmsHuasuTcBulkCreatorImpl();
		controller.resetCalculationState();
		var config = mock(Config.class);
		when(config.stringId()).thenReturn("1");
		when(config.numberOfCells()).thenReturn(1);
		when(config.estimatorMode()).thenReturn("LEGACY");
		when(config.dischargeCurrentDirection()).thenReturn("POSITIVE");
		when(config.cellCapacityAh()).thenReturn(200);
		when(config.cellCutoffVoltage()).thenReturn(1.8);
		when(config.cellFloatVoltage()).thenReturn(2.3);
		when(config.ratedResistanceUohm()).thenReturn(1800);
		setField(controller, "config", config);
		var manager = mock(ComponentManager.class);
		var tc = mock(BmsHuasuTcImpl.class);
		when(tc.id()).thenReturn("bmsHuasuTc-str1");
		when(tc.getStringCurrent()).thenReturn(new Value<Integer>(null, 0));
		var ambient = new Value<Integer>(null, 250);
		when(tc.getAmbientTemperature()).thenReturn(ambient);
		when(manager.getComponent(tc.id())).thenReturn(tc);
		var ta = mock(BmsHuasuTa.class);
		when(ta.id()).thenReturn("bmsHuasuTa-str1-cell1");
		when(ta.getBatteryVoltage()).thenReturn(new Value<Integer>(null, 2200));
		when(ta.getBatteryTemperature()).thenReturn(new Value<Integer>(null, 250));
		when(ta.getBatteryInternalResistance()).thenReturn(new Value<Integer>(null, 1800));
		when(manager.getComponent(ta.id())).thenReturn(ta);
		setField(controller, "componentManager", manager);
		setField(controller, "snapshotGenerationStartedAt", measuredAt(ambient) - 1);
		var batch = new CompletedBatch("generation", 1, 1_000, 2_000,
				Map.of(tc.id(), Outcome.SUCCESS, ta.id(), Outcome.SUCCESS));

		controller.calculateNow(batch);
		assertEquals(Double.valueOf(25), controller.latestSnapshot().ambientTemperature());
		controller.calculateNow(batch);
		assertNull("An unchanged raw channel is not a fresh ambient reading", controller.latestSnapshot().ambientTemperature());
		assertEquals(BmsCalculationSnapshot.CellQuality.FRESH, controller.latestSnapshot().cells().get(1).quality());
		when(tc.getAmbientTemperature()).thenReturn(new Value<Integer>(null, null));
		controller.calculateNow(batch);
		assertNull(controller.latestSnapshot().ambientTemperature());
		assertEquals(Double.valueOf(2.2), controller.latestSnapshot().cells().get(1).voltage());
		assertTrue(controller.latestSnapshot().currentQuality() != BmsCalculationSnapshot.CurrentQuality.MISSING);
	}

	@Test
	public void calculatesAll168CellsFromOneCompletedBatch() throws Exception {
		var controller = new ControllerBmsHuasuTcBulkCreatorImpl();
		controller.resetCalculationState();
		var config = mock(Config.class);
		when(config.stringId()).thenReturn("1");
		when(config.numberOfCells()).thenReturn(168);
		when(config.estimatorMode()).thenReturn("LEGACY");
		when(config.dischargeCurrentDirection()).thenReturn("POSITIVE");
		when(config.cellCapacityAh()).thenReturn(200);
		when(config.cellCutoffVoltage()).thenReturn(1.0);
		when(config.cellFloatVoltage()).thenReturn(1.4);
		when(config.ratedResistanceUohm()).thenReturn(1800);
		setField(controller, "config", config);

		var manager = mock(ComponentManager.class);
		var outcomes = new LinkedHashMap<String, Outcome>();
		var tc = mock(BmsHuasuTcImpl.class);
		var tcId = "bmsHuasuTc-str1";
		when(tc.id()).thenReturn(tcId);
		var ambient = new Value<Integer>(null, 250);
		when(tc.getStringCurrent()).thenReturn(new Value<Integer>(null, 0));
		when(tc.getAmbientTemperature()).thenReturn(ambient);
		when(manager.getComponent(tcId)).thenReturn(tc);
		outcomes.put(tcId, Outcome.SUCCESS);
		for (var cell = 1; cell <= 168; cell++) {
			var ta = mock(BmsHuasuTa.class);
			var id = "bmsHuasuTa-str1-cell" + cell;
			when(ta.id()).thenReturn(id);
			when(ta.getBatteryVoltage()).thenReturn(new Value<Integer>(null, 1200));
			when(ta.getBatteryTemperature()).thenReturn(new Value<Integer>(null, 250));
			when(ta.getBatteryInternalResistance()).thenReturn(new Value<Integer>(null, 1800));
			when(manager.getComponent(id)).thenReturn(ta);
			outcomes.put(id, Outcome.SUCCESS);
		}
		setField(controller, "componentManager", manager);
		setField(controller, "snapshotGenerationStartedAt", measuredAt(ambient) - 1);
		controller.calculateNow(new CompletedBatch("generation", 1, 1_000, 2_000, outcomes));

		var snapshot = controller.latestSnapshot();
		assertNull(controller.lastCalculationError());
		assertEquals(168, snapshot.configuredCellCount());
		assertEquals(168, snapshot.cells().size());
		assertEquals(BmsCalculationSnapshot.CellQuality.FRESH, snapshot.cells().get(168).quality());
		assertEquals(201.6, snapshot.stringVoltage(), 0.001);
	}

	@Test
	public void scheduledCalculationUsesConfiguredTwoSecondSnapshotInterval() {
		assertTrue(ControllerBmsHuasuTcBulkCreatorImpl.shouldRunScheduledCalculation(0, 1_000, 2));
		assertFalse(ControllerBmsHuasuTcBulkCreatorImpl.shouldRunScheduledCalculation(1_000, 2_999, 2));
		assertTrue(ControllerBmsHuasuTcBulkCreatorImpl.shouldRunScheduledCalculation(1_000, 3_000, 2));
	}

	@Test
	public void resetStartsNewGenerationAndSequence() throws Exception {
		var controller = new ControllerBmsHuasuTcBulkCreatorImpl();
		controller.resetCalculationState();
		var firstGeneration = field(controller, "snapshotGeneration", UUID.class);
		setField(controller, "snapshotSequence", 9L);
		putMapField(controller, "calculatedSocValues", 1, 72d);
		putMapField(controller, "calculatedSohValues", 1, 90d);
		setField(controller, "calculatedStringSoc", 72d);
		setField(controller, "calculatedStringSoh", 90d);
		setField(controller, "lastCalculationError", "stale failure");

		controller.resetCalculationState();

		assertNotEquals(firstGeneration, field(controller, "snapshotGeneration", UUID.class));
		assertEquals(0L, field(controller, "snapshotSequence", Long.class).longValue());
		assertNull(controller.calculatedSoc(1));
		assertNull(controller.calculatedSoh(1));
		assertNull(controller.calculatedStringSoc());
		assertNull(controller.calculatedStringSoh());
		assertNull(controller.lastCalculationError());
	}

	private static void putMapField(Object target, String name, Object key, Object value) throws Exception {
		var declared = target.getClass().getDeclaredField(name);
		declared.setAccessible(true);
		var map = declared.get(target);
		map.getClass().getMethod("put", Object.class, Object.class).invoke(map, key, value);
	}

	@Test
	public void currentProvenanceDistinguishesFreshRetainedMissingAndFailed() {
		var freshValue = new Value<Integer>(null, 1234);
		var measuredAt = measuredAt(freshValue);
		var fresh = ControllerBmsHuasuTcBulkCreatorImpl.adaptCurrent(freshValue, false, null, measuredAt - 1, 0);

		assertEquals(Double.valueOf(123.4), fresh.current());
		assertEquals(Long.valueOf(measuredAt), fresh.measuredAt());
		assertEquals(BmsCalculationSnapshot.CurrentQuality.FRESH, fresh.quality());
		assertNull(fresh.warning());

		var retained = ControllerBmsHuasuTcBulkCreatorImpl.adaptCurrent(freshValue, false,
				snapshot(123.4, measuredAt), measuredAt - 1, 0);
		assertEquals(BmsCalculationSnapshot.CurrentQuality.RETAINED, retained.quality());
		assertEquals("CURRENT_VALUE_RETAINED", retained.warning());

		var missing = ControllerBmsHuasuTcBulkCreatorImpl.adaptCurrent(new Value<Integer>(null, null), false, null,
				measuredAt - 1, 0);
		assertNull(missing.current());
		assertNull(missing.measuredAt());
		assertEquals(BmsCalculationSnapshot.CurrentQuality.MISSING, missing.quality());
		assertEquals("CURRENT_DATA_UNAVAILABLE", missing.warning());
		var missingWithRetainedValue = ControllerBmsHuasuTcBulkCreatorImpl.adaptCurrent(
				new Value<Integer>(null, null), false, snapshot(123.4, measuredAt), measuredAt - 1, -17);
		assertEquals(Double.valueOf(123.4), missingWithRetainedValue.current());
		assertEquals(Long.valueOf(measuredAt), missingWithRetainedValue.measuredAt());
		assertEquals(BmsCalculationSnapshot.CurrentQuality.MISSING, missingWithRetainedValue.quality());

		var failed = ControllerBmsHuasuTcBulkCreatorImpl.adaptCurrent(new Value<Integer>(null, null), true,
				snapshot(123.4, measuredAt), measuredAt - 1, -17);
		assertEquals(Double.valueOf(123.4), failed.current());
		assertEquals(Long.valueOf(measuredAt), failed.measuredAt());
		assertEquals(BmsCalculationSnapshot.CurrentQuality.COMMUNICATION_FAILED, failed.quality());
		assertEquals("MODBUS_COMMUNICATION_FAILED", failed.warning());
	}

	@Test
	public void cellProvenanceRetainsOriginalTimeAndRecoversOnTheNextCompleteRead() {
		long measuredAt = 1_000L;
		var previousCell = new BmsCalculationSnapshot.Cell(1, 2.2, 25.0, 1_800, 70.0, 90.0, null, null,
				null, null, measuredAt, BmsCalculationSnapshot.CellQuality.FRESH);
		var previous = new BmsCalculationSnapshot(UUID.randomUUID(), 1, 2_000L, 1, 25.0, 0.0, 2_000L,
				BmsCalculationSnapshot.CurrentQuality.FRESH, null, 70.0, 90.0, 2.2, 1.1, 2.2, 25.0,
				1_800.0, 2.2, 1, 2.2, 1, 25.0, 1, 25.0, 1, 1_800, 1, 1_800, 1,
				Map.of(1, previousCell), null);

		var firstFailure = ControllerBmsHuasuTcBulkCreatorImpl.cellProvenance(previous, 1, 3_000L, false);
		assertEquals(Long.valueOf(measuredAt), firstFailure.measuredAt());
		assertEquals(BmsCalculationSnapshot.CellQuality.RETAINED, firstFailure.quality());

		var repeatedFailure = ControllerBmsHuasuTcBulkCreatorImpl.cellProvenance(previous, 1, 8_000L, false);
		assertEquals(Long.valueOf(measuredAt), repeatedFailure.measuredAt());
		assertEquals(BmsCalculationSnapshot.CellQuality.RETAINED, repeatedFailure.quality());

		var recovery = ControllerBmsHuasuTcBulkCreatorImpl.cellProvenance(previous, 1, 9_000L, true);
		assertEquals(Long.valueOf(9_000L), recovery.measuredAt());
		assertEquals(BmsCalculationSnapshot.CellQuality.FRESH, recovery.quality());

		var noHistory = ControllerBmsHuasuTcBulkCreatorImpl.cellProvenance(null, 1, 9_000L, false);
		assertNull(noHistory.measuredAt());
		assertEquals(BmsCalculationSnapshot.CellQuality.UNAVAILABLE, noHistory.quality());

		var incompleteCell = new BmsCalculationSnapshot.Cell(1, 2.2, null, 1_800, null, null, null, null,
				null, null, measuredAt, BmsCalculationSnapshot.CellQuality.RETAINED);
		var incompleteHistory = new BmsCalculationSnapshot(UUID.randomUUID(), 2, 2_000L, 1, 25.0, 0.0,
				2_000L, BmsCalculationSnapshot.CurrentQuality.FRESH, null, null, null, 2.2, 1.1, 2.2,
				25.0, 1_800.0, 2.2, 1, 2.2, 1, 25.0, 1, 25.0, 1, 1_800, 1, 1_800, 1,
				Map.of(1, incompleteCell), null);
		var incomplete = ControllerBmsHuasuTcBulkCreatorImpl.cellProvenance(incompleteHistory, 1, 10_000L, false);
		assertNull(incomplete.measuredAt());
		assertEquals(BmsCalculationSnapshot.CellQuality.UNAVAILABLE, incomplete.quality());
	}

	@Test
	public void preGenerationCurrentIsRetainedEvenWithoutPreviousSnapshot() {
		var value = new Value<Integer>(null, -500);
		var measuredAt = measuredAt(value);
		var provenance = ControllerBmsHuasuTcBulkCreatorImpl.adaptCurrent(value, false, null, measuredAt, 0);

		assertEquals(Double.valueOf(-50.0), provenance.current());
		assertEquals(Long.valueOf(measuredAt), provenance.measuredAt());
		assertEquals(BmsCalculationSnapshot.CurrentQuality.RETAINED, provenance.quality());
	}

	@Test
	public void midpointUsesRemainingFreshCellsInFirstHalf() {
		assertEquals(Double.valueOf(4.5), ControllerBmsHuasuTcBulkCreatorImpl.midpointVoltage(5,
				new Double[] { 2.2, 2.3, 2.4, 2.5, 2.6 }));
		assertNull(ControllerBmsHuasuTcBulkCreatorImpl.midpointVoltage(5, new Double[] { 2.2 }));
		assertEquals(Double.valueOf(2.2), ControllerBmsHuasuTcBulkCreatorImpl.midpointVoltage(4,
				new Double[] { 2.2, Double.NaN, 2.4, 2.5 }));
		assertNull(ControllerBmsHuasuTcBulkCreatorImpl.midpointVoltage(1, new Double[] { 2.2 }));
	}

	@Test
	public void missingAmbientNeverReusesPreviousTemperature() {
		assertNull(ControllerBmsHuasuTcBulkCreatorImpl.ambientTemperature(null));

		assertEquals(Double.valueOf(25.3),
				ControllerBmsHuasuTcBulkCreatorImpl.ambientTemperature(253));
	}

	@Test
	public void baselineAwareStartupWithNoReadyCellsKeepsStringEstimatesUnavailable() {
		var unavailable = new Double[] { null, null, null };
		assertNull(ControllerBmsHuasuTcBulkCreatorImpl.aggregateStringEstimate(
				unavailable, 3, true, null, true));
		assertNull(ControllerBmsHuasuTcBulkCreatorImpl.aggregateStringEstimate(
				unavailable, 3, true, null, false));

		var partial = new Double[] { null, 72d, 81d };
		assertEquals(Double.valueOf(76.5d), ControllerBmsHuasuTcBulkCreatorImpl.aggregateStringEstimate(
				partial, 3, true, null, true));
		assertEquals(Double.valueOf(72d), ControllerBmsHuasuTcBulkCreatorImpl.aggregateStringEstimate(
				partial, 3, true, null, false));
	}

	@Test
	public void legacyStartupDoesNotReusePreviousStringEstimateWithoutLiveCells() {
		var unavailable = new Double[] { null, null };
		assertNull(ControllerBmsHuasuTcBulkCreatorImpl.aggregateStringEstimate(
				unavailable, 2, false, 64d, true));
		assertNull(ControllerBmsHuasuTcBulkCreatorImpl.aggregateStringEstimate(
				unavailable, 2, false, 90d, false));
	}

	@Test
	public void estimatorReferenceIdentityAndFreshnessAreStrictAndDeterministic() {
		var now = Instant.parse("2026-09-10T00:00:00Z");
		var curve = new InitialBaselineReferenceDataset.CurveVersion(2, 60, 3, 1, 200, 180, 190,
				1, 1, "content", now);
		var dataset = new InitialBaselineReferenceDataset(42, UUID.randomUUID(), "str1", 1, 200, now, now,
				UUID.randomUUID(), curve, null, null, Map.of(), List.of(), List.of(), Map.of(), now);

		assertEquals("42:60:3:"+now, ControllerBmsHuasuTcBulkCreatorImpl.referenceIdentity(dataset));
		assertTrue(ControllerBmsHuasuTcBulkCreatorImpl.fresh(now, now.plusSeconds(120).toEpochMilli(), 120));
		assertFalse(ControllerBmsHuasuTcBulkCreatorImpl.fresh(now, now.plusSeconds(121).toEpochMilli(), 120));
		assertFalse(ControllerBmsHuasuTcBulkCreatorImpl.fresh(now.plusSeconds(1), now.toEpochMilli(), 120));
		assertEquals(20d, BmsCurrentDirectionMapping.NEGATIVE.toDomainCurrent(-20d), 0d);
		assertEquals(20d, BmsCurrentDirectionMapping.POSITIVE.toDomainCurrent(20d), 0d);
		assertEquals(-20d, BmsCurrentDirectionMapping.HUASU_TC.toDomainCurrent(20d), 0d);
	}

	@Test
	public void aggregateKeepsProvenanceFromTheExactPublishedCellSet() {
		var retained = new EstimatorProvenance("BASELINE_COULOMB_COUNTING", "PUBLISHED_BASELINE",
				EstimatorQuality.RETAINED, "retained cell", null);
		var fresh = new EstimatorProvenance("BASELINE_COULOMB_COUNTING", "PUBLISHED_BASELINE",
				EstimatorQuality.VALID, "fresh cell", null);
		var cells = Map.of(
				1, new BmsCalculationSnapshot.Cell(1, 2.1, 25d, 1_800, 70d, 80d, null,
						"MODBUS_COMMUNICATION_FAILED", retained, retained, 1L,
						BmsCalculationSnapshot.CellQuality.RETAINED),
				2, new BmsCalculationSnapshot.Cell(2, 2.2, 25d, 1_800, 75d, 85d, null, null, fresh, fresh,
						2L, BmsCalculationSnapshot.CellQuality.FRESH));

		var average = ControllerBmsHuasuTcBulkCreatorImpl.aggregateProvenance(75d, cells, true);
		assertEquals("CELL_AVERAGE", average.method());
		assertEquals("PUBLISHED_BASELINE", average.state());
		assertEquals(EstimatorQuality.VALID, average.quality());
		assertNull(ControllerBmsHuasuTcBulkCreatorImpl.aggregateProvenance(80d, cells, false));

		assertSame(fresh, ControllerBmsHuasuTcBulkCreatorImpl.aggregateProvenance(85d, cells, false));
	}

	@Test
	public void socAveragesInEveryModeWhileSohKeepsExistingAggregation() {
		var values = new Double[] { 60d, 90d, null, Double.NaN, Double.POSITIVE_INFINITY };
		for (var baselineAware : new boolean[] { true, false }) {
			assertEquals(Double.valueOf(75d), ControllerBmsHuasuTcBulkCreatorImpl.aggregateStringEstimate(
					values, 5, baselineAware, 99d, true));
			assertNull(ControllerBmsHuasuTcBulkCreatorImpl.aggregateStringEstimate(
					new Double[] { null, Double.NaN, Double.NEGATIVE_INFINITY }, 3, baselineAware, 99d, true));
		}
		assertEquals(Double.valueOf(60d), ControllerBmsHuasuTcBulkCreatorImpl.aggregateStringEstimate(
				values, 5, true, null, false));
		assertEquals(Double.valueOf(75d), ControllerBmsHuasuTcBulkCreatorImpl.aggregateStringEstimate(
				values, 5, false, null, false));
	}

	@Test
	public void averageProvenanceDoesNotBorrowMatchingCellsBaselineIdentity() {
		var identity = new BmsCalculationSnapshot.EstimatorReferenceIdentity(42L, 2L, 3L, 1, "hash");
		var baseline = new EstimatorProvenance("BASELINE_COULOMB_COUNTING", "PUBLISHED_BASELINE",
				EstimatorQuality.AUTHORITATIVE, "baseline", identity);
		var fallback = new EstimatorProvenance("VOLTAGE_FALLBACK", "NO_REFERENCE",
				EstimatorQuality.ESTIMATED, "fallback", null);
		var cells = Map.of(
				1, new BmsCalculationSnapshot.Cell(1, 2.1, 25d, 1_800, 60d, 80d, null, null, baseline, baseline),
				2, new BmsCalculationSnapshot.Cell(2, 2.1, 25d, 1_800, 75d, 85d, null, null, baseline, baseline),
				3, new BmsCalculationSnapshot.Cell(3, 2.1, 25d, 1_800, 90d, 90d, null, null, fallback, fallback));
		var result = ControllerBmsHuasuTcBulkCreatorImpl.aggregateProvenance(75d, cells, true);
		assertEquals("CELL_AVERAGE", result.method());
		assertEquals("MIXED_ESTIMATORS", result.state());
		assertEquals(EstimatorQuality.ESTIMATED, result.quality());
		assertNull(result.reference());
		assertSame(baseline, ControllerBmsHuasuTcBulkCreatorImpl.aggregateProvenance(80d, cells, false));
	}

	private static Value<Integer> currentAt(int current, LocalDateTime measuredAt) {
		return new Value<>(null, current) {
			@Override
			public LocalDateTime getTimestamp() {
				return measuredAt;
			}
		};
	}

	private static long measuredAt(Value<?> value) {
		return value.getTimestamp().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
	}

	private static BmsCalculationSnapshot snapshot(Double current, long currentMeasuredAt) {
		return new BmsCalculationSnapshot(UUID.randomUUID(), 1, currentMeasuredAt, 0, null, current, currentMeasuredAt,
				BmsCalculationSnapshot.CurrentQuality.FRESH, null, null, null, null, null, null, null, null, null, null, null,
				null, null, null, null, null, null, null, null, Map.of(), null);
	}

	private static void setField(Object target, String name, Object value) throws ReflectiveOperationException {
		var type = target.getClass();
		while (type != null && !ControllerBmsHuasuTcBulkCreatorImpl.class.equals(type)) {
			type = type.getSuperclass();
		}
		if (type == null) throw new NoSuchFieldException(name);
		var field = type.getDeclaredField(name);
		field.setAccessible(true);
		field.set(target, value);
	}

	private static <T> T field(Object target, String name, Class<T> type) throws ReflectiveOperationException {
		Field field = target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		return type.cast(field.get(target));
	}
}
