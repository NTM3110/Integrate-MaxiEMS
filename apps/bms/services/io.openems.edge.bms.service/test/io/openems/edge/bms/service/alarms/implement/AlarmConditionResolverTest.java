package io.openems.edge.bms.service.alarms.implement;

import static org.junit.Assert.assertEquals;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.Test;

import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.CurrentQuality;
import io.openems.edge.bms.service.monitoring.model.ActiveCalibrationContext;
import io.openems.edge.bms.service.monitoring.model.BmsCurrentDirectionMapping;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.Alarm;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.AlarmDetail;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.CellMeasurementQuality;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.ModeEvidence;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.ModeQuality;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.ModeSource;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.OperatingMode;
import io.openems.edge.bms.service.alarms.implement.AlarmLifecycleStateMachine.Observation;

public class AlarmConditionResolverTest {

	@Test
	public void unknownModeSuspendsChargeAlarmAndValidModeClearsWithoutHysteresis() {

		assertEquals(Observation.SUSPENDED, AlarmConditionResolver.resolve(
				frame(OperatingMode.UNKNOWN, ModeQuality.UNAVAILABLE, -39.0, false, List.of()),
				Alarm.CHARGE_OVERCURRENT, null).observation());
		assertEquals(Observation.CLEAR, AlarmConditionResolver.resolve(
				frame(OperatingMode.CHARGING, ModeQuality.VALID, -39.0, false, List.of()),
				Alarm.CHARGE_OVERCURRENT, null).observation());
		assertEquals(Observation.CLEAR, AlarmConditionResolver.resolve(
				frame(OperatingMode.CHARGING, ModeQuality.VALID, -40.0, false, List.of()),
				Alarm.CHARGE_OVERCURRENT, null).observation());
	}

	@Test
	public void degradedFrameSuspendsNonSensorClearButRaisesSensorImmediately() {
		var sensor = new AlarmDetail(Alarm.SENSOR_MODULE_FAILURE, null, null, null, "stale");
		var frame = frame(OperatingMode.UNKNOWN, ModeQuality.STALE, null, true, List.of(sensor));
		assertEquals(Observation.SUSPENDED, AlarmConditionResolver.resolve(frame, Alarm.LOW_SOC, null).observation());
		assertEquals(Observation.ACTIVE, AlarmConditionResolver.resolve(frame, Alarm.SENSOR_MODULE_FAILURE,
				null).observation());
	}

	@Test
	public void retainedCurrentDoesNotClearCurrentOrModuleAlarm() {
		var fresh = frame(OperatingMode.CHARGING, ModeQuality.VALID, -10.0, false, List.of());
		var retained = new BmsMonitoringSnapshot(fresh.stringKey(), fresh.snapshotGeneration(),
				fresh.snapshotSequence(), fresh.capturedAt(), fresh.currentMeasuredAt(), CurrentQuality.RETAINED,
				false, fresh.reference(), fresh.string(), fresh.cells(), fresh.thresholds(),
				fresh.activeCalibration(), fresh.operatingMode(), fresh.currentDirectionMapping(),
				fresh.activeAlarms(), fresh.alarmMask(), fresh.alarmDetails(), fresh.qualityWarning());
		assertEquals(Observation.SUSPENDED,
				AlarmConditionResolver.resolve(retained, Alarm.CHARGE_OVERCURRENT, null).observation());
		assertEquals(Observation.SUSPENDED,
				AlarmConditionResolver.resolve(retained, Alarm.FLOAT_CHARGE_OVERCURRENT, null).observation());
		assertEquals(Observation.SUSPENDED,
				AlarmConditionResolver.resolve(retained, Alarm.SENSOR_MODULE_FAILURE, null).observation());
	}

	@Test
	public void qualityAndModeGateOverrideMalformedAlarmDetails() {
		var lowSoc = new AlarmDetail(Alarm.LOW_SOC, null, 60.0, 70.0, "malformed stale detail");
		var charge = new AlarmDetail(Alarm.CHARGE_OVERCURRENT, null, 45.0, 40.0,
				"malformed current detail without mode");
		var stale = frame(OperatingMode.UNKNOWN, ModeQuality.STALE, -45.0, true, List.of(lowSoc, charge));
		assertEquals(Observation.SUSPENDED, AlarmConditionResolver.resolve(stale, Alarm.LOW_SOC, null).observation());
		assertEquals(Observation.SUSPENDED, AlarmConditionResolver.resolve(stale, Alarm.CHARGE_OVERCURRENT, null).observation());

		var unknown = frame(OperatingMode.UNKNOWN, ModeQuality.UNAVAILABLE, -45.0, false, List.of(charge));
		assertEquals(Observation.SUSPENDED, AlarmConditionResolver.resolve(unknown, Alarm.CHARGE_OVERCURRENT,
				null).observation());
	}

