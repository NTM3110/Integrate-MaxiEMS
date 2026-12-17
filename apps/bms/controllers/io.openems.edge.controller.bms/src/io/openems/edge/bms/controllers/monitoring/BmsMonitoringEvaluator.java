package io.openems.edge.bms.controllers.monitoring;

import java.time.Instant;
import java.util.EnumSet;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.Cell;
import io.openems.edge.bms.service.monitoring.model.ActiveCalibrationContext;
import io.openems.edge.bms.service.monitoring.model.BmsCurrentDirectionMapping;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.Alarm;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.AlarmDetail;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.AlarmEvaluation;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.CellMeasurementQuality;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.ModeEvidence;
import io.openems.edge.bms.service.calibration.model.InitialBaselineReferenceDataset;
import io.openems.edge.bms.service.reference.model.ApprovedTestReference;

/** Pure function that derives the complete monitoring frame from one snapshot. */
public final class BmsMonitoringEvaluator {

	private BmsMonitoringEvaluator() {
	}

	/** Publish startup waiting or a post-acquisition source failure without inventing measurements. */
	static BmsMonitoringSnapshot missingSource(String stringKey, ActiveCalibrationContext context,
			BmsMonitoringPolicy policy, long nowMillis, boolean startupWaiting) {
		var evaluations = new EnumMap<Alarm, AlarmEvaluation>(Alarm.class);
		for (var alarm : Alarm.values()) evaluations.put(alarm, AlarmEvaluation.UNAVAILABLE);
		if (!startupWaiting) evaluations.put(Alarm.SENSOR_MODULE_FAILURE, AlarmEvaluation.AVAILABLE);
		var thresholds = new BmsMonitoringSnapshot.AppliedThresholds(policy.cellVoltageDeviationFraction(),
				policy.highCellDeviationFraction(), policy.batteryVoltageLowV(), policy.batteryVoltageHighV(),
				policy.resistanceBaselineMultiplier(), policy.cellTemperatureAboveAverageC(),
				policy.cellTemperatureAboveAmbientC(), policy.floatCurrentBaselineMultiplier(),
				(Double) null, (Double) null, policy.lowSocPct(), policy.highAmbientTemperatureC(),
				policy.midpointImbalanceV(),policy.alarmPolicyVersion());
		var string = new BmsMonitoringSnapshot.StringMeasurements(null, null, null, null, null, null, null,
				null, null, null, null, null, null, null, null, null, null);
		var reason = startupWaiting ? "Waiting for the first complete acquisition batch of all configured modules"
				: "Complete acquisition was attempted but no calculation snapshot is available";
		return new BmsMonitoringSnapshot(stringKey, BmsMonitoringSnapshot.NO_SOURCE_GENERATION, 0,
				Instant.ofEpochMilli(nowMillis), null, BmsCalculationSnapshot.CurrentQuality.MISSING, true,
				null, string, Map.of(), thresholds, context,
				BmsMonitoringSnapshot.ModeEvidence.unknown(BmsMonitoringSnapshot.NO_SOURCE_GENERATION, 0,
						Instant.ofEpochMilli(nowMillis), reason), BmsCurrentDirectionMapping.HUASU_TC,
				startupWaiting ? EnumSet.noneOf(Alarm.class) : EnumSet.of(Alarm.SENSOR_MODULE_FAILURE),
				startupWaiting ? 0 : Alarm.SENSOR_MODULE_FAILURE.mask(),
				startupWaiting ? List.of() : List.of(new AlarmDetail(Alarm.SENSOR_MODULE_FAILURE, null, null, null, reason)), reason,
				null, BmsMonitoringSnapshot.NO_SOURCE_GENERATION, 0, evaluations);
	}

	public static BmsMonitoringSnapshot evaluate(String stringKey, BmsCalculationSnapshot snapshot,
			InitialBaselineReferenceDataset baseline, ActiveCalibrationContext context,
			BmsMonitoringPolicy policy, ModeEvidence mode, long nowMillis) {
		return evaluate(stringKey, snapshot, baseline, context, policy, mode, nowMillis, false, false, null);
	}

