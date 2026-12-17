package io.openems.edge.bms.controllers.monitoring;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.Test;

import io.openems.edge.bms.service.alarms.implement.AlarmConditionResolver;
import io.openems.edge.bms.service.alarms.implement.AlarmLifecycleStateMachine.Observation;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.CurrentQuality;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.CellQuality;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.EstimatorProvenance;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.EstimatorQuality;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.EstimatorReferenceIdentity;
import io.openems.edge.bms.service.monitoring.model.ActiveCalibrationContext;
import io.openems.edge.bms.service.monitoring.model.BmsCurrentDirectionMapping;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.Alarm;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.AlarmEvaluation;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.CellMeasurementQuality;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringModbusMap;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.ModeEvidence;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.ModeQuality;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.ModeSource;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.OperatingMode;
import io.openems.edge.bms.service.calibration.model.InitialBaselineReferenceDataset;
import io.openems.edge.bms.service.reference.model.ApprovedTestReference;

public class BmsMonitoringEvaluatorTest {

	@Test
	public void evaluatesAllTwelveTableIiAlarmSignalsFromLiveMeasurements() {
		long now = 1_000_000L;
		var cells = Map.of(
				1, new BmsCalculationSnapshot.Cell(1, 1.6, 50., 2_300, 64., 90., null, null),
				2, new BmsCalculationSnapshot.Cell(2, 2.4, 41., 1_800, 66., 92., null, null));
		var high = new BmsCalculationSnapshot(UUID.randomUUID(), 1, now, 2, 41., 41., now,
				CurrentQuality.FRESH, null, 65., 90., 245., 126., 2., 45.5, 2050.,
				2.4, 2, 1.6, 1, 50., 1, 41., 2, 2300, 1, 1800, 2, cells, null);
		var frame = BmsMonitoringEvaluator.evaluate("str1", high, baseline(), ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(high, OperatingMode.FLOAT), now);
		assertEquals(Set.of(Alarm.LOW_CELL_VOLTAGE, Alarm.HIGH_CELL_VOLTAGE, Alarm.BATTERY_VOLTAGE_HIGH,
				Alarm.CELL_RESISTANCE, Alarm.CELL_TEMPERATURE, Alarm.FLOAT_CHARGE_OVERCURRENT,
				Alarm.CHARGE_OVERCURRENT, Alarm.LOW_SOC, Alarm.HIGH_AMBIENT_TEMPERATURE, Alarm.MIDPOINT_VOLTAGE),
				frame.activeAlarms());
		var expectedThresholds = Map.of(
				Alarm.LOW_CELL_VOLTAGE, 1.7,
				Alarm.HIGH_CELL_VOLTAGE, 2.2,
				Alarm.BATTERY_VOLTAGE_HIGH, 242.,
				Alarm.CELL_RESISTANCE, 2250.,
				Alarm.FLOAT_CHARGE_OVERCURRENT, 0.3,
				Alarm.CHARGE_OVERCURRENT, 40.,
				Alarm.LOW_SOC, 70.,
				Alarm.HIGH_AMBIENT_TEMPERATURE, 40.,
				Alarm.MIDPOINT_VOLTAGE, 2.);
		for (var entry : expectedThresholds.entrySet()) {
			var detail = frame.alarmDetails().stream().filter(d -> d.alarm() == entry.getKey()).findFirst().orElseThrow();
			assertEquals(entry.getKey().name(), entry.getValue(), detail.thresholdValue(), 1e-9);
			assertEquals(AlarmEvaluation.AVAILABLE, frame.alarmEvaluations().get(entry.getKey()));
		}
		for (var alarm : List.of(Alarm.LOW_CELL_VOLTAGE, Alarm.HIGH_CELL_VOLTAGE, Alarm.CELL_RESISTANCE)) {
			var cell = frame.alarmDetails().stream().filter(d -> d.alarm() == alarm).findFirst().orElseThrow().cellIndex();
			assertEquals(Integer.valueOf(alarm == Alarm.HIGH_CELL_VOLTAGE ? 2 : 1), cell);
		}
		assertEquals(List.of(47., 49.5), frame.alarmDetails().stream()
				.filter(d -> d.alarm() == Alarm.CELL_TEMPERATURE && d.cellIndex() == 1)
				.map(d -> d.thresholdValue()).sorted().toList());

		var low = snapshot(now, 199., 0., 1800, 90.);
		frame = BmsMonitoringEvaluator.evaluate("str1", low, baseline(), ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(low, OperatingMode.FLOAT), now);
		var lowDetail = frame.alarmDetails().stream().filter(d -> d.alarm() == Alarm.BATTERY_VOLTAGE_LOW)
				.findFirst().orElseThrow();
		assertEquals(200., lowDetail.thresholdValue(), 0);
		assertEquals(199., lowDetail.observedValue(), 0);

		var missing = withFirstCell(low, now, CellQuality.UNAVAILABLE, "TA_COMMUNICATION_FAILED");
		frame = BmsMonitoringEvaluator.evaluate("str1", missing, baseline(), ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(missing, OperatingMode.FLOAT), now);
		assertTrue(frame.alarmDetails().stream()
				.anyMatch(d -> d.alarm() == Alarm.SENSOR_MODULE_FAILURE && Integer.valueOf(1).equals(d.cellIndex())));
	}

	@Test
	public void noReferenceRetainsFullTelemetryAndIndependentAlarms() {
		long now = 1_000_000L;
		var source = snapshot(now, 253.0, 0.1, 2_300, 80.0);
		var frame = BmsMonitoringEvaluator.evaluate("str1", source, null, ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(source, OperatingMode.IDLE), now);
		assertSame(source, frame.calculationSnapshot());
		assertFalse(frame.referenceAvailable());
		assertNull(frame.reference());
		assertNull(frame.qualityWarning());
		assertNull(frame.thresholds().floatChargeOvercurrentA());
		assertNull(frame.thresholds().chargeOvercurrentA());
		assertEquals(253.0, frame.string().batteryVoltageV(), 0.0);
		assertTrue(frame.activeAlarms().contains(Alarm.BATTERY_VOLTAGE_HIGH));
		assertTrue(frame.activeAlarms().contains(Alarm.LOW_SOC));
		assertFalse(frame.activeAlarms().contains(Alarm.SENSOR_MODULE_FAILURE));
		assertEquals(AlarmEvaluation.AVAILABLE, frame.alarmEvaluations().get(Alarm.CELL_RESISTANCE));
		assertEquals(2_050., frame.liveResistanceAlarmReferenceUohm(), 0);
		assertEquals(AlarmEvaluation.INVALID, frame.alarmEvaluations().get(Alarm.FLOAT_CHARGE_OVERCURRENT));
		assertEquals(AlarmEvaluation.AVAILABLE, frame.alarmEvaluations().get(Alarm.BATTERY_VOLTAGE_HIGH));
	}