	@Test
	public void degradedQualityRaisesSensorEvenWhenProducerDetailIsMissing() {
		var stale = frame(OperatingMode.UNKNOWN, ModeQuality.STALE, null, true, List.of());
		assertEquals(Observation.ACTIVE, AlarmConditionResolver.resolve(stale, Alarm.SENSOR_MODULE_FAILURE, null).observation());
	}

	@Test
	public void missingTcRaisesStringAlarmButOnlyFailedTaCellStaysActive() {
		var original = frame(OperatingMode.UNKNOWN, ModeQuality.UNAVAILABLE, null, false, List.of());
		var measuredAt = original.capturedAt().toEpochMilli();
		var healthy = new BmsMonitoringSnapshot.CellMeasurements(1, 2.2, 1_800.0, 25.0, null, null, null,
				null, null, null, measuredAt, 0L, CellMeasurementQuality.FRESH);
		var failed = new BmsMonitoringSnapshot.CellMeasurements(2, 2.2, 1_800.0, 25.0, null, null,
				"MODBUS_COMMUNICATION_FAILED", null, null, null, measuredAt - 1_000, 1_000L,
				CellMeasurementQuality.RETAINED);
		var frame = new BmsMonitoringSnapshot(original.stringKey(), original.snapshotGeneration(),
				original.snapshotSequence(), original.capturedAt(), null, CurrentQuality.MISSING, false,
				original.reference(), original.string(), Map.of(1, healthy, 2, failed), original.thresholds(),
				original.activeCalibration(), original.operatingMode(), original.currentDirectionMapping(),
				original.activeAlarms(), original.alarmMask(), original.alarmDetails(), "TC unavailable");
		var alarm = Alarm.SENSOR_MODULE_FAILURE;


		assertEquals(Observation.ACTIVE, AlarmConditionResolver.resolve(frame, alarm, null).observation());
		assertEquals(Observation.CLEAR, AlarmConditionResolver.resolve(frame, alarm, 1).observation());
		assertEquals(Observation.ACTIVE, AlarmConditionResolver.resolve(frame, alarm, 2).observation());
		assertEquals(Observation.SUSPENDED, AlarmConditionResolver.resolve(frame, alarm, 3).observation());
	}

	@Test
	public void failedCellSuspendsOnlyItsOwnAlarmWhileStringAlarmStillClears() {
		var original = frame(OperatingMode.IDLE, ModeQuality.VALID, 0.1, false, List.of());
		var retained = new BmsMonitoringSnapshot.CellMeasurements(1, 1.8, 1_800.0, 25.0,
				60.0, 90.0, "MODBUS_COMMUNICATION_FAILED", 2_250.0, null, null,
				original.capturedAt().toEpochMilli() - 1_000, 1_000L, CellMeasurementQuality.RETAINED);
		var frame = new BmsMonitoringSnapshot(original.stringKey(), original.snapshotGeneration(),
				original.snapshotSequence(), original.capturedAt(), original.currentMeasuredAt(),
				original.currentQuality(), false, original.reference(), original.string(), Map.of(1, retained),
				original.thresholds(), original.activeCalibration(), original.operatingMode(),
				original.currentDirectionMapping(), original.activeAlarms(), original.alarmMask(),
				original.alarmDetails(), original.qualityWarning());
		assertEquals(Observation.SUSPENDED, AlarmConditionResolver.resolve(frame, Alarm.LOW_CELL_VOLTAGE, 1).observation());
		assertEquals(Observation.CLEAR, AlarmConditionResolver.resolve(frame, Alarm.BATTERY_VOLTAGE_LOW, null).observation());
	}

	@Test
	public void clearEvidenceRecordsCurrentAppliedThreshold() {
		var value = frame(OperatingMode.FLOAT, ModeQuality.VALID, -0.25, false, List.of());
		var result = AlarmConditionResolver.resolve(value, Alarm.FLOAT_CHARGE_OVERCURRENT, null);
		assertEquals(0.3, result.threshold(), 0.000001);
		assertEquals(Observation.CLEAR, result.observation());
		var charge = AlarmConditionResolver.resolve(
				frame(OperatingMode.CHARGING, ModeQuality.VALID, -35.0, false, List.of()),
				Alarm.CHARGE_OVERCURRENT, null);
		assertEquals(40.0, charge.threshold(), 0.000001);
		assertEquals(Observation.CLEAR, charge.observation());
	}

