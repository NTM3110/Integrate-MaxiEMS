package io.openems.edge.bms.service.strings.model;

import java.math.BigDecimal;
import java.util.List;

import io.openems.edge.bms.service.discharge.model.DischargeCurrentDirection;

import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.EstimatorProvenance;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;

/** Value models used only by the controller-tools BMS string feature. */
public final class BmsStringModels {

	public static final int MAX_CELL_QUANTITY = 300;

	private BmsStringModels() {
	}

	public record Definition(int stringIndex, String stringName, int cellQty, String cellBrand, String cellModel,
			double ratedCapacity, double cutoffVoltage, double floatVoltage, double boostVoltage, double rNew,
			double highResistanceThreshold, double highTemperatureThreshold, double lowVoltageThreshold,
			double highVoltageThreshold, String bridgeId, int startTaUnitId, SocCheckpointPolicy socCheckpointPolicy,
			DischargeCurrentDirection dischargeCurrentDirection, double floatVoltageToleranceV, double boostVoltageToleranceV,
			Double nominalCellVoltageV, Integer ratedVoltageV, Integer tcCurrentOffsetRaw) {

		public Definition(int stringIndex, String stringName, int cellQty, String cellBrand, String cellModel,
				double ratedCapacity, double cutoffVoltage, double floatVoltage, double boostVoltage, double rNew,
				double highResistanceThreshold, double highTemperatureThreshold, double lowVoltageThreshold,
				double highVoltageThreshold, String bridgeId, int startTaUnitId, SocCheckpointPolicy socCheckpointPolicy,
				DischargeCurrentDirection dischargeCurrentDirection, double floatVoltageToleranceV,
				double boostVoltageToleranceV, Double nominalCellVoltageV, Integer ratedVoltageV) {
			this(stringIndex, stringName, cellQty, cellBrand, cellModel, ratedCapacity, cutoffVoltage, floatVoltage,
					boostVoltage, rNew, highResistanceThreshold, highTemperatureThreshold, lowVoltageThreshold,
					highVoltageThreshold, bridgeId, startTaUnitId, socCheckpointPolicy, dischargeCurrentDirection,
					floatVoltageToleranceV, boostVoltageToleranceV, nominalCellVoltageV, ratedVoltageV, null);
		}

		public Definition(int stringIndex, String stringName, int cellQty, String cellBrand, String cellModel,
				double ratedCapacity, double cutoffVoltage, double floatVoltage, double boostVoltage, double rNew,
				double highResistanceThreshold, double highTemperatureThreshold, double lowVoltageThreshold,
				double highVoltageThreshold, String bridgeId, int startTaUnitId, SocCheckpointPolicy socCheckpointPolicy,
				DischargeCurrentDirection dischargeCurrentDirection, double floatVoltageToleranceV,
				double boostVoltageToleranceV) {
			this(stringIndex, stringName, cellQty, cellBrand, cellModel, ratedCapacity, cutoffVoltage, floatVoltage,
					boostVoltage, rNew, highResistanceThreshold, highTemperatureThreshold, lowVoltageThreshold,
					highVoltageThreshold, bridgeId, startTaUnitId, socCheckpointPolicy, dischargeCurrentDirection,
					floatVoltageToleranceV, boostVoltageToleranceV, null, null);
		}

		public Definition(int stringIndex, String stringName, int cellQty, String cellBrand, String cellModel,
				double ratedCapacity, double cutoffVoltage, double floatVoltage, double boostVoltage, double rNew,
				double highResistanceThreshold, double highTemperatureThreshold, double lowVoltageThreshold,
				double highVoltageThreshold, String bridgeId, int startTaUnitId, SocCheckpointPolicy socCheckpointPolicy,
				DischargeCurrentDirection dischargeCurrentDirection) {
			this(stringIndex,stringName,cellQty,cellBrand,cellModel,ratedCapacity,cutoffVoltage,floatVoltage,
				boostVoltage,rNew,highResistanceThreshold,highTemperatureThreshold,lowVoltageThreshold,
				highVoltageThreshold,bridgeId,startTaUnitId,socCheckpointPolicy,dischargeCurrentDirection,0.10,0.10);
		}

		public Definition(int stringIndex, String stringName, int cellQty, String cellBrand, String cellModel,
				double ratedCapacity, double cutoffVoltage, double floatVoltage, double boostVoltage, double rNew,
				double highResistanceThreshold, double highTemperatureThreshold, double lowVoltageThreshold,
				double highVoltageThreshold, String bridgeId, int startTaUnitId) {
			this(stringIndex, stringName, cellQty, cellBrand, cellModel, ratedCapacity, cutoffVoltage, floatVoltage,
					boostVoltage, rNew, highResistanceThreshold, highTemperatureThreshold, lowVoltageThreshold,
					highVoltageThreshold, bridgeId, startTaUnitId, SocCheckpointPolicy.DISABLED);
		}

		public Definition(int stringIndex, String stringName, int cellQty, String cellBrand, String cellModel,
				double ratedCapacity, double cutoffVoltage, double floatVoltage, double boostVoltage, double rNew,
				double highResistanceThreshold, double highTemperatureThreshold, double lowVoltageThreshold,
				double highVoltageThreshold, String bridgeId, int startTaUnitId, SocCheckpointPolicy socCheckpointPolicy) {
			this(stringIndex, stringName, cellQty, cellBrand, cellModel, ratedCapacity, cutoffVoltage, floatVoltage,
					boostVoltage, rNew, highResistanceThreshold, highTemperatureThreshold, lowVoltageThreshold,
					highVoltageThreshold, bridgeId, startTaUnitId, socCheckpointPolicy, null);
		}

		/** The HUASU live lifecycle uses the fixed negative-discharge convention. */
		public Definition withCurrentDirection(DischargeCurrentDirection direction) {
			return new Definition(stringIndex, stringName, cellQty, cellBrand, cellModel, ratedCapacity,
					cutoffVoltage, floatVoltage, boostVoltage, rNew, highResistanceThreshold, highTemperatureThreshold,
					lowVoltageThreshold, highVoltageThreshold, bridgeId, startTaUnitId, socCheckpointPolicy, direction,
					floatVoltageToleranceV, boostVoltageToleranceV, nominalCellVoltageV, ratedVoltageV, tcCurrentOffsetRaw);
		}

		public Definition withNominalVoltages(Double cellVoltage, Integer stringVoltage) {
			return new Definition(stringIndex, stringName, cellQty, cellBrand, cellModel, ratedCapacity,
					cutoffVoltage, floatVoltage, boostVoltage, rNew, highResistanceThreshold, highTemperatureThreshold,
					lowVoltageThreshold, highVoltageThreshold, bridgeId, startTaUnitId, socCheckpointPolicy,
					dischargeCurrentDirection, floatVoltageToleranceV, boostVoltageToleranceV, cellVoltage, stringVoltage,
					tcCurrentOffsetRaw);
		}

		public Definition withTcCurrentOffsetRaw(Integer offsetRaw) {
			return new Definition(stringIndex, stringName, cellQty, cellBrand, cellModel, ratedCapacity,
					cutoffVoltage, floatVoltage, boostVoltage, rNew, highResistanceThreshold, highTemperatureThreshold,
					lowVoltageThreshold, highVoltageThreshold, bridgeId, startTaUnitId, socCheckpointPolicy,
					dischargeCurrentDirection, floatVoltageToleranceV, boostVoltageToleranceV, nominalCellVoltageV,
					ratedVoltageV, offsetRaw);
		}

		public BigDecimal chargeCurrentLimitA() {
			return Double.isFinite(this.ratedCapacity) && this.ratedCapacity > 0
					? BigDecimal.valueOf(this.ratedCapacity).movePointLeft(1) : null;
		}

		public Definition {
			socCheckpointPolicy = socCheckpointPolicy == null ? SocCheckpointPolicy.DISABLED : socCheckpointPolicy;
			if (tcCurrentOffsetRaw != null && (tcCurrentOffsetRaw < -32767 || tcCurrentOffsetRaw > 32767)) {
				throw new IllegalArgumentException("tcCurrentOffsetA must be between -3276.7 and 3276.7 A");
			}
			if ((nominalCellVoltageV == null) != (ratedVoltageV == null)) {
				throw new IllegalArgumentException("Select both nominalCellVoltageV and ratedVoltageV");
			}
			if (nominalCellVoltageV != null && nominalCellVoltageV != 1.2 && nominalCellVoltageV != 2) {
				throw new IllegalArgumentException("nominalCellVoltageV must be 1.2 or 2 V");
			}
			if (ratedVoltageV != null && ratedVoltageV != 110 && ratedVoltageV != 220) {
				throw new IllegalArgumentException("ratedVoltageV must be 110 or 220 V");
			}
		}

		public String id() { return "str" + this.stringIndex; }
	}