	@Test
	public void activeProcessLimitCanEvaluateChargeCurrentWithoutBaseline() {
		long now = 1_000_000L;
		var source = snapshot(now, 253.0, 50.0, 1_800, 95.0);
		var context = new ActiveCalibrationContext(42L, 2L, 3L, "INITIAL_BASELINE", "RECHARGE",
				"RECOVERY_CHARGE_TO_VBOOST", 40.0);
		var frame = BmsMonitoringEvaluator.evaluate("str1", source, null, context,
				BmsMonitoringPolicy.defaults(), mode(source, OperatingMode.CHARGING), now);
		assertEquals(-50.0, frame.string().batteryCurrentA(), 0.0);
		assertEquals(40.0, frame.thresholds().chargeOvercurrentA(), 0.0);
		assertTrue(frame.activeAlarms().contains(Alarm.CHARGE_OVERCURRENT));
		assertEquals(AlarmEvaluation.INVALID, frame.alarmEvaluations().get(Alarm.FLOAT_CHARGE_OVERCURRENT));
	}

	@Test
	public void derivesMetricsAndBaselineAlarmsFromOneSnapshot() {
		long now = 1_000_000L;
		var snapshot = snapshot(now, 210.0, 50.0, 2_300, 80.0);
		var frame = BmsMonitoringEvaluator.evaluate("str1", snapshot, baseline(), ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(snapshot, OperatingMode.FLOAT), now);

		assertEquals(-10_500.0, frame.string().batteryPowerW(), 0.0);
		assertEquals(90.0, frame.string().batterySohPct(), 0.0);
		assertEquals(80.0, frame.string().minimumCellSohPct(), 0.0);
		assertTrue(frame.activeAlarms().contains(Alarm.CELL_RESISTANCE));
		assertTrue(frame.activeAlarms().contains(Alarm.FLOAT_CHARGE_OVERCURRENT));
		assertTrue(frame.activeAlarms().contains(Alarm.CHARGE_OVERCURRENT));
		assertEquals(50.0, frame.string().floatCurrentA(), 0.0);
		assertEquals(0.3, frame.thresholds().floatChargeOvercurrentA(), 0.000_001);
		assertEquals(2250.0, frame.cells().get(1).resistanceAlarmThresholdUohm(), 0.0);
		assertEquals(BmsCurrentDirectionMapping.HUASU_TC, frame.currentDirectionMapping());
		assertTrue((frame.alarmMask() & Alarm.CELL_RESISTANCE.mask()) != 0);
		assertFalse(frame.stale());
	}

	@Test
	public void copiesEstimatorProvenanceWithoutRecomputingTheCalculationGeneration() {
		long now = 1_000_000L;
		var source = snapshot(now, 210.0, 0.1, 1_800, 95.0);
		var reference = new EstimatorReferenceIdentity(42L, 3L, 2L, 0, "hash");
		var soc = new EstimatorProvenance("COULOMB_COUNT", "PUBLISHED_BASELINE",
				EstimatorQuality.AUTHORITATIVE, "published", reference);
		var soh = new EstimatorProvenance("AUTHORITATIVE_BASELINE", "PUBLISHED_BASELINE",
				EstimatorQuality.AUTHORITATIVE, "published", reference);
		var cell = source.cells().get(1);
		var enrichedCell = new BmsCalculationSnapshot.Cell(cell.cellId(), cell.voltage(), cell.temperature(),
				cell.internalResistance(), cell.soc(), cell.soh(), cell.ir(), cell.availabilityWarning(), soc, soh);
		var enriched = new BmsCalculationSnapshot(source.generation(), source.sequence(), source.capturedAt(),
				source.configuredCellCount(), source.ambientTemperature(), source.stringCurrent(), source.currentMeasuredAt(),
				source.currentQuality(), source.currentWarning(), source.stringSoc(), 79.0, source.stringVoltage(),
				source.midpointVoltage(), source.averageVoltage(), source.averageTemperature(), source.averageResistance(),
				source.maxVoltage(), source.maxVoltageCellIndex(), source.minVoltage(), source.minVoltageCellIndex(),
				source.maxTemperature(), source.maxTemperatureCellIndex(), source.minTemperature(),
				source.minTemperatureCellIndex(), source.maxResistance(), source.maxResistanceCellIndex(),
				source.minResistance(), source.minResistanceCellIndex(), Map.of(1, enrichedCell, 2, source.cells().get(2)),
				source.stringWarning(), soc, soh);
		var frame = BmsMonitoringEvaluator.evaluate("str1", enriched, baseline(), ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(enriched, OperatingMode.IDLE), now);
		assertSame(enriched, frame.calculationSnapshot());
		assertSame(soc, frame.socEstimator());
		assertSame(soh, frame.sohEstimator());
		assertSame(soc, frame.cells().get(1).socEstimator());
		assertSame(soh, frame.cells().get(1).sohEstimator());
		assertEquals(79.0, frame.string().batterySohPct(), 0.0);
	}

	@Test
	public void unavailableSocProvenanceSuspendsLowSocInsteadOfClearingIt() {
		long now = 1_000_000L;
		var source = snapshot(now, 210.0, 0.1, 1_800, 95.0);
		var unavailable = new EstimatorProvenance("UNAVAILABLE", "UNAVAILABLE", EstimatorQuality.UNAVAILABLE,
				"reference unavailable", null);
		var enriched = new BmsCalculationSnapshot(source.generation(), source.sequence(), source.capturedAt(),
				source.configuredCellCount(), source.ambientTemperature(), source.stringCurrent(), source.currentMeasuredAt(),
				source.currentQuality(), source.currentWarning(), 10.0, source.stringSoh(), source.stringVoltage(),
				source.midpointVoltage(), source.averageVoltage(), source.averageTemperature(), source.averageResistance(),
				source.maxVoltage(), source.maxVoltageCellIndex(), source.minVoltage(), source.minVoltageCellIndex(),
				source.maxTemperature(), source.maxTemperatureCellIndex(), source.minTemperature(),
				source.minTemperatureCellIndex(), source.maxResistance(), source.maxResistanceCellIndex(),
				source.minResistance(), source.minResistanceCellIndex(), source.cells(), source.stringWarning(), unavailable,
				source.sohEstimator());
		var frame = BmsMonitoringEvaluator.evaluate("str1", enriched, null, ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(enriched, OperatingMode.IDLE), now);
		assertFalse(frame.activeAlarms().contains(Alarm.LOW_SOC));
		assertEquals(AlarmEvaluation.UNAVAILABLE, frame.alarmEvaluations().get(Alarm.LOW_SOC));
	}

