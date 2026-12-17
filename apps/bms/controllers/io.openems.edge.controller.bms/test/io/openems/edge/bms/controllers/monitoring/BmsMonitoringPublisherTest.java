package io.openems.edge.bms.controllers.monitoring;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

import org.junit.Test;

import io.openems.edge.bms.service.monitoring.model.ActiveCalibrationContext;
import io.openems.edge.bms.service.monitoring.model.AlarmPolicy;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.ModeQuality;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.Alarm;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.AlarmEvaluation;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.OperatingMode;
import io.openems.edge.bms.service.reference.model.ApprovedTestReference;

public class BmsMonitoringPublisherTest {

	@Test
	public void savedHighVoltageThresholdIsAppliedToTheSameFreshMeasurement() {
		var publisher = new BmsMonitoringPublisher();
		long capturedAt = 1_000_000L;
		var source = BmsMonitoringEvaluatorTest.snapshot(capturedAt, 240.8, 0.1, 1_800, 95.0);
		var context = ActiveCalibrationContext.none();
		var defaults = AlarmPolicy.Thresholds.defaults();
		var lowered = new AlarmPolicy.Thresholds(defaults.lowCellDeviationFraction(),
				defaults.highCellDeviationFraction(), defaults.batteryVoltageLowV(), 210.0,
				defaults.resistanceBaselineMultiplier(), defaults.cellTemperatureAboveAverageC(),
				defaults.cellTemperatureAboveAmbientC(), defaults.floatCurrentBaselineMultiplier(),
				defaults.chargeOvercurrentCapacityFraction(), defaults.lowSocPct(),
				defaults.highAmbientTemperatureC(), defaults.midpointImbalanceV());
		var initial = BmsMonitoringPolicy.defaults();
		var before = publisher.evaluate("str1", source, null, context,
				initial.with(new AlarmPolicy("str1", 1, AlarmPolicy.Mode.CUSTOM, lowered, null, null), 160.0),
				capturedAt);
		var alarm = Alarm.BATTERY_VOLTAGE_HIGH;
		assertTrue(before.activeAlarms().contains(alarm));
		assertEquals(210.0, before.thresholds().batteryVoltageHighV(), 0.0);

		var after = publisher.evaluate("str1", source, null, context,
				initial.with(new AlarmPolicy("str1", 2, AlarmPolicy.Mode.CUSTOM, defaults, null, null), 160.0),
				capturedAt + 1);
		assertEquals(before.sourceGeneration(), after.sourceGeneration());
		assertEquals(before.sourceSequence(), after.sourceSequence());
		assertEquals(before.publicationRevision() + 1, after.publicationRevision());
		assertEquals(240.8, after.string().batteryVoltageV(), 0.0);
		assertEquals(242.0, after.thresholds().batteryVoltageHighV(), 0.0);
		assertEquals(2, after.thresholds().policyVersion());
		assertEquals(AlarmEvaluation.AVAILABLE, after.alarmEvaluations().get(alarm));
		assertFalse(after.activeAlarms().contains(alarm));
	}

	@Test
	public void startupWaitsWithoutSensorAlarmAndLaterOutageRetainsMeasurementIdentity() {
		var publisher = new BmsMonitoringPublisher();
		long now = 1_000_000L;
		var source = BmsMonitoringEvaluatorTest.snapshot(now, 253.0, 0.1, 1_800, 95.0);
		var context = ActiveCalibrationContext.none();
		var policy = BmsMonitoringPolicy.defaults();
		var missing = publisher.evaluate("str1", null, null, context, policy, now);
		assertTrue(missing.stale());
		assertFalse(missing.activeAlarms().contains(Alarm.SENSOR_MODULE_FAILURE));
		assertNull(missing.calculationSnapshot());
		assertNull(missing.string().batteryVoltageV());
		assertTrue(missing.cells().isEmpty());
		assertEquals(AlarmEvaluation.UNAVAILABLE, missing.alarmEvaluations().get(Alarm.SENSOR_MODULE_FAILURE));
		for (var alarm : Alarm.values()) {
			if (alarm != Alarm.SENSOR_MODULE_FAILURE) {
				assertEquals(AlarmEvaluation.UNAVAILABLE, missing.alarmEvaluations().get(alarm));
			}
		}
		assertSame(missing, publisher.evaluate("str1", null, null, context, policy, now + 1));
		var first = publisher.evaluate("str1", source, null, context, policy, now);
		assertEquals(missing.publicationRevision() + 1, first.publicationRevision());
		assertFalse(first.activeAlarms().contains(Alarm.SENSOR_MODULE_FAILURE));
		var outage = publisher.evaluate("str1", null, null, context, policy, now + 1);
		assertTrue(outage.stale());
		assertTrue(outage.activeAlarms().contains(Alarm.SENSOR_MODULE_FAILURE));
		assertEquals(ModeQuality.STALE, outage.operatingMode().quality());
		assertSame(source, outage.calculationSnapshot());
		assertEquals(first.capturedAt(), outage.capturedAt());
		assertEquals(first.publicationRevision() + 1, outage.publicationRevision());
		assertSame(outage, publisher.evaluate("str1", null, null, context, policy, now + 2));
		var recovered = publisher.evaluate("str1", source, null, context, policy, now + 3);
		assertFalse(recovered.stale());
		assertFalse(recovered.activeAlarms().contains(Alarm.SENSOR_MODULE_FAILURE));
		assertEquals(outage.publicationRevision() + 1, recovered.publicationRevision());
		assertEquals(first.sourceSequence(), recovered.sourceSequence());
	}