	static BmsMonitoringSnapshot evaluate(String stringKey, BmsCalculationSnapshot snapshot,
			InitialBaselineReferenceDataset baseline, ActiveCalibrationContext context,
			BmsMonitoringPolicy policy, ModeEvidence mode, long nowMillis, boolean sourceUnavailable, boolean usesApprovedTestReference,
			ApprovedTestReference testReference) {
		if (snapshot == null) throw new IllegalArgumentException("snapshot is required");
		if (context == null) context = ActiveCalibrationContext.none();
		if (policy == null) policy = BmsMonitoringPolicy.defaults();
		if (mode == null) throw new IllegalArgumentException("operating mode evidence is required");

		var alarms = EnumSet.noneOf(Alarm.class);
		var details = new ArrayList<AlarmDetail>();
		var cells = new LinkedHashMap<Integer, BmsMonitoringSnapshot.CellMeasurements>();
		var resistanceReferences = new LinkedHashMap<Integer, Double>();
		if (usesApprovedTestReference && testReference != null) {
			resistanceReferences.putAll(testReference.cellResistancesUohm());
		} else if (!usesApprovedTestReference && baseline != null && baseline.recoveryFloatSnapshot() != null) {
			for (var referenceCell : baseline.recoveryFloatSnapshot().cells()) {
				if (referenceCell.resistanceUohm() != null) {
					resistanceReferences.put(referenceCell.cellIndex(), referenceCell.resistanceUohm().doubleValue());
				}
			}
		}
		long freshnessMillis = policy.snapshotFreshnessSeconds() * 1_000L;
		boolean stale = sourceUnavailable || nowMillis - snapshot.capturedAt() >= freshnessMillis;
		resistanceReferences.entrySet().removeIf(entry -> entry.getKey() < 1
				|| entry.getKey() > snapshot.configuredCellCount()
				|| !BmsMonitoringSnapshot.isUsableResistance(entry.getValue()));
		Double liveResistanceReference = !stale && resistanceReferences.isEmpty()
				? liveResistanceAverage(snapshot, nowMillis, freshnessMillis) : null;
		boolean completeCells = snapshot.cells().size() == snapshot.configuredCellCount()
				&& !snapshot.cells().isEmpty()
				&& java.util.stream.IntStream.rangeClosed(1, snapshot.configuredCellCount())
						.allMatch(snapshot.cells()::containsKey);
		for (var entry : snapshot.cells().entrySet()) {
			var value = entry.getValue();
			Long measuredAt = cellMeasuredAt(value, snapshot.capturedAt());
			Long ageMs = measuredAt == null ? null : Math.max(0L, nowMillis - measuredAt);
			var quality = cellQuality(value.quality(), ageMs, freshnessMillis);
			var expose = quality == CellMeasurementQuality.FRESH || quality == CellMeasurementQuality.RETAINED;
			var resistance = entry.getKey() >= 1 && entry.getKey() <= snapshot.configuredCellCount()
					? resistanceReferences.getOrDefault(entry.getKey(), liveResistanceReference) : null;
			Double resistanceThreshold = resistance == null ? null : resistance * policy.resistanceBaselineMultiplier();
			cells.put(entry.getKey(), new BmsMonitoringSnapshot.CellMeasurements(entry.getKey(),
					expose ? value.voltage() : null,
					expose && value.internalResistance() != null ? value.internalResistance().doubleValue() : null,
					expose ? value.temperature() : null, expose ? value.soc() : null, expose ? value.soh() : null,
					value.availabilityWarning(), resistanceThreshold, expose ? value.socEstimator() : null,
					expose ? value.sohEstimator() : null, measuredAt, ageMs, quality));
			if (value.availabilityWarning() != null
					|| quality == CellMeasurementQuality.STALE
					|| quality == CellMeasurementQuality.UNAVAILABLE) {
				add(alarms, details, Alarm.SENSOR_MODULE_FAILURE, entry.getKey(), null, null,
						value.availabilityWarning() == null ? "CELL_DATA_" + quality.name()
								: value.availabilityWarning());
			}
		}

		// A failed TA may retain an old per-cell readback for the UI. Only cells
		// measured in this batch contribute to live aggregates and alarm limits.
		var voltages = aggregate(cells, BmsMonitoringSnapshot.CellMeasurements::voltageV);
		var temperatures = aggregate(cells, BmsMonitoringSnapshot.CellMeasurements::temperatureC);
		var resistances = aggregate(cells, BmsMonitoringSnapshot.CellMeasurements::resistanceUohm);
		var socs = aggregate(cells, BmsMonitoringSnapshot.CellMeasurements::socPct);
		var sohs = aggregate(cells, BmsMonitoringSnapshot.CellMeasurements::sohPct);
		boolean partialCells = !completeCells || cells.values().stream()
				.anyMatch(cell -> cell.quality() != CellMeasurementQuality.FRESH);
		var averageVoltage = partialCells ? voltages.average() : snapshot.averageVoltage();
		var averageTemperature = partialCells ? temperatures.average() : snapshot.averageTemperature();
		var averageResistance = partialCells ? resistances.average() : snapshot.averageResistance();
		Double stringSoc = partialCells ? socs.average() : snapshot.stringSoc();
		Double stringSoh = partialCells ? aggregateEstimate(sohs, snapshot.sohEstimator()) : snapshot.stringSoh();
		var ambient = snapshot.ambientTemperature();
		for (var entry : cells.entrySet()) {
			var cell = entry.getValue();
			if (cell.quality() != CellMeasurementQuality.FRESH) continue;
			if (finite(cell.voltageV()) && finite(averageVoltage)) {
				double low = averageVoltage * (1.0 - policy.cellVoltageDeviationFraction());
				double high = averageVoltage * (1.0 + policy.highCellDeviationFraction());
				if (cell.voltageV() < low) add(alarms, details, Alarm.LOW_CELL_VOLTAGE, entry.getKey(), cell.voltageV(), low,
						"Cell voltage is below the live-average deviation limit");
				if (cell.voltageV() > high) add(alarms, details, Alarm.HIGH_CELL_VOLTAGE, entry.getKey(), cell.voltageV(), high,
						"Cell voltage is above the live-average deviation limit");
			}
			var resistanceThreshold = cell.resistanceAlarmThresholdUohm();
			if (cell.resistanceAlarmEvaluation() == AlarmEvaluation.AVAILABLE
					&& cell.resistanceUohm() > resistanceThreshold) {
				String reason = liveResistanceReference != null ? "Cell resistance exceeds the live-average limit"
						: usesApprovedTestReference ? "Cell resistance exceeds the approved test reference"
								: "Cell resistance exceeds its Initial Baseline";
				add(alarms, details, Alarm.CELL_RESISTANCE, entry.getKey(), cell.resistanceUohm(),
						resistanceThreshold, reason);
			}
			if (finite(cell.temperatureC())) {
				if (finite(averageTemperature)
						&& cell.temperatureC() > averageTemperature + policy.cellTemperatureAboveAverageC()) {
					add(alarms, details, Alarm.CELL_TEMPERATURE, entry.getKey(), cell.temperatureC(),
							averageTemperature + policy.cellTemperatureAboveAverageC(),
							"Cell temperature exceeds live average");
				}
				if (finite(ambient) && cell.temperatureC() > ambient + policy.cellTemperatureAboveAmbientC()) {
					add(alarms, details, Alarm.CELL_TEMPERATURE, entry.getKey(), cell.temperatureC(),
							ambient + policy.cellTemperatureAboveAmbientC(),
							"Cell temperature exceeds ambient");
				}
			}
		}

		var voltage = partialCells ? voltages.sum() : snapshot.stringVoltage();
		var midpointVoltage = partialCells ? sumVoltages(cells, snapshot.configuredCellCount() / 2)
				: snapshot.midpointVoltage();
		boolean socAvailable = finite(stringSoc)
				&& (snapshot.socEstimator() == null
						|| snapshot.socEstimator().quality() != BmsCalculationSnapshot.EstimatorQuality.UNAVAILABLE);
		if (finite(voltage) && voltage < policy.batteryVoltageLowV()) add(alarms, details,
				Alarm.BATTERY_VOLTAGE_LOW, null, voltage, policy.batteryVoltageLowV(), "Battery voltage is low");
		if (finite(voltage) && voltage > policy.batteryVoltageHighV()) add(alarms, details,
				Alarm.BATTERY_VOLTAGE_HIGH, null, voltage, policy.batteryVoltageHighV(), "Battery voltage is high");
		if (socAvailable && stringSoc < policy.lowSocPct()) add(alarms, details,
				Alarm.LOW_SOC, null, stringSoc, policy.lowSocPct(), "Battery SoC is low");
		if (finite(ambient) && ambient > policy.highAmbientTemperatureC()) add(alarms, details,
				Alarm.HIGH_AMBIENT_TEMPERATURE, null, ambient, policy.highAmbientTemperatureC(),
				"Ambient temperature is high");
		if (finite(voltage) && finite(midpointVoltage)) {
			double imbalance = Math.abs(midpointVoltage - voltage / 2.0);
			if (imbalance > policy.midpointImbalanceV()) add(alarms, details, Alarm.MIDPOINT_VOLTAGE, null,
					imbalance, policy.midpointImbalanceV(), "Midpoint half-string imbalance is high");
		}

		var floatEvidence = usesApprovedTestReference || baseline == null
				? null : baseline.evidence().get("CHARGER_OUTPUT_CURRENT");
		Double floatReference = usesApprovedTestReference
				? testReference == null || testReference.floatCurrentA() == null
						? null : testReference.floatCurrentA().doubleValue()
				: floatEvidence == null ? null : floatEvidence.numericValue();
		Double floatThreshold = finite(floatReference) && floatReference >= 0
				? floatReference * policy.floatCurrentBaselineMultiplier() : null;
        Double chargeThreshold=context.chargeCurrentLimitA();
        if(chargeThreshold==null) {
            if(Double.isFinite(policy.ratedCapacityAh())&&policy.ratedCapacityAh()>0)
                chargeThreshold=policy.ratedCapacityAh()*policy.chargeOvercurrentCapacityFraction();
            else if(baseline!=null)chargeThreshold=baseline.ratedCapacityAh()*policy.chargeOvercurrentCapacityFraction();
        }
		Double tcCurrentA = finite(snapshot.stringCurrent()) ? snapshot.stringCurrent() : null;
		Double chargeCurrent = tcCurrentA != null && tcCurrentA > 0 ? tcCurrentA : null;
		boolean validMode = mode.quality() == BmsMonitoringSnapshot.ModeQuality.VALID;
		boolean floatMode = validMode && mode.mode() == BmsMonitoringSnapshot.OperatingMode.FLOAT;
		boolean chargeMode = validMode && (mode.mode() == BmsMonitoringSnapshot.OperatingMode.CHARGING || floatMode);
		if (floatMode && chargeCurrent != null && floatThreshold != null && chargeCurrent > floatThreshold) add(alarms, details,
				Alarm.FLOAT_CHARGE_OVERCURRENT, null, chargeCurrent, floatThreshold,
				usesApprovedTestReference ? "Float current exceeds the approved test reference multiplier"
						: "Float current exceeds Initial Baseline multiplier");
		if (chargeMode && chargeCurrent != null && chargeThreshold != null && chargeCurrent > chargeThreshold) add(alarms, details,
				Alarm.CHARGE_OVERCURRENT, null, chargeCurrent, chargeThreshold, "Charge current exceeds applied limit");

		boolean currentStale = snapshot.currentMeasuredAt() == null
				|| nowMillis - snapshot.currentMeasuredAt() >= freshnessMillis;
		boolean currentAvailable = !currentStale && finite(snapshot.stringCurrent())
				&& (snapshot.currentQuality() == BmsCalculationSnapshot.CurrentQuality.FRESH
						|| snapshot.currentQuality() == BmsCalculationSnapshot.CurrentQuality.RETAINED);
		if (stale || currentStale || snapshot.stringWarning() != null || snapshot.currentWarning() != null
				|| !completeCells || snapshot.currentQuality() == BmsCalculationSnapshot.CurrentQuality.MISSING
				|| snapshot.currentQuality() == BmsCalculationSnapshot.CurrentQuality.COMMUNICATION_FAILED
				|| snapshot.currentQuality() == BmsCalculationSnapshot.CurrentQuality.TIMESTAMP_MISSING) {
			add(alarms, details, Alarm.SENSOR_MODULE_FAILURE, null, null, null,
					stale ? "Monitoring snapshot is stale" : !completeCells ? "Configured cell coverage is incomplete"
							: "Snapshot quality warning");
		}
		var evaluations = new EnumMap<Alarm, AlarmEvaluation>(Alarm.class);
		for (var alarm : Alarm.values()) evaluations.put(alarm, AlarmEvaluation.AVAILABLE);
		boolean resistanceAvailable = cells.values().stream()
				.anyMatch(cell -> cell.resistanceAlarmEvaluation() == AlarmEvaluation.AVAILABLE);
		unavailableUnless(evaluations, Alarm.LOW_CELL_VOLTAGE, finite(averageVoltage));
		unavailableUnless(evaluations, Alarm.HIGH_CELL_VOLTAGE, finite(averageVoltage));
		unavailableUnless(evaluations, Alarm.BATTERY_VOLTAGE_LOW, finite(voltage));
		unavailableUnless(evaluations, Alarm.BATTERY_VOLTAGE_HIGH, finite(voltage));
		if (!resistanceReferences.isEmpty() || liveResistanceReference != null) {
			unavailableUnless(evaluations, Alarm.CELL_RESISTANCE, resistanceAvailable);
		} else {
			evaluations.put(Alarm.CELL_RESISTANCE, AlarmEvaluation.INVALID);
		}
		unavailableUnless(evaluations, Alarm.CELL_TEMPERATURE, finite(averageTemperature) || finite(ambient));
		if (finite(floatThreshold)) {
			unavailableUnless(evaluations, Alarm.FLOAT_CHARGE_OVERCURRENT, validMode && currentAvailable);
		} else {
			evaluations.put(Alarm.FLOAT_CHARGE_OVERCURRENT, AlarmEvaluation.INVALID);
		}
		unavailableUnless(evaluations, Alarm.CHARGE_OVERCURRENT,
				validMode && currentAvailable && finite(chargeThreshold));
		unavailableUnless(evaluations, Alarm.LOW_SOC, socAvailable);
		unavailableUnless(evaluations, Alarm.HIGH_AMBIENT_TEMPERATURE, finite(ambient));
		unavailableUnless(evaluations, Alarm.MIDPOINT_VOLTAGE, finite(voltage) && finite(midpointVoltage));
		if (stale) {
			for (var alarm : Alarm.values()) {
				if (alarm != Alarm.SENSOR_MODULE_FAILURE) evaluations.put(alarm, AlarmEvaluation.UNAVAILABLE);
			}
		}
		alarms.removeIf(alarm -> evaluations.get(alarm) != AlarmEvaluation.AVAILABLE);
		details.removeIf(detail -> evaluations.get(detail.alarm()) != AlarmEvaluation.AVAILABLE);
		int alarmMask = alarms.stream().mapToInt(Alarm::mask).reduce(0, (left, right) -> left | right);
		Double remainingDischargeHours = baseline != null && socAvailable && !stale && !currentStale
                && snapshot.currentQuality() == BmsCalculationSnapshot.CurrentQuality.FRESH && snapshot.currentWarning()==null
                && tcCurrentA != null && tcCurrentA < -policy.currentDeadbandA() && finite(stringSoc)
				? baseline.curve().stringSafeUsableCapacityAh() * stringSoc / 100.0 / Math.abs(tcCurrentA)
				: null;
		// Legacy monitoring and history expose positive discharge.
		Double exportedCurrentA = currentAvailable ? -tcCurrentA : null;
		Double exportedPowerW = finite(voltage) && finite(exportedCurrentA) ? voltage * exportedCurrentA : null;
		var thresholds = new BmsMonitoringSnapshot.AppliedThresholds(policy.cellVoltageDeviationFraction(),
				policy.highCellDeviationFraction(), policy.batteryVoltageLowV(), policy.batteryVoltageHighV(),
				policy.resistanceBaselineMultiplier(), policy.cellTemperatureAboveAverageC(),
				policy.cellTemperatureAboveAmbientC(), policy.floatCurrentBaselineMultiplier(), floatThreshold, chargeThreshold,
				policy.lowSocPct(), policy.highAmbientTemperatureC(), policy.midpointImbalanceV(),policy.alarmPolicyVersion());
		var string = new BmsMonitoringSnapshot.StringMeasurements(voltage, midpointVoltage, exportedCurrentA, exportedPowerW,
				floatMode && currentAvailable ? chargeCurrent : null,
				partialCells ? voltages.minimum() : snapshot.minVoltage(),
				partialCells ? voltages.maximum() : snapshot.maxVoltage(), averageVoltage,
				partialCells ? resistances.maximum() == null ? null : resistances.maximum().intValue()
						: snapshot.maxResistance(),
				averageResistance, ambient,
				partialCells ? temperatures.maximum() : snapshot.maxTemperature(), averageTemperature,
				socAvailable ? stringSoc : null, remainingDischargeHours,
				stringSoh, sohs.minimum());
        var reference = baseline == null ? null : new BmsMonitoringSnapshot.ReferenceIdentity(baseline.calibrationEventId(),
                baseline.curve().calibrationProcessId(),baseline.curve().processAttemptNumber());
		return new BmsMonitoringSnapshot(stringKey, snapshot.generation(), snapshot.sequence(),
				Instant.ofEpochMilli(snapshot.capturedAt()), snapshot.currentMeasuredAt(), snapshot.currentQuality(), stale,
				reference, string, cells, thresholds, context, mode, BmsCurrentDirectionMapping.HUASU_TC, alarms, alarmMask, details,
				snapshot.stringWarning(), snapshot, snapshot.generation(), snapshot.sequence(), evaluations,
				snapshot.socEstimator(), snapshot.sohEstimator(), testReference == null ? null : testReference.identity(),
				liveResistanceReference);
	}