	@Test
	public void unavailableSocProvenanceDoesNotPublishRemainingDischargeTime() {
		long now = 1_000_000L;
		var source = snapshot(now, 210.0, -20.0, 1_800, 95.0);
		var unavailable = new EstimatorProvenance("UNAVAILABLE", "UNAVAILABLE", EstimatorQuality.UNAVAILABLE,
				"capacity unavailable", null);
		var enriched = new BmsCalculationSnapshot(source.generation(), source.sequence(), source.capturedAt(),
				source.configuredCellCount(), source.ambientTemperature(), source.stringCurrent(), source.currentMeasuredAt(),
				source.currentQuality(), source.currentWarning(), 50.0, source.stringSoh(), source.stringVoltage(),
				source.midpointVoltage(), source.averageVoltage(), source.averageTemperature(), source.averageResistance(),
				source.maxVoltage(), source.maxVoltageCellIndex(), source.minVoltage(), source.minVoltageCellIndex(),
				source.maxTemperature(), source.maxTemperatureCellIndex(), source.minTemperature(),
				source.minTemperatureCellIndex(), source.maxResistance(), source.maxResistanceCellIndex(),
				source.minResistance(), source.minResistanceCellIndex(), source.cells(), source.stringWarning(), unavailable,
				source.sohEstimator());
		var frame = BmsMonitoringEvaluator.evaluate("str1", enriched, baseline(), ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(enriched, OperatingMode.DISCHARGING), now);

		assertNull(frame.string().remainingDischargeHours());
		assertEquals(AlarmEvaluation.UNAVAILABLE, frame.alarmEvaluations().get(Alarm.LOW_SOC));
	}

	@Test
	public void staleAndQualityWarningsUseSensorFailureBit() {
		long capturedAt = 1_000_000L;
		var frame = BmsMonitoringEvaluator.evaluate("str1", snapshot(capturedAt, 210.0, 0.1, 1_800, 95.0),
				baseline(), ActiveCalibrationContext.none(), BmsMonitoringPolicy.defaults(),
				ModeEvidence.unknown(UUID.randomUUID(), 7, Instant.ofEpochMilli(capturedAt), "test"),
				capturedAt + 61_000L);
		assertTrue(frame.stale());
		assertTrue(frame.activeAlarms().contains(Alarm.SENSOR_MODULE_FAILURE));
		assertEquals(AlarmEvaluation.UNAVAILABLE, frame.alarmEvaluations().get(Alarm.BATTERY_VOLTAGE_HIGH));
		assertEquals(1, frame.activeAlarms().size());
	}

	@Test
	public void failedCellIsRetainedOnlyInsideTheFreshnessWindow() {
		long now = 1_000_000L;
		long measuredAt = now - 59_999L;
		var source = withFirstCell(snapshot(now, 210.0, 0.1, 1_800, 95.0), measuredAt,
				CellQuality.RETAINED, "MODBUS_COMMUNICATION_FAILED");
		var frame = BmsMonitoringEvaluator.evaluate("str1", source, baseline(), ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(source, OperatingMode.IDLE), now);

		assertEquals(CellMeasurementQuality.RETAINED, frame.cells().get(1).quality());
		assertEquals(Long.valueOf(59_999L), frame.cells().get(1).ageMs());
		assertEquals(Double.valueOf(1.8), frame.cells().get(1).voltageV());
		assertEquals(CellMeasurementQuality.FRESH, frame.cells().get(2).quality());
		assertEquals(Double.valueOf(1.9), frame.cells().get(2).voltageV());
		assertEquals(Double.valueOf(1.9), frame.string().averageCellVoltageV());
		assertEquals(Double.valueOf(1.9), frame.string().batteryVoltageV());
		assertTrue(frame.activeAlarms().contains(Alarm.SENSOR_MODULE_FAILURE));
		assertEquals(AlarmEvaluation.AVAILABLE, frame.alarmEvaluations().get(Alarm.LOW_CELL_VOLTAGE));
		assertEquals(AlarmEvaluation.AVAILABLE, frame.alarmEvaluations().get(Alarm.CELL_RESISTANCE));
	}

