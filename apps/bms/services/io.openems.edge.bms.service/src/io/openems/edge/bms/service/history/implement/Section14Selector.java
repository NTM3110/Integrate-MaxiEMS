package io.openems.edge.bms.service.history.implement;

import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import io.openems.edge.bms.service.history.model.Section14Selection;
import io.openems.edge.bms.service.history.model.Section14Selection.Code;
import io.openems.edge.bms.service.history.model.Section14Selection.Reason;
import io.openems.edge.bms.service.history.model.Section14Selection.State;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.CurrentQuality;

/** Pure section-14 scheduler driven by fresh physical observations, not cycle ticks. */
public final class Section14Selector {
	public static final int POLICY_VERSION=2;
	public static final int DEFAULT_FAST_MINUTES = 5;
	public static final int DEFAULT_FAST_LIMIT_MINUTES = 24 * 60;
	public static final double CURRENT_CAPACITY_FRACTION=.1,LOW_FLOAT_FRACTION=.85,HIGH_FLOAT_FRACTION=1.10;
	private Section14Selector() { }
	public record Context(double ratedCapacityAh, double stringFloatVoltageV, double currentDeadbandA,
			int configuredCellCount, int freshnessSeconds, int fastMinutes, int fastLimitMinutes) {
		public Context(double ratedCapacityAh, double stringFloatVoltageV, double currentDeadbandA,
				int configuredCellCount, int freshnessSeconds) {
			this(ratedCapacityAh, stringFloatVoltageV, currentDeadbandA, configuredCellCount, freshnessSeconds,
					DEFAULT_FAST_MINUTES, DEFAULT_FAST_LIMIT_MINUTES);
		}
		public Context {
			if (!Double.isFinite(ratedCapacityAh) || ratedCapacityAh <= 0 || !Double.isFinite(stringFloatVoltageV)
					|| !Double.isFinite(currentDeadbandA) || currentDeadbandA < 0 || configuredCellCount < 1 || freshnessSeconds < 1
					|| fastMinutes < 1 || fastMinutes > 60 || fastLimitMinutes < 1)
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
		nextPeriodic = clockBoundary(nextPeriodic == null ? at : nextPeriodic, 30);
		boolean periodic = !at.isBefore(nextPeriodic);
		boolean validCurrent = validCurrent(frame, context.freshnessSeconds(), now);
		Double current = validCurrent ? frame.string().batteryCurrentA() : null;
		boolean discharge = current != null && current > context.currentDeadbandA();
		double threshold = context.ratedCapacityAh() * CURRENT_CAPACITY_FRACTION;
		Boolean currentAbove = validCurrent ? discharge && current > threshold : null;
		var currentEpisode = excursion(at, currentAbove, previous.currentExcursionStartedAt(), previous.currentAbove(),
				previous.currentEpisode(), previous.nextCurrentDueAt(), context);
		double reference = context.stringFloatVoltageV();
		var voltage = frame.string().batteryVoltageV();
		boolean complete = frame.cells().size() == context.configuredCellCount()
				&& frame.cells().values().stream().allMatch(cell -> cell.quality() == BmsMonitoringSnapshot.CellMeasurementQuality.FRESH);
		Boolean voltageOutside = complete && finite(voltage) && reference > 0
				? voltage < reference * LOW_FLOAT_FRACTION || voltage > reference * HIGH_FLOAT_FRACTION : null;
		var voltageEpisode = excursion(at, voltageOutside, previous.voltageExcursionStartedAt(), previous.voltageOutside(),
				previous.voltageEpisode(), previous.nextVoltageDueAt(), context);
		boolean save = periodic || currentEpisode.dueAt() != null || voltageEpisode.dueAt() != null;
		if (periodic) {
			long occurrence = nextPeriodic.getEpochSecond() / (30 * 60);
			reasons.add(new Reason(Code.PERIODIC_30M, occurrence, nextPeriodic, null, null, null, null));
			if (discharge) {
				reasons.add(new Reason(Code.DISCHARGING_30M, occurrence, nextPeriodic,
						context.currentDeadbandA(), current, null, null));
			}
			nextPeriodic = clockBoundary(at.plusNanos(1), 30);
		}
		if (save && Boolean.TRUE.equals(currentAbove)) {
			reasons.add(new Reason(Code.CURRENT_ABOVE_0_1C, currentEpisode.number(), currentEpisode.dueAt(),
					threshold, current, context.ratedCapacityAh(), null));
		}
		if (save && Boolean.TRUE.equals(voltageOutside)) {
			double limit = voltage < reference ? reference * LOW_FLOAT_FRACTION : reference * HIGH_FLOAT_FRACTION;
			reasons.add(new Reason(Code.VOLTAGE_OUTSIDE_FLOAT_BAND, voltageEpisode.number(), voltageEpisode.dueAt(),
					limit, voltage, reference, null));
		}
		return new Section14Selection(reasons, new State(frame.sourceGeneration(), frame.sourceSequence(), at,
				nextPeriodic, currentEpisode.nextDueAt(), currentEpisode.number(), voltageEpisode.number(), previous.currentPhase(),
				currentEpisode.outside(), voltageEpisode.outside(), currentEpisode.startedAt(), voltageEpisode.startedAt(),
				voltageEpisode.nextDueAt()),
				discharge);
	}

	private record Excursion(boolean outside, long number, Instant startedAt, Instant dueAt, Instant nextDueAt) {
	}

	private static Excursion excursion(Instant at, Boolean outside, Instant startedAt, boolean previouslyOutside,
			long number, Instant nextDue, Context context) {
		if (outside == null) {
			return new Excursion(previouslyOutside, number, startedAt, null, nextDue);
		}
		if (!outside) {
			return new Excursion(false, number, null, null, null);
		}
		if (!previouslyOutside || startedAt == null) {
			return new Excursion(true, number + 1, at, at, clockBoundary(at.plusNanos(1), context.fastMinutes()));
		}
		if (!at.isBefore(startedAt.plusSeconds(context.fastLimitMinutes() * 60L))) {
			return new Excursion(true, number, startedAt, null, null);
		}
		if (nextDue == null) {
			nextDue = clockBoundary(startedAt.plusNanos(1), context.fastMinutes());
		}
		if (at.isBefore(nextDue)) {
			return new Excursion(true, number, startedAt, null, nextDue);
		}
		return new Excursion(true, number, startedAt, nextDue, clockBoundary(at.plusNanos(1), context.fastMinutes()));
	}

	private static Instant clockBoundary(Instant at, int minutes) {
		var local = at.atZone(ZoneId.systemDefault());
		var minute = local.truncatedTo(ChronoUnit.MINUTES);
		if (local.equals(minute) && minute.getMinute() % minutes == 0) {
			return at;
		}
		int remainingInHour = 60 - minute.getMinute();
		int untilNext = minutes - minute.getMinute() % minutes;
		return minute.plusMinutes(Math.min(remainingInHour, untilNext)).toInstant();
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