	private static Long cellMeasuredAt(Cell cell, long capturedAt) {
		return cell.measuredAt() == null && cell.quality() == BmsCalculationSnapshot.CellQuality.FRESH
				? Long.valueOf(capturedAt) : cell.measuredAt();
	}

	private static Double liveResistanceAverage(BmsCalculationSnapshot snapshot, long nowMillis,
			long freshnessMillis) {
		long sum = 0;
		int count = 0;
		for (var entry : snapshot.cells().entrySet()) {
			var cell = entry.getValue();
			if (entry.getKey() < 1 || entry.getKey() > snapshot.configuredCellCount()
					|| cell.quality() != BmsCalculationSnapshot.CellQuality.FRESH
					|| nowMillis - cellMeasuredAt(cell, snapshot.capturedAt()) >= freshnessMillis
					|| !BmsMonitoringSnapshot.isUsableResistance(cell.internalResistance())) {
				continue;
			}
			sum += cell.internalResistance();
			count++;
		}
		return count >= 2 ? (double) sum / count : null;
	}

	private static CellMeasurementQuality cellQuality(BmsCalculationSnapshot.CellQuality quality, Long ageMs,
			long freshnessMillis) {
		if (quality == BmsCalculationSnapshot.CellQuality.UNAVAILABLE || ageMs == null) {
			return CellMeasurementQuality.UNAVAILABLE;
		}
		if (ageMs >= freshnessMillis) return CellMeasurementQuality.STALE;
		return quality == BmsCalculationSnapshot.CellQuality.RETAINED
				? CellMeasurementQuality.RETAINED : CellMeasurementQuality.FRESH;
	}

