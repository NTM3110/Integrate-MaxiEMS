package io.openems.edge.bms.service.history.implement;

import java.time.Instant;
import java.util.ArrayList;
import io.openems.edge.bms.service.history.model.Section14Selection;
import io.openems.edge.bms.service.history.model.Section14Selection.Code;
import io.openems.edge.bms.service.history.model.Section14Selection.Reason;
import io.openems.edge.bms.service.history.model.Section14Selection.State;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.CurrentQuality;

/** Pure section-14 scheduler driven by fresh physical observations, not cycle ticks. */
public final class Section14Selector {
	public static final int POLICY_VERSION=1;
	public static final long PERIODIC_SECONDS=1800,CURRENT_SECONDS=300;
	public static final double CURRENT_CAPACITY_FRACTION=.1,LOW_FLOAT_FRACTION=.85,HIGH_FLOAT_FRACTION=1.10;
	private Section14Selector() { }
	public record Context(double ratedCapacityAh, double stringFloatVoltageV, double currentDeadbandA,
			int configuredCellCount, int freshnessSeconds) {
		public Context {
			if (!Double.isFinite(ratedCapacityAh) || ratedCapacityAh <= 0 || !Double.isFinite(stringFloatVoltageV)
					|| !Double.isFinite(currentDeadbandA) || currentDeadbandA < 0 || configuredCellCount < 1 || freshnessSeconds < 1)
				throw new IllegalArgumentException("Invalid section14 context");
		}
	}
	public static Section14Selection select(BmsMonitoringSnapshot frame, State previous, Context context, Instant now) {
		if (previous == null) previous = State.empty();
		if (frame == null || frame.stale() || frame.capturedAt().isAfter(now)
				|| frame.capturedAt().plusSeconds(context.freshnessSeconds()).compareTo(now) <= 0
				|| frame.sourceGeneration().equals(BmsMonitoringSnapshot.NO_SOURCE_GENERATION)
				|| frame.sourceGeneration().equals(previous.generation()) && frame.sourceSequence() <= previous.sequence()
				|| previous.capturedAt() != null && frame.capturedAt().isBefore(previous.capturedAt()))
			return new Section14Selection(java.util.List.of(), previous, false);
		var at = frame.capturedAt();
		var reasons = new ArrayList<Reason>();
		var nextPeriodic = previous.nextPeriodicDueAt();
		var nextCurrent = previous.nextCurrentDueAt();
		boolean validCurrent = validCurrent(frame,context.freshnessSeconds(),now);
		// Monitoring values already use normalized domain current: positive discharge, negative charge.
		var current = validCurrent ? frame.string().batteryCurrentA() : null;
		boolean discharge = current != null && current > context.currentDeadbandA();
		boolean periodic = nextPeriodic == null || !at.isBefore(nextPeriodic);
		if (periodic) {
			reasons.add(new Reason(Code.PERIODIC_30M, at.getEpochSecond() / PERIODIC_SECONDS, nextPeriodic, null, null, null, null));
			if (discharge) reasons.add(new Reason(Code.DISCHARGING_30M, at.getEpochSecond() / PERIODIC_SECONDS,
					nextPeriodic, context.currentDeadbandA(), current, null, null));
			nextPeriodic = at.plusSeconds(PERIODIC_SECONDS);
		}
		var phase = previous.currentPhase();
		var above = previous.currentAbove();
		long currentEpisode = previous.currentEpisode();
		if (validCurrent) {
			var nextPhase = current > context.currentDeadbandA() ? "DISCHARGING"
					: current < -context.currentDeadbandA() ? "CHARGING" : "IDLE";
			boolean nextAbove = Math.abs(current) > CURRENT_CAPACITY_FRACTION * context.ratedCapacityAh();
			if (!"IDLE".equals(nextPhase) && !nextPhase.equals(phase)) {
				currentEpisode++;
				reasons.add(new Reason(Code.CURRENT_RESUMED, currentEpisode, null, context.currentDeadbandA(), current, null, null));
			}
			if (nextAbove && !above) {
				if (!reasons.stream().anyMatch(reason -> reason.code() == Code.CURRENT_RESUMED)) currentEpisode++;
				reasons.add(new Reason(Code.CURRENT_ABOVE_0_1C, currentEpisode, null,
						context.ratedCapacityAh() * CURRENT_CAPACITY_FRACTION, current, context.ratedCapacityAh(), null));
			}
			if (nextCurrent == null || !at.isBefore(nextCurrent)) {
				reasons.add(new Reason(Code.CURRENT_5M, at.getEpochSecond() / CURRENT_SECONDS, nextCurrent, null, current, null, null));
				nextCurrent = at.plusSeconds(CURRENT_SECONDS);
			}
			phase = nextPhase; above = nextAbove;
		}
		boolean outside = previous.voltageOutside(); long voltageEpisode = previous.voltageEpisode();
		boolean complete = frame.cells().size() == context.configuredCellCount()
				&& frame.cells().values().stream().allMatch(cell -> cell.quality() == BmsMonitoringSnapshot.CellMeasurementQuality.FRESH);
		if (complete && finite(frame.string().batteryVoltageV()) && context.stringFloatVoltageV() > 0) {
			double voltage = frame.string().batteryVoltageV(), reference = context.stringFloatVoltageV();
			boolean nextOutside = voltage < reference * LOW_FLOAT_FRACTION || voltage > reference * HIGH_FLOAT_FRACTION;
			if (nextOutside && !outside) reasons.add(new Reason(Code.VOLTAGE_OUTSIDE_FLOAT_BAND, ++voltageEpisode,
					null, voltage < reference * LOW_FLOAT_FRACTION ? reference * LOW_FLOAT_FRACTION : reference * HIGH_FLOAT_FRACTION, voltage, reference, null));
			outside = nextOutside;
		}
		return new Section14Selection(reasons, new State(frame.sourceGeneration(), frame.sourceSequence(), at,
				nextPeriodic, nextCurrent, currentEpisode, voltageEpisode, phase, above, outside), discharge);
	}
	/** Shared by selection and persistence projection, using the caller's observation clock. */
	public static boolean validCurrent(BmsMonitoringSnapshot frame,int freshnessSeconds,Instant now) {
		return frame.currentQuality()==CurrentQuality.FRESH
				&& (frame.calculationSnapshot()==null||frame.calculationSnapshot().currentWarning()==null)
				&& frame.currentMeasuredAt()!=null && frame.currentMeasuredAt()<=now.toEpochMilli()
				&& now.toEpochMilli()-frame.currentMeasuredAt()<freshnessSeconds*1000L
				&& finite(frame.string().batteryCurrentA());
	}

	private static boolean finite(Double value) { return value != null && Double.isFinite(value); }
}