	@Test
	public void failedCellExpiresAtTheFreshnessBoundaryWithoutHidingHealthyCells() {
		long now = 1_000_000L;
		var source = withFirstCell(snapshot(now, 210.0, 0.1, 1_800, 95.0), now - 60_000L,
				CellQuality.RETAINED, "MODBUS_COMMUNICATION_FAILED");
		var frame = BmsMonitoringEvaluator.evaluate("str1", source, baseline(), ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(source, OperatingMode.IDLE), now);

		assertEquals(CellMeasurementQuality.STALE, frame.cells().get(1).quality());
		assertNull(frame.cells().get(1).voltageV());
		assertNull(frame.cells().get(1).temperatureC());
		assertNull(frame.cells().get(1).resistanceUohm());
		assertEquals(CellMeasurementQuality.FRESH, frame.cells().get(2).quality());
		assertEquals(Double.valueOf(1.9), frame.cells().get(2).voltageV());
		assertEquals(Double.valueOf(1.9), frame.string().batteryVoltageV());
		assertNull(frame.string().midpointVoltageV());
		assertEquals(Double.valueOf(1.9), frame.string().averageCellVoltageV());
		assertEquals(Double.valueOf(25.0), frame.string().ambientTemperatureC());
		assertEquals(AlarmEvaluation.AVAILABLE, frame.alarmEvaluations().get(Alarm.LOW_CELL_VOLTAGE));
		assertEquals(AlarmEvaluation.AVAILABLE, frame.alarmEvaluations().get(Alarm.HIGH_CELL_VOLTAGE));
		assertEquals(AlarmEvaluation.AVAILABLE, frame.alarmEvaluations().get(Alarm.CELL_RESISTANCE));
		assertEquals(AlarmEvaluation.AVAILABLE, frame.alarmEvaluations().get(Alarm.CELL_TEMPERATURE));
		assertEquals(AlarmEvaluation.AVAILABLE, frame.alarmEvaluations().get(Alarm.BATTERY_VOLTAGE_LOW));
		assertEquals(AlarmEvaluation.AVAILABLE, frame.alarmEvaluations().get(Alarm.BATTERY_VOLTAGE_HIGH));
		assertEquals(AlarmEvaluation.UNAVAILABLE, frame.alarmEvaluations().get(Alarm.MIDPOINT_VOLTAGE));
		assertEquals(AlarmEvaluation.AVAILABLE, frame.alarmEvaluations().get(Alarm.HIGH_AMBIENT_TEMPERATURE));
		var registers = BmsMonitoringModbusMap.registers(frame);
		assertTrue((registers.get(BmsMonitoringModbusMap.ALARM_ACTIVE_MASK_ADDRESS)
				& Alarm.SENSOR_MODULE_FAILURE.mask()) != 0);
		assertTrue((registers.get(BmsMonitoringModbusMap.ALARM_ACTIVE_MASK_ADDRESS)
				& Alarm.BATTERY_VOLTAGE_LOW.mask()) != 0);
		var validity = registers.get(BmsMonitoringModbusMap.ALARM_VALIDITY_MASK_ADDRESS);
		assertTrue((validity & Alarm.LOW_CELL_VOLTAGE.mask()) != 0);
		assertTrue((validity & Alarm.HIGH_CELL_VOLTAGE.mask()) != 0);
		assertTrue((validity & Alarm.CELL_RESISTANCE.mask()) != 0);
		assertTrue((validity & Alarm.CELL_TEMPERATURE.mask()) != 0);
		assertTrue((validity & Alarm.BATTERY_VOLTAGE_LOW.mask()) != 0);
		assertTrue((validity & Alarm.BATTERY_VOLTAGE_HIGH.mask()) != 0);
		assertEquals(0, validity & Alarm.MIDPOINT_VOLTAGE.mask());
		assertTrue((validity & Alarm.SENSOR_MODULE_FAILURE.mask()) != 0);
		assertEquals(190, signed32(registers, 1));
		assertEquals(1900, signed32(registers, 11));
	}

	@Test
	public void unavailableCellQualityRaisesSensorFailureWithoutAWarningString() {
		long now = 1_000_000L;
		var source = withFirstCell(snapshot(now, 210.0, 0.1, 1_800, 95.0), now,
				CellQuality.UNAVAILABLE, null);
		var frame = BmsMonitoringEvaluator.evaluate("str1", source, baseline(), ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(source, OperatingMode.IDLE), now);

		assertEquals(CellMeasurementQuality.UNAVAILABLE, frame.cells().get(1).quality());
		assertTrue(frame.activeAlarms().contains(Alarm.SENSOR_MODULE_FAILURE));
		assertEquals(AlarmEvaluation.AVAILABLE,
				frame.alarmEvaluations().get(Alarm.SENSOR_MODULE_FAILURE));
	}

	@Test
	public void recoveredCellBecomesFreshAndClearsLiveSensorFailure() {
		long now = 1_000_000L;
		var source = withFirstCell(snapshot(now, 210.0, 0.1, 1_800, 95.0), now,
				CellQuality.FRESH, null);
		var frame = BmsMonitoringEvaluator.evaluate("str1", source, baseline(), ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(source, OperatingMode.IDLE), now);

		assertEquals(CellMeasurementQuality.FRESH, frame.cells().get(1).quality());
		assertEquals(Long.valueOf(0), frame.cells().get(1).ageMs());
		assertFalse(frame.activeAlarms().contains(Alarm.SENSOR_MODULE_FAILURE));
	}

	@Test
	public void freshRetainedCurrentDoesNotCreateSensorFailure() {
		long now = 1_000_000L;
		var source = snapshot(now, 210.0, 0.1, 1_800, 95.0);
		var retained = new BmsCalculationSnapshot(source.generation(), source.sequence(), source.capturedAt(),
				source.configuredCellCount(), source.ambientTemperature(), source.stringCurrent(),
				source.currentMeasuredAt(), CurrentQuality.RETAINED, null, source.stringSoc(), source.stringSoh(),
				source.stringVoltage(), source.midpointVoltage(), source.averageVoltage(), source.averageTemperature(),
				source.averageResistance(), source.maxVoltage(), source.maxVoltageCellIndex(), source.minVoltage(),
				source.minVoltageCellIndex(), source.maxTemperature(), source.maxTemperatureCellIndex(),
				source.minTemperature(), source.minTemperatureCellIndex(), source.maxResistance(),
				source.maxResistanceCellIndex(), source.minResistance(), source.minResistanceCellIndex(),
				source.cells(), null);
		var frame = BmsMonitoringEvaluator.evaluate("str1", retained, baseline(), ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(retained, OperatingMode.IDLE), now);
		assertFalse(frame.activeAlarms().contains(Alarm.SENSOR_MODULE_FAILURE));
		assertEquals(AlarmEvaluation.AVAILABLE, frame.alarmEvaluations().get(Alarm.LOW_SOC));
	}

	@Test
	public void missingCurrentKeepsIndependentCellAndVoltageAlarmsAvailable() {
		long now = 1_000_000L;
		var source = snapshot(now, 253.0, 0.1, 1_800, 95.0);
		var missingCurrent = new BmsCalculationSnapshot(source.generation(), source.sequence(), source.capturedAt(),
				source.configuredCellCount(), source.ambientTemperature(), null, null, CurrentQuality.MISSING,
				"CURRENT_UNAVAILABLE", source.stringSoc(), source.stringSoh(), source.stringVoltage(),
				source.midpointVoltage(), source.averageVoltage(), source.averageTemperature(),
				source.averageResistance(), source.maxVoltage(), source.maxVoltageCellIndex(), source.minVoltage(),
				source.minVoltageCellIndex(), source.maxTemperature(), source.maxTemperatureCellIndex(),
				source.minTemperature(), source.minTemperatureCellIndex(), source.maxResistance(),
				source.maxResistanceCellIndex(), source.minResistance(), source.minResistanceCellIndex(),
				source.cells(), source.stringWarning());
		var frame = BmsMonitoringEvaluator.evaluate("str1", missingCurrent, baseline(), ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(missingCurrent, OperatingMode.IDLE), now);
		assertFalse(frame.stale());
		assertNull(frame.string().batteryCurrentA());
		assertTrue(frame.activeAlarms().contains(Alarm.SENSOR_MODULE_FAILURE));
		assertTrue(frame.activeAlarms().contains(Alarm.BATTERY_VOLTAGE_HIGH));
		assertEquals(AlarmEvaluation.AVAILABLE, frame.alarmEvaluations().get(Alarm.LOW_CELL_VOLTAGE));
		assertEquals(AlarmEvaluation.UNAVAILABLE, frame.alarmEvaluations().get(Alarm.CHARGE_OVERCURRENT));
	}