	@Test
	public void optionalRecoveryMarginsUseCurrentThresholdAndPreserveItInEvidence() {
		var currentRule = new AlarmLifecyclePolicy.Rule(3, 1, 0.05,
				AlarmLifecyclePolicy.HysteresisUnit.THRESHOLD_FRACTION, false);
		var alarm = Alarm.CHARGE_OVERCURRENT;
		var normal = frame(OperatingMode.CHARGING, ModeQuality.VALID, -39.0, false, List.of());
		assertEquals(Observation.CLEAR, AlarmConditionResolver.resolve(normal, alarm, null).observation());
		assertEquals(Observation.ACTIVE,
				AlarmConditionResolver.resolve(normal, alarm, null, currentRule).observation());
		var recovered = frame(OperatingMode.CHARGING, ModeQuality.VALID, -38.0, false, List.of());
		var clear = AlarmConditionResolver.resolve(recovered, alarm, null, currentRule);
		assertEquals(Observation.CLEAR, clear.observation());
		assertEquals(40.0, clear.threshold(), 0.0);
		assertEquals(38.0, clear.observed(), 0.0);

		var outOfMode = frame(OperatingMode.IDLE, ModeQuality.VALID, -39.0, false, List.of());
		assertEquals(Observation.CLEAR,
				AlarmConditionResolver.resolve(outOfMode, alarm, null, currentRule).observation());

		var lowRule = new AlarmLifecyclePolicy.Rule(3, 1, 3.0, AlarmLifecyclePolicy.HysteresisUnit.ABSOLUTE, false);
		var voltageAlarm = Alarm.BATTERY_VOLTAGE_LOW;
		var withinMargin = withLowVoltageThreshold(recovered, 251);
		assertEquals(Observation.ACTIVE,
				AlarmConditionResolver.resolve(withinMargin, voltageAlarm, null, lowRule).observation());
		var atRecovery = withLowVoltageThreshold(recovered, 250);
		var lowClear = AlarmConditionResolver.resolve(atRecovery, voltageAlarm, null, lowRule);
		assertEquals(Observation.CLEAR, lowClear.observation());
		assertEquals(250.0, lowClear.threshold(), 0.0);
	}

	private static BmsMonitoringSnapshot withLowVoltageThreshold(BmsMonitoringSnapshot original, double lowVoltage) {
		var thresholds = new BmsMonitoringSnapshot.AppliedThresholds(0.15, 0.15, lowVoltage, 260, 1.25, 4, 6, 3,
				0.3, 40, 70, 40, 2);
		return new BmsMonitoringSnapshot(original.stringKey(), original.snapshotGeneration(),
				original.snapshotSequence(), original.capturedAt(), original.currentMeasuredAt(), original.currentQuality(),
				original.stale(), original.reference(), original.string(), original.cells(), thresholds,
				original.activeCalibration(), original.operatingMode(), original.currentDirectionMapping(),
				original.activeAlarms(), original.alarmMask(), original.alarmDetails(), original.qualityWarning());
	}

	private static BmsMonitoringSnapshot frame(OperatingMode mode, ModeQuality quality, Double current,
			boolean stale, List<AlarmDetail> details) {
		var generation = UUID.randomUUID();
		var at = Instant.parse("2026-09-07T00:00:00Z");
		var reference = new BmsMonitoringSnapshot.ReferenceIdentity(42, 2, 100, 0, 200, 201, "hash-42");
		var string = new BmsMonitoringSnapshot.StringMeasurements(253.0, 126.5, current, null, null, 2.2, 2.4,
				2.3, 2_000, 1_800.0, 25.0, 26.0, 25.5, 90.0, null, 88.0, 85.0);
		var thresholds = new BmsMonitoringSnapshot.AppliedThresholds(0.15, 0.15, 200, 242, 1.25, 4, 6, 3,
				0.3, 40, 70, 40, 2);
		var modeEvidence = new ModeEvidence(mode, ModeSource.TELEMETRY_INFERENCE, at, generation, 1, quality,
				"fixture");
		var alarms = details.isEmpty() ? Set.<Alarm>of() : Set.of(Alarm.SENSOR_MODULE_FAILURE);
		return new BmsMonitoringSnapshot("str1", generation, 1, at, at.toEpochMilli(),
				stale ? CurrentQuality.RETAINED : CurrentQuality.FRESH, stale, reference, string, Map.of(), thresholds,
				ActiveCalibrationContext.none(), modeEvidence, BmsCurrentDirectionMapping.NEGATIVE, alarms,
				alarms.stream().mapToInt(Alarm::mask).sum(), details, stale ? "stale" : null);
	}
}