	@Test
	public void completedFailedAcquisitionArmsFaultEvenWithoutCalculatedSnapshot() {
		var publisher=new BmsMonitoringPublisher();var context=ActiveCalibrationContext.none();var policy=BmsMonitoringPolicy.defaults();
		long now=1_000_000L;
		var waiting=publisher.evaluate("str1",null,null,context,policy,now,false,null,Double.NaN,false);
		assertFalse(waiting.activeAlarms().contains(Alarm.SENSOR_MODULE_FAILURE));
		var failed=publisher.evaluate("str1",null,null,context,policy,now+1000,false,null,Double.NaN,true);
		assertTrue(failed.activeAlarms().contains(Alarm.SENSOR_MODULE_FAILURE));
		assertEquals(AlarmEvaluation.AVAILABLE,failed.alarmEvaluations().get(Alarm.SENSOR_MODULE_FAILURE));
		assertEquals(waiting.publicationRevision()+1,failed.publicationRevision());
		assertSame(failed,publisher.evaluate("str1",null,null,context,policy,now+2000,false,null,Double.NaN,false));
	}

	@Test
	public void unchangedPollsReusePublicationAndStaleTransitionRetainsSourceIdentity() {
		var publisher = new BmsMonitoringPublisher();
		long now = 1_000_000L;
		var source = BmsMonitoringEvaluatorTest.snapshot(now, 253.0, 0.1, 1_800, 95.0);
		var context = ActiveCalibrationContext.none();
		var policy = BmsMonitoringPolicy.defaults();
		var first = publisher.evaluate("str1", source, null, context, policy, now);
		assertFalse(first.referenceAvailable());
		assertEquals(OperatingMode.UNKNOWN, first.operatingMode().mode());
		assertSame(first, publisher.evaluate("str1", source, null, context, policy, now + 10_000));
		var stale = publisher.evaluate("str1", source, null, context, policy, now + 61_000);
		assertTrue(stale.stale());
		assertEquals(first.publicationRevision() + 1, stale.publicationRevision());
		assertEquals(first.publicationGeneration(), stale.publicationGeneration());
		assertEquals(first.sourceGeneration(), stale.sourceGeneration());
		assertEquals(first.sourceSequence(), stale.sourceSequence());
		assertEquals(Instant.ofEpochMilli(now), stale.capturedAt());
		assertEquals(ModeQuality.STALE, stale.operatingMode().quality());
		assertSame(stale, publisher.evaluate("str1", source, null, context, policy, now + 62_000));
		var recoveredSource = BmsMonitoringEvaluatorTest.snapshot(now + 63_000, 253.0, 0.1, 1_800, 95.0);
		var recovered = publisher.evaluate("str1", recoveredSource, null, context, policy, now + 63_000);
		assertFalse(recovered.stale());
		assertFalse(recovered.activeAlarms().contains(Alarm.SENSOR_MODULE_FAILURE));
		assertEquals(stale.publicationRevision() + 1, recovered.publicationRevision());
	}

	@Test
	public void referenceArrivalReplacementAndRemovalReevaluateSameMeasurement() {
		var publisher = new BmsMonitoringPublisher();
		long now = 1_000_000L;
		var source = BmsMonitoringEvaluatorTest.snapshot(now, 253.0, 0.1, 1_800, 95.0);
		var context = ActiveCalibrationContext.none();
		var policy = BmsMonitoringPolicy.defaults();
		var first = publisher.evaluate("str1", source, null, context, policy, now);
		var baseline = BmsMonitoringEvaluatorTest.baseline();
		var arrived = publisher.evaluate("str1", source, baseline, context, policy, now + 1);
		assertTrue(arrived.referenceAvailable());
		assertEquals(first.publicationRevision() + 1, arrived.publicationRevision());
		assertEquals(OperatingMode.UNKNOWN, arrived.operatingMode().mode());
		assertSame(arrived, publisher.evaluate("str1", source, baseline, context, policy, now + 2));
		var replacement = BmsMonitoringEvaluatorTest.baseline();
		var replaced = publisher.evaluate("str1", source, replacement, context, policy, now + 3);
		assertEquals(arrived.publicationRevision() + 1, replaced.publicationRevision());
		var removed = publisher.evaluate("str1", source, null, context, policy, now + 4);
		assertFalse(removed.referenceAvailable());
		assertEquals(replaced.publicationRevision() + 1, removed.publicationRevision());
		assertSame(source, removed.calculationSnapshot());
	}