	private record Aggregate(Double minimum, Double maximum, Double average, Double sum, int count) {
	}

	private static Aggregate aggregate(Map<Integer, BmsMonitoringSnapshot.CellMeasurements> cells,
			java.util.function.Function<BmsMonitoringSnapshot.CellMeasurements, Double> measurement) {
		double sum = 0;
		Double minimum = null;
		Double maximum = null;
		int count = 0;
		for (var cell : cells.values()) {
			if (cell.quality() != CellMeasurementQuality.FRESH) continue;
			var value = measurement.apply(cell);
			if (!finite(value)) continue;
			sum += value;
			minimum = minimum == null ? value : Math.min(minimum, value);
			maximum = maximum == null ? value : Math.max(maximum, value);
			count++;
		}
		return new Aggregate(minimum, maximum, count == 0 ? null : sum / count,
				count == 0 ? null : sum, count);
	}

	private static Double sumVoltages(Map<Integer, BmsMonitoringSnapshot.CellMeasurements> cells, int lastCell) {
		double sum = 0;
		int count = 0;
		for (var entry : cells.entrySet()) {
			var cell = entry.getValue();
			if (entry.getKey() > lastCell || cell.quality() != CellMeasurementQuality.FRESH
					|| !finite(cell.voltageV())) continue;
			sum += cell.voltageV();
			count++;
		}
		return count == 0 ? null : sum;
	}

	private static Double aggregateEstimate(Aggregate values,
			BmsCalculationSnapshot.EstimatorProvenance estimator) {
		if (values.count() == 0) return null;
		return estimator != null && !"LEGACY_AGGREGATE".equals(estimator.method())
				? values.minimum() : values.average();
	}


	private static void unavailableUnless(EnumMap<Alarm, AlarmEvaluation> evaluations, Alarm alarm, boolean available) {
		if (!available) evaluations.put(alarm, AlarmEvaluation.UNAVAILABLE);
	}

	private static boolean finite(Number value) {
		return value != null && Double.isFinite(value.doubleValue());
	}

	private static void add(EnumSet<Alarm> alarms, ArrayList<AlarmDetail> details, Alarm alarm,
			Integer cellIndex, Double observed, Double threshold, String reason) {
		alarms.add(alarm);
		details.add(new AlarmDetail(alarm, cellIndex, observed, threshold, reason));
	}
}
