package io.openems.edge.bms.service.monitoring.model;

import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot;
import io.openems.edge.bms.service.monitoring.model.ActiveCalibrationContext;
import io.openems.edge.bms.service.monitoring.model.BmsCurrentDirectionMapping;

import java.time.Instant;
import java.util.List;
import java.util.EnumMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.CurrentQuality;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.EstimatorProvenance;
import io.openems.edge.bms.service.reference.model.ApprovedTestReference;

/** One atomic monitoring result derived from one calculator snapshot. */
public record BmsMonitoringSnapshot(String stringKey, UUID snapshotGeneration, long snapshotSequence,
		Instant capturedAt, Long currentMeasuredAt, CurrentQuality currentQuality, boolean stale,
		ReferenceIdentity reference, StringMeasurements string, Map<Integer, CellMeasurements> cells,
		AppliedThresholds thresholds, ActiveCalibrationContext activeCalibration, ModeEvidence operatingMode,
		BmsCurrentDirectionMapping currentDirectionMapping,
		Set<Alarm> activeAlarms, int alarmMask, List<AlarmDetail> alarmDetails, String qualityWarning,
		BmsCalculationSnapshot calculationSnapshot, UUID publicationGeneration, long publicationRevision,
		Map<Alarm, AlarmEvaluation> alarmEvaluations, EstimatorProvenance socEstimator,
		EstimatorProvenance sohEstimator, ApprovedTestReference.Identity alarmTestReference,
		Double liveResistanceAlarmReferenceUohm) {
	/** Reserved source identity for an alarm frame published before any measurement. */
	public static final UUID NO_SOURCE_GENERATION = new UUID(0L, 0L);

	public BmsMonitoringSnapshot {
		cells = Map.copyOf(cells);
		activeAlarms = Set.copyOf(activeAlarms);
		alarmDetails = List.copyOf(alarmDetails);
		alarmEvaluations = Map.copyOf(alarmEvaluations);
	}

	public BmsMonitoringSnapshot(String stringKey, UUID snapshotGeneration, long snapshotSequence,
			Instant capturedAt, Long currentMeasuredAt, CurrentQuality currentQuality, boolean stale,
			ReferenceIdentity reference, StringMeasurements string, Map<Integer, CellMeasurements> cells,
			AppliedThresholds thresholds, ActiveCalibrationContext activeCalibration, ModeEvidence operatingMode,
			BmsCurrentDirectionMapping currentDirectionMapping, Set<Alarm> activeAlarms, int alarmMask,
			List<AlarmDetail> alarmDetails, String qualityWarning, BmsCalculationSnapshot calculationSnapshot,
			UUID publicationGeneration, long publicationRevision, Map<Alarm, AlarmEvaluation> alarmEvaluations,
			EstimatorProvenance socEstimator, EstimatorProvenance sohEstimator,
			ApprovedTestReference.Identity alarmTestReference) {
		this(stringKey, snapshotGeneration, snapshotSequence, capturedAt, currentMeasuredAt, currentQuality, stale,
				reference, string, cells, thresholds, activeCalibration, operatingMode, currentDirectionMapping,
				activeAlarms, alarmMask, alarmDetails, qualityWarning, calculationSnapshot, publicationGeneration,
				publicationRevision, alarmEvaluations, socEstimator, sohEstimator, alarmTestReference, null);
	}

	public BmsMonitoringSnapshot(String stringKey, UUID snapshotGeneration, long snapshotSequence,
			Instant capturedAt, Long currentMeasuredAt, CurrentQuality currentQuality, boolean stale,
			ReferenceIdentity reference, StringMeasurements string, Map<Integer, CellMeasurements> cells,
			AppliedThresholds thresholds, ActiveCalibrationContext activeCalibration, ModeEvidence operatingMode,
			BmsCurrentDirectionMapping currentDirectionMapping, Set<Alarm> activeAlarms, int alarmMask,
			List<AlarmDetail> alarmDetails, String qualityWarning, BmsCalculationSnapshot calculationSnapshot,
			UUID publicationGeneration, long publicationRevision, Map<Alarm, AlarmEvaluation> alarmEvaluations,
			EstimatorProvenance socEstimator, EstimatorProvenance sohEstimator) {
		this(stringKey, snapshotGeneration, snapshotSequence, capturedAt, currentMeasuredAt, currentQuality, stale,
				reference, string, cells, thresholds, activeCalibration, operatingMode, currentDirectionMapping,
				activeAlarms, alarmMask, alarmDetails, qualityWarning, calculationSnapshot, publicationGeneration,
				publicationRevision, alarmEvaluations, socEstimator, sohEstimator, null);
	}

	/** Compatibility constructor for callers using the pre-estimator contract. */
	public BmsMonitoringSnapshot(String stringKey, UUID snapshotGeneration, long snapshotSequence,
			Instant capturedAt, Long currentMeasuredAt, CurrentQuality currentQuality, boolean stale,
			ReferenceIdentity reference, StringMeasurements string, Map<Integer, CellMeasurements> cells,
			AppliedThresholds thresholds, ActiveCalibrationContext activeCalibration, ModeEvidence operatingMode,
			BmsCurrentDirectionMapping currentDirectionMapping, Set<Alarm> activeAlarms, int alarmMask,
			List<AlarmDetail> alarmDetails, String qualityWarning, BmsCalculationSnapshot calculationSnapshot,
			UUID publicationGeneration, long publicationRevision, Map<Alarm, AlarmEvaluation> alarmEvaluations) {
		this(stringKey, snapshotGeneration, snapshotSequence, capturedAt, currentMeasuredAt, currentQuality, stale,
				reference, string, cells, thresholds, activeCalibration, operatingMode, currentDirectionMapping,
				activeAlarms, alarmMask, alarmDetails, qualityWarning, calculationSnapshot, publicationGeneration,
				publicationRevision, alarmEvaluations, calculationSnapshot == null ? null : calculationSnapshot.socEstimator(),
				calculationSnapshot == null ? null : calculationSnapshot.sohEstimator());
	}

	/** Compatibility constructor for the original monitoring contract. */
	public BmsMonitoringSnapshot(String stringKey, UUID snapshotGeneration, long snapshotSequence,
			Instant capturedAt, Long currentMeasuredAt, CurrentQuality currentQuality, boolean stale,
			ReferenceIdentity reference, StringMeasurements string, Map<Integer, CellMeasurements> cells,
			AppliedThresholds thresholds, ActiveCalibrationContext activeCalibration, ModeEvidence operatingMode,
			BmsCurrentDirectionMapping currentDirectionMapping, Set<Alarm> activeAlarms, int alarmMask,
			List<AlarmDetail> alarmDetails, String qualityWarning) {
		this(stringKey, snapshotGeneration, snapshotSequence, capturedAt, currentMeasuredAt, currentQuality, stale,
				reference, string, cells, thresholds, activeCalibration, operatingMode, currentDirectionMapping,
				activeAlarms, alarmMask, alarmDetails, qualityWarning, null, snapshotGeneration, snapshotSequence,
				availableEvaluations(), null, null);
	}

	public UUID sourceGeneration() {
		return this.snapshotGeneration;
	}

	public long sourceSequence() {
		return this.snapshotSequence;
	}

	public boolean referenceAvailable() {
		return this.reference != null;
	}

	public BmsMonitoringSnapshot withPublication(UUID generation, long revision) {
		return new BmsMonitoringSnapshot(this.stringKey, this.snapshotGeneration, this.snapshotSequence,
				this.capturedAt, this.currentMeasuredAt, this.currentQuality, this.stale, this.reference, this.string,
				this.cells, this.thresholds, this.activeCalibration, this.operatingMode, this.currentDirectionMapping,
				this.activeAlarms, this.alarmMask, this.alarmDetails, this.qualityWarning, this.calculationSnapshot,
				generation, revision, this.alarmEvaluations, this.socEstimator, this.sohEstimator, this.alarmTestReference,
				this.liveResistanceAlarmReferenceUohm);
	}

	private static Map<Alarm, AlarmEvaluation> availableEvaluations() {
		var result = new EnumMap<Alarm, AlarmEvaluation>(Alarm.class);
		for (var alarm : Alarm.values()) result.put(alarm, AlarmEvaluation.AVAILABLE);
		return result;
	}

	/** Only AVAILABLE can raise or clear the condition. INVALID denotes a missing or invalid reference. */
	public enum AlarmEvaluation {
		AVAILABLE, UNAVAILABLE, INVALID
	}

	public record ReferenceIdentity(long calibrationEventId, long calibrationProcessId, int processAttemptNumber) {
        /** Compatibility construction only: legacy trace values are intentionally discarded. */
        public ReferenceIdentity(long eventId,long ignoredCurveId,long processId,int attempt,long ignoredFloatId,long ignoredVocId,String ignoredHash) {
            this(eventId,processId,attempt);
        }
    }

	public enum OperatingMode {
		UNKNOWN, IDLE, CHARGING, FLOAT, DISCHARGING
	}

	public enum ModeSource {
		EXPLICIT_CHANNEL, ACTIVE_CALIBRATION, TELEMETRY_INFERENCE, NONE
	}

	public enum ModeQuality {
		VALID, CANDIDATE, STALE, UNAVAILABLE
	}

	/** Traceable evidence for the operating mode applied to this exact frame. */
	public record ModeEvidence(OperatingMode mode, ModeSource source, Instant resolvedAt,
			UUID snapshotGeneration, long snapshotSequence, ModeQuality quality, String reason) {
		public static ModeEvidence unknown(UUID generation, long sequence, Instant resolvedAt, String reason) {
			return new ModeEvidence(OperatingMode.UNKNOWN, ModeSource.NONE, resolvedAt, generation, sequence,
					ModeQuality.UNAVAILABLE, reason);
		}
	}

	public record StringMeasurements(Double batteryVoltageV, Double midpointVoltageV, Double batteryCurrentA,
			Double batteryPowerW, Double floatCurrentA, Double minCellVoltageV, Double maxCellVoltageV,
			Double averageCellVoltageV, Integer maxCellResistanceUohm, Double averageCellResistanceUohm,
			Double ambientTemperatureC, Double maxCellTemperatureC, Double averageCellTemperatureC,
			Double batterySocPct, Double remainingDischargeHours, Double batterySohPct,
			Double minimumCellSohPct) {
	}

	public record CellMeasurements(int cellIndex, Double voltageV, Double resistanceUohm,
			Double temperatureC, Double socPct, Double sohPct, String availabilityWarning,
			Double resistanceAlarmThresholdUohm, EstimatorProvenance socEstimator,
			EstimatorProvenance sohEstimator, Long measuredAtEpochMs, Long ageMs, CellMeasurementQuality quality) {
		public CellMeasurements {
			quality = quality == null ? CellMeasurementQuality.UNAVAILABLE : quality;
		}

		/** Availability of the inputs needed to evaluate this cell's resistance condition. */
		public AlarmEvaluation resistanceAlarmEvaluation() {
			if (this.quality != CellMeasurementQuality.FRESH || !isUsableResistance(this.resistanceUohm)) {
				return AlarmEvaluation.UNAVAILABLE;
			}
			return isUsableResistance(this.resistanceAlarmThresholdUohm)
					? AlarmEvaluation.AVAILABLE : AlarmEvaluation.INVALID;
		}

		public CellMeasurements(int cellIndex, Double voltageV, Double resistanceUohm,
				Double temperatureC, Double socPct, Double sohPct, String availabilityWarning,
				Double resistanceAlarmThresholdUohm, EstimatorProvenance socEstimator,
				EstimatorProvenance sohEstimator) {
			this(cellIndex, voltageV, resistanceUohm, temperatureC, socPct, sohPct, availabilityWarning,
					resistanceAlarmThresholdUohm, socEstimator, sohEstimator, null, null,
					CellMeasurementQuality.FRESH);
		}
		public CellMeasurements(int cellIndex, Double voltageV, Double resistanceUohm,
				Double temperatureC, Double socPct, Double sohPct, String availabilityWarning,
				Double resistanceAlarmThresholdUohm) {
			this(cellIndex, voltageV, resistanceUohm, temperatureC, socPct, sohPct, availabilityWarning,
					resistanceAlarmThresholdUohm, null, null, null, null, CellMeasurementQuality.FRESH);
		}

		public CellMeasurements(int cellIndex, Double voltageV, Double resistanceUohm,
				Double temperatureC, Double socPct, Double sohPct, String availabilityWarning) {
			this(cellIndex, voltageV, resistanceUohm, temperatureC, socPct, sohPct, availabilityWarning, null,
					null, null, null, null, CellMeasurementQuality.FRESH);
		}
	}

	public static boolean isUsableResistance(Number value) {
		return value != null && Double.isFinite(value.doubleValue()) && value.doubleValue() > 0;
	}

	public enum CellMeasurementQuality {
		FRESH,
		RETAINED,
		STALE,
		UNAVAILABLE
	}

	public record AppliedThresholds(double lowCellDeviationFraction, double highCellDeviationFraction,
			double batteryVoltageLowV, double batteryVoltageHighV, double resistanceBaselineMultiplier,
			double cellTemperatureAboveAverageC, double cellTemperatureAboveAmbientC,
			double floatCurrentBaselineMultiplier, Double floatChargeOvercurrentA, Double chargeOvercurrentA, double lowSocPct,
			double highAmbientTemperatureC, double midpointImbalanceV, long policyVersion) {
        public AppliedThresholds(double lowCellDeviationFraction, double highCellDeviationFraction,
                double batteryVoltageLowV, double batteryVoltageHighV, double resistanceBaselineMultiplier,
                double cellTemperatureAboveAverageC, double cellTemperatureAboveAmbientC,
                double floatCurrentBaselineMultiplier, Double floatChargeOvercurrentA, Double chargeOvercurrentA,
                double lowSocPct, double highAmbientTemperatureC, double midpointImbalanceV) {
            this(lowCellDeviationFraction,highCellDeviationFraction,batteryVoltageLowV,batteryVoltageHighV,resistanceBaselineMultiplier,
                    cellTemperatureAboveAverageC,cellTemperatureAboveAmbientC,floatCurrentBaselineMultiplier,floatChargeOvercurrentA,
                    chargeOvercurrentA,lowSocPct,highAmbientTemperatureC,midpointImbalanceV,0);
        }
		public AppliedThresholds(double lowCellDeviationFraction, double highCellDeviationFraction,
				double batteryVoltageLowV, double batteryVoltageHighV, double resistanceBaselineMultiplier,
				double cellTemperatureAboveAverageC, double cellTemperatureAboveAmbientC,
				double floatCurrentBaselineMultiplier, double floatChargeOvercurrentA, double chargeOvercurrentA,
				double lowSocPct, double highAmbientTemperatureC, double midpointImbalanceV) {
			this(lowCellDeviationFraction, highCellDeviationFraction, batteryVoltageLowV, batteryVoltageHighV,
					resistanceBaselineMultiplier, cellTemperatureAboveAverageC, cellTemperatureAboveAmbientC,
					floatCurrentBaselineMultiplier, Double.valueOf(floatChargeOvercurrentA), Double.valueOf(chargeOvercurrentA),
					lowSocPct, highAmbientTemperatureC, midpointImbalanceV);
		}
	}

	/** Stable bit positions exported to Modbus and persisted alarm history. */
	public enum Alarm {
		LOW_CELL_VOLTAGE(0), HIGH_CELL_VOLTAGE(1), BATTERY_VOLTAGE_LOW(2), BATTERY_VOLTAGE_HIGH(3),
		CELL_RESISTANCE(4), CELL_TEMPERATURE(5), FLOAT_CHARGE_OVERCURRENT(6), CHARGE_OVERCURRENT(7),
		LOW_SOC(8), HIGH_AMBIENT_TEMPERATURE(9), MIDPOINT_VOLTAGE(10), SENSOR_MODULE_FAILURE(11);

		private final int bit;

		Alarm(int bit) {
			this.bit = bit;
		}

		public int bit() {
			return this.bit;
		}

		public int mask() {
			return 1 << this.bit;
		}
	}

	public record AlarmDetail(Alarm alarm, Integer cellIndex, Double observedValue,
			Double thresholdValue, String reason) {
	}
}