	@Test
	public void dischargeMagnitudeNeverRaisesChargeAlarms() {
		long now = 1_000_000L;
		var snapshot = snapshot(now, 210.0, -50.0, 1_800, 95.0);
		var frame = BmsMonitoringEvaluator.evaluate("str1", snapshot, baseline(), ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(snapshot, OperatingMode.DISCHARGING), now);
		assertEquals(50.0, frame.string().batteryCurrentA(), 0.0);
		assertFalse(frame.activeAlarms().contains(Alarm.FLOAT_CHARGE_OVERCURRENT));
		assertFalse(frame.activeAlarms().contains(Alarm.CHARGE_OVERCURRENT));
	}

	@Test
	public void missingConfiguredCellRaisesSensorEvenWithoutCellWarnings() {
		long now = 1_000_000L;
		var source = snapshot(now, 210.0, 0.1, 1_800, 95.0);
		var missing = new BmsCalculationSnapshot(source.generation(), source.sequence(), source.capturedAt(),
				3, source.ambientTemperature(), source.stringCurrent(), source.currentMeasuredAt(), CurrentQuality.FRESH,
				null, source.stringSoc(), source.stringSoh(), source.stringVoltage(), source.midpointVoltage(),
				source.averageVoltage(), source.averageTemperature(), source.averageResistance(), source.maxVoltage(),
				source.maxVoltageCellIndex(), source.minVoltage(), source.minVoltageCellIndex(), source.maxTemperature(),
				source.maxTemperatureCellIndex(), source.minTemperature(), source.minTemperatureCellIndex(),
				source.maxResistance(), source.maxResistanceCellIndex(), source.minResistance(),
				source.minResistanceCellIndex(), source.cells(), null);
		var frame = BmsMonitoringEvaluator.evaluate("str1", missing, null, ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(missing, OperatingMode.IDLE), now);
		assertTrue(frame.activeAlarms().contains(Alarm.SENSOR_MODULE_FAILURE));
		assertEquals(AlarmEvaluation.AVAILABLE, frame.alarmEvaluations().get(Alarm.CELL_RESISTANCE));
		assertEquals(Double.valueOf(3.7), frame.string().batteryVoltageV());
		assertEquals(AlarmEvaluation.AVAILABLE, frame.alarmEvaluations().get(Alarm.LOW_CELL_VOLTAGE));
	}