	public record CellData(int cellId, Double voltage, Double temperature, Integer internalResistance, Double soc,
			Double soh, Double ir, String availabilityWarning, EstimatorProvenance socEstimator,
			EstimatorProvenance sohEstimator, Long measuredAtEpochMs, Long ageMs, String quality) {
		public CellData(int cellId, Double voltage, Double temperature, Integer internalResistance, Double soc,
				Double soh, Double ir, String availabilityWarning, EstimatorProvenance socEstimator,
				EstimatorProvenance sohEstimator) {
			this(cellId, voltage, temperature, internalResistance, soc, soh, ir, availabilityWarning,
					socEstimator, sohEstimator, null, null, "UNAVAILABLE");
		}

		public CellData(int cellId, Double voltage, Double temperature, Integer internalResistance, Double soc,
				Double soh, Double ir, String availabilityWarning) {
			this(cellId, voltage, temperature, internalResistance, soc, soh, ir, availabilityWarning, null, null,
					null, null, "UNAVAILABLE");
		}
	}

	public record StringData(Double ambientTemperature, Double stringCurrent, Double stringSoC, Double stringSoH,
			Double stringVoltage, Double midpointVoltage, Double avgVoltage, Double avgTemperature, Double avgResistance,
			Double maxVoltage, Integer maxVoltageCellIndex, Double minVoltage, Integer minVoltageCellIndex,
			Double maxTemperature, Integer maxTemperatureCellIndex, Double minTemperature, Integer minTemperatureCellIndex,
			Integer maxResistance, Integer maxResistanceCellIndex, Integer minResistance, Integer minResistanceCellIndex,
			EstimatorProvenance socEstimator, EstimatorProvenance sohEstimator, Double tcCurrentA) {
		public StringData(Double ambientTemperature, Double stringCurrent, Double stringSoC, Double stringSoH,
				Double stringVoltage, Double midpointVoltage, Double avgVoltage, Double avgTemperature, Double avgResistance,
				Double maxVoltage, Integer maxVoltageCellIndex, Double minVoltage, Integer minVoltageCellIndex,
				Double maxTemperature, Integer maxTemperatureCellIndex, Double minTemperature,
				Integer minTemperatureCellIndex, Integer maxResistance, Integer maxResistanceCellIndex,
				Integer minResistance, Integer minResistanceCellIndex,
				EstimatorProvenance socEstimator, EstimatorProvenance sohEstimator) {
			this(ambientTemperature, stringCurrent, stringSoC, stringSoH, stringVoltage, midpointVoltage, avgVoltage,
					avgTemperature, avgResistance, maxVoltage, maxVoltageCellIndex, minVoltage, minVoltageCellIndex,
					maxTemperature, maxTemperatureCellIndex, minTemperature, minTemperatureCellIndex, maxResistance,
					maxResistanceCellIndex, minResistance, minResistanceCellIndex, socEstimator, sohEstimator, null);
		}

		public StringData(Double ambientTemperature, Double stringCurrent, Double stringSoC, Double stringSoH,
				Double stringVoltage, Double midpointVoltage, Double avgVoltage, Double avgTemperature, Double avgResistance,
				Double maxVoltage, Integer maxVoltageCellIndex, Double minVoltage, Integer minVoltageCellIndex,
				Double maxTemperature, Integer maxTemperatureCellIndex, Double minTemperature,
				Integer minTemperatureCellIndex, Integer maxResistance, Integer maxResistanceCellIndex,
				Integer minResistance, Integer minResistanceCellIndex) {
			this(ambientTemperature, stringCurrent, stringSoC, stringSoH, stringVoltage, midpointVoltage, avgVoltage,
					avgTemperature, avgResistance, maxVoltage, maxVoltageCellIndex, minVoltage, minVoltageCellIndex,
					maxTemperature, maxTemperatureCellIndex, minTemperature, minTemperatureCellIndex, maxResistance,
					maxResistanceCellIndex, minResistance, minResistanceCellIndex, null, null);
		}
	}

	/** Calculator state included in getData to make N/A values diagnosable. */
	public record CalculationStatus(boolean calculatorAvailable, int calculatedSocCellCount, int calculatedSohCellCount,
			Double cutoffVoltage, Double floatVoltage, Integer ratedResistanceUohm, String error,
			Long snapshotSequence, Long snapshotTimestamp, int consecutiveSnapshotFailures, boolean snapshotStale,
			Long snapshotAgeMs, List<Integer> unavailableTaCellIds, String stringWarning) {
	}

	public record Detail(Definition definition, boolean active, String statusMessage, StringData stringData,
			List<CellData> cellsData, CalculationStatus calculationStatus, BmsMonitoringSnapshot monitoring) {
		public Detail(Definition definition, boolean active, String statusMessage, StringData stringData,
				List<CellData> cellsData, CalculationStatus calculationStatus) {
			this(definition, active, statusMessage, stringData, cellsData, calculationStatus, null);
		}
	}
}
