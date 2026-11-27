package io.openems.edge.bms.controllers.monitoring;

import java.util.Objects;
import java.util.UUID;

import io.openems.edge.bms.service.calibration.model.InitialBaselineReferenceDataset;
import io.openems.edge.bms.service.monitoring.model.ActiveCalibrationContext;
import io.openems.edge.bms.service.monitoring.model.BmsCurrentDirectionMapping;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;
import io.openems.edge.bms.service.reference.model.ApprovedTestReference;

/** Coalesces scheduler ticks while retaining changes independent of acquisition. */
final class BmsMonitoringPublisher {

	private final BmsOperatingModeResolver modeResolver = new BmsOperatingModeResolver();
	private UUID generation = UUID.randomUUID();
	private long revision;
	private boolean acquisitionAttempted;
	private BmsMonitoringSnapshot latest;
	private InitialBaselineReferenceDataset lastBaseline;
	private BmsMonitoringPolicy lastPolicy;
	private ApprovedTestReference lastTestReference;
	private boolean lastUsesApprovedTestReference;
	private double lastModeFloatVoltageV = Double.NaN;

	BmsMonitoringSnapshot evaluate(String stringKey, BmsCalculationSnapshot source,
			InitialBaselineReferenceDataset baseline, ActiveCalibrationContext context,
			BmsMonitoringPolicy policy, BmsCurrentDirectionMapping direction, long nowMillis) {
		return this.evaluate(stringKey, source, baseline, context, policy, direction, nowMillis, false, null, Double.NaN);
	}

	BmsMonitoringSnapshot evaluate(String stringKey, BmsCalculationSnapshot source,
			InitialBaselineReferenceDataset baseline, ActiveCalibrationContext context,
			BmsMonitoringPolicy policy, BmsCurrentDirectionMapping direction, long nowMillis,
			boolean usesApprovedTestReference, ApprovedTestReference testReference, double configuredFloatVoltageV) {
		return evaluate(stringKey, source, baseline, context, policy, direction, nowMillis,
				usesApprovedTestReference, testReference, configuredFloatVoltageV, source != null);
	}

	BmsMonitoringSnapshot evaluate(String stringKey, BmsCalculationSnapshot source,
			InitialBaselineReferenceDataset baseline, ActiveCalibrationContext context,
			BmsMonitoringPolicy policy, BmsCurrentDirectionMapping direction, long nowMillis,
			boolean usesApprovedTestReference, ApprovedTestReference testReference, double configuredFloatVoltageV,
			boolean acquisitionAttempted) {
		this.acquisitionAttempted |= acquisitionAttempted || source != null;
		if (context == null) context = ActiveCalibrationContext.none();
		boolean sourceUnavailable = source == null;
		if (sourceUnavailable) {
			source = this.latest == null ? null : this.latest.calculationSnapshot();
			if (source == null) {
				if (this.latest != null && this.latest.stringKey().equals(stringKey)
						&& Objects.equals(this.latest.activeCalibration(), context)
						&& Objects.equals(this.lastPolicy, policy)
						&& this.latest.currentDirectionMapping() == direction
						&& (this.latest.alarmEvaluations().get(BmsMonitoringSnapshot.Alarm.SENSOR_MODULE_FAILURE)
								== BmsMonitoringSnapshot.AlarmEvaluation.AVAILABLE) == this.acquisitionAttempted) return this.latest;
				this.latest = BmsMonitoringEvaluator.missingSource(stringKey, context, policy, direction,
						nowMillis, !this.acquisitionAttempted).withPublication(this.generation, ++this.revision);
				this.lastPolicy = policy;
				return this.latest;
			}
		}
		boolean stale = sourceUnavailable
				|| nowMillis - source.capturedAt() >= policy.snapshotFreshnessSeconds() * 1_000L;
		var previous = this.latest;
		boolean contextChanged = previous == null || !Objects.equals(previous.activeCalibration(), context);
		boolean baselineChanged = !Objects.equals(this.lastBaseline, baseline);
		boolean policyChanged = !Objects.equals(this.lastPolicy, policy);
		boolean testReferenceChanged = this.lastUsesApprovedTestReference != usesApprovedTestReference
				|| !Objects.equals(this.lastTestReference, testReference);
		double floatVoltage = modeFloatVoltageV(baseline, usesApprovedTestReference, testReference, configuredFloatVoltageV);
		boolean modeReferenceChanged = Double.compare(this.lastModeFloatVoltageV, floatVoltage) != 0;
		if (previous != null && Objects.equals(previous.calculationSnapshot(), source)
				&& previous.stale() == stale && !contextChanged && !baselineChanged && !policyChanged && !testReferenceChanged && !modeReferenceChanged
				&& previous.currentDirectionMapping() == direction && previous.stringKey().equals(stringKey)) {
			return previous;
		}
		if (contextChanged || policyChanged || modeReferenceChanged || !usesApprovedTestReference && baselineChanged
				|| previous != null && previous.currentDirectionMapping() != direction) {
			this.modeResolver.reset();
		}
		double current = source.stringCurrent() == null ? Double.NaN : direction.toDomainCurrent(source.stringCurrent());
		if (sourceUnavailable) this.modeResolver.reset();
		var mode = sourceUnavailable ? new BmsMonitoringSnapshot.ModeEvidence(
				BmsMonitoringSnapshot.OperatingMode.UNKNOWN, BmsMonitoringSnapshot.ModeSource.NONE,
				java.time.Instant.ofEpochMilli(nowMillis), source.generation(), source.sequence(),
				BmsMonitoringSnapshot.ModeQuality.STALE, "Calculator source is unavailable")
				: this.modeResolver.resolve(source, current, context,
				floatVoltage, policy, nowMillis);
		var candidate = BmsMonitoringEvaluator.evaluate(stringKey, source, baseline, context, policy, direction, mode,
				nowMillis, sourceUnavailable, usesApprovedTestReference, testReference).withPublication(this.generation, ++this.revision);
		this.lastBaseline = baseline;
		this.lastUsesApprovedTestReference = usesApprovedTestReference;
		this.lastTestReference = testReference;
		this.lastModeFloatVoltageV = floatVoltage;
		this.lastPolicy = policy;
		this.latest = candidate;
		return candidate;
	}

	private static double modeFloatVoltageV(InitialBaselineReferenceDataset capacityBaseline,
			boolean usesApprovedTestReference, ApprovedTestReference approvedTestReference, double configuredFloatVoltageV) {
		if (usesApprovedTestReference) {
			var approved = approvedTestReference == null ? null : approvedTestReference.floatVoltageV();
			if (approved != null && approved.signum() > 0 && Double.isFinite(approved.doubleValue())) {
				return approved.doubleValue();
			}
			return configuredFloatVoltageV;
		}
		var recoveryFloat = capacityBaseline == null ? null : capacityBaseline.recoveryFloatSnapshot();
		return recoveryFloat == null || recoveryFloat.stringVoltageV() == null ? Double.NaN : recoveryFloat.stringVoltageV();
	}

	void reset() {
		this.generation = UUID.randomUUID();
		this.revision = 0;
		this.acquisitionAttempted = false;
		this.latest = null;
		this.lastBaseline = null;
		this.lastUsesApprovedTestReference = false;
		this.lastTestReference = null;
		this.lastModeFloatVoltageV = Double.NaN;
		this.lastPolicy = null;
		this.modeResolver.reset();
	}
}