	@Test
	public void floatModeUsesApprovedVoltageIndependentlyOfSelectedCapacityBaseline() {
		var publisher = new BmsMonitoringPublisher();
		long now = 1_000_000L;
		var first = BmsMonitoringEvaluatorTest.snapshot(now, 260.0, 0.5, 1_800, 95.0);
		var next = BmsMonitoringEvaluatorTest.snapshot(now + 61_000, 260.0, 0.5, 1_800, 95.0);
		var olderCapacity = BmsMonitoringEvaluatorTest.baseline();
		var context = ActiveCalibrationContext.none();
		var policy = BmsMonitoringPolicy.defaults();
		var identity = new ApprovedTestReference.Identity(83, "SIX_MONTH_INSPECTION", Instant.EPOCH, 132L);
		var latest = new ApprovedTestReference(identity, null, BigDecimal.valueOf(260), BigDecimal.valueOf(0.1),
				null, null, null, null, Map.of());

		publisher.evaluate("str1", first, null, context, policy, now, true, latest, 246.0);
		var selected = publisher.evaluate("str1", next, olderCapacity, context, policy, now + 61_000,
				true, latest, 246.0);
		assertEquals(OperatingMode.FLOAT, selected.operatingMode().mode());
		assertTrue(selected.activeAlarms().contains(Alarm.FLOAT_CHARGE_OVERCURRENT));
		assertEquals(42, selected.reference().calibrationEventId());

		var missing = new ApprovedTestReference(identity, null, null, null, null, null, null, null, Map.of());
		var fallback = publisher.evaluate("str1", next, olderCapacity, context, policy, now + 61_001,
				true, missing, 260.0);
		assertEquals(OperatingMode.FLOAT, fallback.operatingMode().mode());
		assertEquals(AlarmEvaluation.INVALID, fallback.alarmEvaluations().get(Alarm.FLOAT_CHARGE_OVERCURRENT));

		var newReference = new ApprovedTestReference(identity, null, BigDecimal.valueOf(250), BigDecimal.valueOf(0.1),
				null, null, null, null, Map.of());
		var reset = publisher.evaluate("str1", next, olderCapacity, context, policy, now + 61_002,
				true, newReference, 260.0);
		assertEquals(ModeQuality.CANDIDATE, reset.operatingMode().quality());
		assertEquals(OperatingMode.UNKNOWN, reset.operatingMode().mode());
	}

	@Test
	public void activeContextAndPolicyChangesArePublishedWithoutANewAcquisition() {
		var publisher = new BmsMonitoringPublisher();
		long now = 1_000_000L;
		var source = BmsMonitoringEvaluatorTest.snapshot(now, 253.0, 50.0, 1_800, 95.0);
		var policy = BmsMonitoringPolicy.defaults();
		var first = publisher.evaluate("str1", source, null, ActiveCalibrationContext.none(), policy, now);
		var context = new ActiveCalibrationContext(42L, 2L, 3L, "INITIAL_BASELINE", "RECHARGE",
				"RECOVERY_CHARGE_TO_VBOOST", 40.0);
		var active = publisher.evaluate("str1", source, null, context, policy, now + 1);
		assertEquals(OperatingMode.CHARGING, active.operatingMode().mode());
		assertEquals(40.0, active.thresholds().chargeOvercurrentA(), 0.0);
		assertEquals(first.publicationRevision() + 1, active.publicationRevision());
		var updated = new ActiveCalibrationContext(42L, 2L, 3L, "INITIAL_BASELINE", "RECHARGE",
				"RECOVERY_CHARGE_TO_VBOOST", 60.0);
		var changed = publisher.evaluate("str1", source, null, updated, policy, now + 2);
		assertEquals(60.0, changed.thresholds().chargeOvercurrentA(), 0.0);
		assertEquals(active.publicationRevision() + 1, changed.publicationRevision());
		publisher.reset();
		var restarted = publisher.evaluate("str1", source, null, updated, policy, now + 3);
		assertNotEquals(changed.publicationGeneration(), restarted.publicationGeneration());
		assertEquals(1L, restarted.publicationRevision());
	}
}