	@Test
	public void unknownModeSuppressesBothChargeAlarms() {
		long now = 1_000_000L;
		var snapshot = snapshot(now, 210.0, 50.0, 1_800, 95.0);
		var frame = BmsMonitoringEvaluator.evaluate("str1", snapshot, baseline(), ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), ModeEvidence.unknown(snapshot.generation(), snapshot.sequence(), Instant.ofEpochMilli(now), "restart"), now);
		assertFalse(frame.activeAlarms().contains(Alarm.FLOAT_CHARGE_OVERCURRENT));
		assertFalse(frame.activeAlarms().contains(Alarm.CHARGE_OVERCURRENT));
	}

	@Test
	public void chargingModeRaisesOnlyGenericChargeAlarm() {
		long now = 1_000_000L;
		var snapshot = snapshot(now, 250.0, 50.0, 1_800, 95.0);
		var frame = BmsMonitoringEvaluator.evaluate("str1", snapshot, baseline(), ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(snapshot, OperatingMode.CHARGING), now);
		assertFalse(frame.activeAlarms().contains(Alarm.FLOAT_CHARGE_OVERCURRENT));
		assertTrue(frame.activeAlarms().contains(Alarm.CHARGE_OVERCURRENT));
	}

	@Test
	public void floatModeKeepsTwoIndependentAlarmDetails() {
		long now = 1_000_000L;
		var snapshot = snapshot(now, 253.0, 50.0, 1_800, 95.0);
		var frame = BmsMonitoringEvaluator.evaluate("str1", snapshot, baseline(), ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(snapshot, OperatingMode.FLOAT), now);
		assertEquals(1, frame.alarmDetails().stream()
				.filter(value -> value.alarm() == Alarm.FLOAT_CHARGE_OVERCURRENT).count());
		assertEquals(1, frame.alarmDetails().stream()
				.filter(value -> value.alarm() == Alarm.CHARGE_OVERCURRENT).count());
	}

	@Test
	public void reportsLegacyExportPolarityButUsesPositiveTcForChargeAlarm() {
		long now = 1_000_000L;
		var snapshot = snapshot(now, 250.0, 50.0, 1_800, 95.0);
		var frame = BmsMonitoringEvaluator.evaluate("str1", snapshot, baseline(), ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(snapshot, OperatingMode.CHARGING), now);
		assertEquals(-50.0, frame.string().batteryCurrentA(), 0.0);
		assertTrue(frame.activeAlarms().contains(Alarm.CHARGE_OVERCURRENT));
	}

	@Test
	public void usesNegativeTcForDischargeTimeWithoutRaisingChargeOvercurrent() {
		long now = 1_000_000L;
		var source = snapshot(now, 250.0, -50.0, 1_800, 95.0);
		var frame = BmsMonitoringEvaluator.evaluate("str1", source, baseline(), ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(source, OperatingMode.DISCHARGING), now);

		assertEquals(50.0, frame.string().batteryCurrentA(), 0.0);
		assertFalse(frame.activeAlarms().contains(Alarm.CHARGE_OVERCURRENT));
		assertFalse(frame.activeAlarms().contains(Alarm.FLOAT_CHARGE_OVERCURRENT));
		assertTrue(frame.string().remainingDischargeHours() > 0);
	}

	@Test
	public void chargeAlarmRecoveryReadsPositiveTcAmpsFromItsSourceSnapshot() {
		long now = 1_000_000L;
		var source = snapshot(now, 250.0, 30.0, 1_800, 95.0);
		var frame = BmsMonitoringEvaluator.evaluate("str1", source, baseline(), ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(source, OperatingMode.CHARGING), now);
		var result = AlarmConditionResolver.resolve(frame, Alarm.CHARGE_OVERCURRENT, null);

		assertEquals(-30.0, frame.string().batteryCurrentA(), 0.0);
		assertEquals(Observation.CLEAR, result.observation());
		assertEquals(30.0, result.observed(), 0.0);
	}

	@Test
	public void partialMonitoringAveragesFreshFiniteSocAndKeepsMinimumSoh() {
		long now = 1_000_000L;
		var original = snapshot(now, 210d, 0.1, 1_800, 80d);
		var cells = new java.util.LinkedHashMap<>(original.cells());
		cells.put(3, new BmsCalculationSnapshot.Cell(3, 2d, 25d, 1_800, 5d, 10d, null, null,
				null, null, now, CellQuality.RETAINED));
		cells.put(4, new BmsCalculationSnapshot.Cell(4, 2d, 25d, 1_800, 3d, 5d, null, null,
				null, null, now - 120_000L, CellQuality.FRESH));
		cells.put(5, new BmsCalculationSnapshot.Cell(5, 2d, 25d, 1_800, Double.NaN,
				Double.POSITIVE_INFINITY, null, null));
		var source = withEstimateCells(original, cells);
		var frame = BmsMonitoringEvaluator.evaluate("str1", source, null, ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(source, OperatingMode.IDLE), now);
		assertEquals(Double.valueOf(60.5d), frame.string().batterySocPct());
		assertEquals(Double.valueOf(80d), frame.string().batterySohPct());
		assertTrue(frame.cells().get(4).quality() != CellMeasurementQuality.FRESH);
	}

	@Test
	public void partialMonitoringWithoutFiniteSocDoesNotReusePreviousStringValue() {
		long now = 1_000_000L;
		var original = snapshot(now, 210d, 0.1, 1_800, 80d);
		var cells = Map.of(
				1, new BmsCalculationSnapshot.Cell(1, 2d, 25d, 1_800, Double.NaN, 80d, null, null),
				2, new BmsCalculationSnapshot.Cell(2, 2d, 25d, 1_800, Double.POSITIVE_INFINITY, 95d, null, null),
				3, new BmsCalculationSnapshot.Cell(3, 2d, 25d, 1_800, 99d, 10d, null, null,
						null, null, now, CellQuality.RETAINED));
		var source = withEstimateCells(original, cells);
		var frame = BmsMonitoringEvaluator.evaluate("str1", source, null, ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(source, OperatingMode.IDLE), now);
		assertNull(frame.string().batterySocPct());
		assertEquals(Double.valueOf(80d), frame.string().batterySohPct());
	}

	private static BmsCalculationSnapshot withEstimateCells(BmsCalculationSnapshot source,
			Map<Integer, BmsCalculationSnapshot.Cell> cells) {
		var provenance = new EstimatorProvenance("CELL_AVERAGE", "PUBLISHED_BASELINE",
				EstimatorQuality.VALID, "average", null);
		return new BmsCalculationSnapshot(source.generation(), source.sequence(), source.capturedAt(),
				cells.size(), source.ambientTemperature(), source.stringCurrent(), source.currentMeasuredAt(),
				source.currentQuality(), source.currentWarning(), source.stringSoc(), source.stringSoh(),
				source.stringVoltage(), source.midpointVoltage(), source.averageVoltage(), source.averageTemperature(),
				source.averageResistance(), source.maxVoltage(), source.maxVoltageCellIndex(), source.minVoltage(),
				source.minVoltageCellIndex(), source.maxTemperature(), source.maxTemperatureCellIndex(),
				source.minTemperature(), source.minTemperatureCellIndex(), source.maxResistance(),
				source.maxResistanceCellIndex(), source.minResistance(), source.minResistanceCellIndex(), cells,
				source.stringWarning(), provenance,
				new EstimatorProvenance("BASELINE_SOH", "PUBLISHED_BASELINE", EstimatorQuality.VALID, "minimum", null));
	}

    @Test public void highCellVoltageCanRaiseWithAnInvalidResistanceReference() {
        long now=1_000_000L;
        var original=snapshot(now,240.,0.,3000,90.);
        var cells=Map.of(1,new BmsCalculationSnapshot.Cell(1,2.1,25.,3000,60.,90.,null,null),
                2,new BmsCalculationSnapshot.Cell(2,1.6,25.,null,61.,95.,null,null));
        var source=withEstimateCells(original,cells);
        var frame=BmsMonitoringEvaluator.evaluate("str1",source,null,ActiveCalibrationContext.none(),
                BmsMonitoringPolicy.defaults(),mode(source,OperatingMode.IDLE),now);
        assertEquals(.10,frame.thresholds().highCellDeviationFraction(),0);
        assertTrue(frame.activeAlarms().contains(Alarm.HIGH_CELL_VOLTAGE));
        assertFalse(frame.activeAlarms().contains(Alarm.CELL_RESISTANCE));
        assertEquals(AlarmEvaluation.INVALID, frame.alarmEvaluations().get(Alarm.CELL_RESISTANCE));
        assertNull(frame.cells().get(1).resistanceAlarmThresholdUohm());
    }
	@Test
	public void r3AlarmThresholdsUseLatestApprovalWithoutReplacingCapacityBaseline() {
		long now = 1_000_000L;
		var source = snapshot(now, 253, 0.5, 3_000, 90);
		var capacityBaseline = baseline();
		var identity = new ApprovedTestReference.Identity(83, "SIX_MONTH_INSPECTION", Instant.EPOCH, 132L);
		var latest = new ApprovedTestReference(identity, null, BigDecimal.valueOf(253), BigDecimal.valueOf(0.2),
				null, null, null, null, Map.of(1, 2_800.0));
		var policy = BmsMonitoringPolicy.defaults();
		var context = ActiveCalibrationContext.none();
		var mode = mode(source, OperatingMode.FLOAT);
		var frame = BmsMonitoringEvaluator.evaluate("str1", source, capacityBaseline, context, policy, mode, now, false, true, latest);

		assertEquals(42, frame.reference().calibrationEventId());
		assertEquals(identity, frame.alarmTestReference());
		assertEquals(0.6, frame.thresholds().floatChargeOvercurrentA(), 1e-9);
		assertEquals(3_500.0, frame.cells().get(1).resistanceAlarmThresholdUohm(), 0);
		assertEquals(AlarmEvaluation.INVALID, frame.cells().get(2).resistanceAlarmEvaluation());
		assertFalse(frame.activeAlarms().contains(Alarm.CELL_RESISTANCE));
		assertFalse(frame.activeAlarms().contains(Alarm.FLOAT_CHARGE_OVERCURRENT));

		var missing = new ApprovedTestReference(identity, null, null, null, null, null, null, null, Map.of());
		var missingFrame = BmsMonitoringEvaluator.evaluate("str1", source, capacityBaseline, context, policy,
				mode, now, false, true, missing);
		assertEquals(AlarmEvaluation.AVAILABLE, missingFrame.alarmEvaluations().get(Alarm.CELL_RESISTANCE));
		assertEquals(2_400., missingFrame.liveResistanceAlarmReferenceUohm(), 0);
		assertEquals(AlarmEvaluation.INVALID, missingFrame.alarmEvaluations().get(Alarm.FLOAT_CHARGE_OVERCURRENT));
		assertEquals(identity, missingFrame.alarmTestReference());
		assertNull(missingFrame.thresholds().floatChargeOvercurrentA());

		var afterRestart = BmsMonitoringEvaluator.evaluate("str1", source, capacityBaseline, context, policy,
				mode, now, false, true, null);
		assertEquals(AlarmEvaluation.AVAILABLE, afterRestart.alarmEvaluations().get(Alarm.CELL_RESISTANCE));
		assertEquals(2_400., afterRestart.liveResistanceAlarmReferenceUohm(), 0);
		assertEquals(AlarmEvaluation.INVALID, afterRestart.alarmEvaluations().get(Alarm.FLOAT_CHARGE_OVERCURRENT));
	}

	@Test
	public void sparseBaselineCannotSupplyAResistanceReferenceForAnotherCell() {
		long now = 1_000_000L;
		var source = snapshot(now, 210.0, 0.1, 3_000, 95.0);
		var reference = baseline(List.of(
				new InitialBaselineReferenceDataset.CellMeasurement(2, 2.3, 25.0, 2_000, 100.0, 100.0, "VALID", null)));
		var frame = BmsMonitoringEvaluator.evaluate("str1", source, reference, ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(source, OperatingMode.IDLE), now);

		assertNull(frame.cells().get(1).resistanceAlarmThresholdUohm());
		assertEquals(2_500.0, frame.cells().get(2).resistanceAlarmThresholdUohm(), 0);
		assertNull(frame.liveResistanceAlarmReferenceUohm());
		assertFalse(frame.activeAlarms().contains(Alarm.CELL_RESISTANCE));
	}

	@Test
	public void liveResistanceAlarmUsesFreshPeerAverageAndCurrentThresholdToClear() {
		long now = 1_000_000L;
		var source = snapshot(now, 210., 0., 3_600, 95.);
		var frame = BmsMonitoringEvaluator.evaluate("str1", source, null, ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(source, OperatingMode.IDLE), now);

		assertEquals(2_700., frame.liveResistanceAlarmReferenceUohm(), 0);
		assertEquals(2_700., frame.withPublication(UUID.randomUUID(), 1).liveResistanceAlarmReferenceUohm(), 0);
		assertEquals(2_050., frame.string().averageCellResistanceUohm(), 0);
		var active = AlarmConditionResolver.resolve(frame, Alarm.CELL_RESISTANCE, 1);
		assertEquals(Observation.ACTIVE, active.observation());
		assertEquals(3_375., active.threshold(), 0);
		assertTrue(active.reason().contains("live-average"));
		assertEquals(0x0404, BmsMonitoringModbusMap.cellSignalMask(frame, 1) & 0x0404);
		assertEquals(0x0400, BmsMonitoringModbusMap.cellSignalMask(frame, 2) & 0x0404);
		var registers = BmsMonitoringModbusMap.registers(frame);
		assertEquals(Alarm.CELL_RESISTANCE.mask(),
				registers.get(BmsMonitoringModbusMap.ALARM_ACTIVE_MASK_ADDRESS) & Alarm.CELL_RESISTANCE.mask());
		assertEquals(Alarm.CELL_RESISTANCE.mask(),
				registers.get(BmsMonitoringModbusMap.ALARM_VALIDITY_MASK_ADDRESS) & Alarm.CELL_RESISTANCE.mask());

		var recovery = snapshot(now + 1_000, 210., 0., 2_750, 95.);
		var recovered = BmsMonitoringEvaluator.evaluate("str1", recovery, null, ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(recovery, OperatingMode.IDLE),
				now + 1_000);
		var clear = AlarmConditionResolver.resolve(recovered, Alarm.CELL_RESISTANCE, 1);
		assertEquals(Observation.CLEAR, clear.observation());
		assertEquals(2_843.75, clear.threshold(), 0);
	}

	@Test
	public void liveResistanceAverageExcludesRetainedExpiredAndNonPositiveMeasurements() {
		long now = 1_000_000L;
		var original = snapshot(now, 210., 0., 3_600, 95.);
		var cells = new java.util.LinkedHashMap<>(original.cells());
		cells.put(3, new BmsCalculationSnapshot.Cell(3, 2., 25., 12_000, null, null, null, null,
				null, null, now - 10, CellQuality.RETAINED));
		cells.put(4, new BmsCalculationSnapshot.Cell(4, 2., 25., 12_000, null, null, null, null,
				null, null, now - 60_000, CellQuality.FRESH));
		cells.put(5, new BmsCalculationSnapshot.Cell(5, 2., 25., 0, null, null, null, null));
		cells.put(6, new BmsCalculationSnapshot.Cell(6, 2., 25., -10, null, null, null, null));
		var source = withEstimateCells(original, cells);
		var frame = BmsMonitoringEvaluator.evaluate("str1", source, null, ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(source, OperatingMode.IDLE), now);
		assertEquals(2_700., frame.liveResistanceAlarmReferenceUohm(), 0);
		for (int index = 3; index <= 6; index++) {
			assertEquals(AlarmEvaluation.UNAVAILABLE, frame.cells().get(index).resistanceAlarmEvaluation());
			assertEquals(Observation.SUSPENDED,
					AlarmConditionResolver.resolve(frame, Alarm.CELL_RESISTANCE, index).observation());
			assertEquals(0, BmsMonitoringModbusMap.cellSignalMask(frame, index) & 0x0404);
		}

		cells.put(2, new BmsCalculationSnapshot.Cell(2, 2., 25., null, null, null, null, null));
		var insufficient = withEstimateCells(original, cells);
		var noAverage = BmsMonitoringEvaluator.evaluate("str1", insufficient, null, ActiveCalibrationContext.none(),
				BmsMonitoringPolicy.defaults(), mode(insufficient, OperatingMode.IDLE),
				now);
		assertNull(noAverage.liveResistanceAlarmReferenceUohm());
		assertEquals(AlarmEvaluation.INVALID, noAverage.alarmEvaluations().get(Alarm.CELL_RESISTANCE));
		assertEquals(Observation.SUSPENDED, AlarmConditionResolver.resolve(noAverage, Alarm.CELL_RESISTANCE, 1).observation());
	}

    @Test public void ratedCapacityFromCachedPolicyEnablesChargeAlarmBeforeBaseline() {
        long now=1_000_000L;var source=snapshot(now,240.,31.,1800,90.);
        var policy=BmsMonitoringPolicy.defaults().with(new io.openems.edge.bms.service.monitoring.model.AlarmPolicy(
                "str1",7,io.openems.edge.bms.service.monitoring.model.AlarmPolicy.Mode.CUSTOM,
                io.openems.edge.bms.service.monitoring.model.AlarmPolicy.Thresholds.defaults(),Instant.EPOCH,"operator"),150.);
        var frame=BmsMonitoringEvaluator.evaluate("str1",source,null,ActiveCalibrationContext.none(),policy,
                mode(source,OperatingMode.CHARGING),now);
        assertEquals(30.,frame.thresholds().chargeOvercurrentA(),0);
        assertEquals(7,frame.thresholds().policyVersion());
        assertTrue(frame.activeAlarms().contains(Alarm.CHARGE_OVERCURRENT));
    }
    @Test public void dischargeTimeProjectionUsesFreshCurrentWithoutWaitingForModeStableWindow() {
        long now=1_000_000L;var source=snapshot(now,240.,-10.,1800,90.);
        var unknown=ModeEvidence.unknown(source.generation(),source.sequence(),Instant.ofEpochMilli(now),"candidate");
        var frame=BmsMonitoringEvaluator.evaluate("str1",source,baseline(),ActiveCalibrationContext.none(),
                BmsMonitoringPolicy.defaults(),unknown,now);
        assertEquals(180.*.605/10.,frame.string().remainingDischargeHours(),.000001);
        assertEquals(source.stringSoc(),frame.string().batterySocPct());
    }

	private static ModeEvidence mode(BmsCalculationSnapshot snapshot, OperatingMode mode) {
		return new ModeEvidence(mode, ModeSource.TELEMETRY_INFERENCE, Instant.ofEpochMilli(snapshot.capturedAt()),
				snapshot.generation(), snapshot.sequence(), ModeQuality.VALID, "test");
	}

	static BmsCalculationSnapshot snapshot(long capturedAt, double voltage, double current,
			int firstResistance, double firstSoh) {
		var cells = Map.of(
				1, new BmsCalculationSnapshot.Cell(1, 1.8, 25.0, firstResistance, 60.0, firstSoh, 1_800.0, null),
				2, new BmsCalculationSnapshot.Cell(2, 1.9, 25.0, 1_800, 61.0, 95.0, 1_800.0, null));
		return new BmsCalculationSnapshot(UUID.randomUUID(), 7, capturedAt, 2, 25.0, current, capturedAt,
				CurrentQuality.FRESH, null, 60.5, 90.0, voltage, voltage / 2.0, 1.85, 25.0, 2_050.0,
				1.9, 2, 1.8, 1, 25.0, 1, 25.0, 1, firstResistance, 1, 1_800, 2, cells, null);
	}

	private static BmsCalculationSnapshot withFirstCell(BmsCalculationSnapshot source, long measuredAt,
			CellQuality quality, String warning) {
		var cells = new java.util.LinkedHashMap<>(source.cells());
		var first = cells.get(1);
		cells.put(1, new BmsCalculationSnapshot.Cell(first.cellId(), first.voltage(), first.temperature(),
				first.internalResistance(), first.soc(), first.soh(), first.ir(), warning, first.socEstimator(),
				first.sohEstimator(), measuredAt, quality));
		var second = cells.get(2);
		cells.put(2, new BmsCalculationSnapshot.Cell(second.cellId(), second.voltage(), second.temperature(),
				second.internalResistance(), second.soc(), second.soh(), second.ir(), second.availabilityWarning(),
				second.socEstimator(), second.sohEstimator(), source.capturedAt(), CellQuality.FRESH));
		return new BmsCalculationSnapshot(source.generation(), source.sequence(), source.capturedAt(),
				source.configuredCellCount(), source.ambientTemperature(), source.stringCurrent(), source.currentMeasuredAt(),
				source.currentQuality(), source.currentWarning(), source.stringSoc(), source.stringSoh(),
				source.stringVoltage(), source.midpointVoltage(), source.averageVoltage(), source.averageTemperature(),
				source.averageResistance(), source.maxVoltage(), source.maxVoltageCellIndex(), source.minVoltage(),
				source.minVoltageCellIndex(), source.maxTemperature(), source.maxTemperatureCellIndex(),
				source.minTemperature(), source.minTemperatureCellIndex(), source.maxResistance(),
				source.maxResistanceCellIndex(), source.minResistance(), source.minResistanceCellIndex(), cells,
				source.stringWarning(), source.socEstimator(), source.sohEstimator());
	}

	private static int signed32(Map<Integer, Integer> registers, int address) {
		return registers.get(address) << 16 | registers.get(address + 1);
	}

	static InitialBaselineReferenceDataset baseline() {
		return baseline(List.of(
				new InitialBaselineReferenceDataset.CellMeasurement(1, 2.3, 25.0, 1_800, 100.0, 100.0, "VALID", null),
				new InitialBaselineReferenceDataset.CellMeasurement(2, 2.3, 25.0, 1_800, 100.0, 100.0, "VALID", null)));
	}

	private static InitialBaselineReferenceDataset baseline(List<InitialBaselineReferenceDataset.CellMeasurement> cells) {
		var snapshot = new InitialBaselineReferenceDataset.PersistedSnapshot(1, 2, 0, UUID.randomUUID(), 1,
				Instant.EPOCH, 0.1, 0.1, 253.0, 126.5, 2.3, 25.0, 25.0, cells);
		var evidence = Map.of("CHARGER_OUTPUT_CURRENT",
				new InitialBaselineReferenceDataset.Evidence(1, "CHARGER_OUTPUT_CURRENT", "PASS", 0.1, "A", 1L,
						Instant.EPOCH));
		return new InitialBaselineReferenceDataset(42, UUID.randomUUID(), "str1", 2, 200.0, Instant.EPOCH,
				Instant.EPOCH, UUID.randomUUID(), new InitialBaselineReferenceDataset.CurveVersion(3, 2, 0, 1, 200.0,
						180.0, 190.0, 2, 0, "hash", Instant.EPOCH), snapshot, snapshot, evidence, List.of(), List.of());
	}
}
