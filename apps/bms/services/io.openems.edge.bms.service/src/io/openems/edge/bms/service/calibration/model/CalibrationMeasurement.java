package io.openems.edge.bms.service.calibration.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot;
import io.openems.edge.bms.service.discharge.model.DischargeCurrentDirection;

/** One snapshot adapted with the event's frozen current-polarity mapping. */
public record CalibrationMeasurement(UUID snapshotGeneration, long snapshotSequence, long capturedAt,
		int configuredCellCount, Double ambientTemperatureC, Double rawCurrentA, Double domainCurrentA,
		Long currentMeasuredAt, BmsCalculationSnapshot.CurrentQuality currentQuality, String currentWarning,
		DischargeCurrentDirection currentDirection, long mappingVersion, Double stringSocPct, Double stringSohPct,
		Double stringVoltageV, Double midpointVoltageV,
		Double averageVoltageV, Double averageTemperatureC, Double averageResistanceUohm,
		Map<Integer, Cell> cells, String stringWarning, String socMethod, String sohMethod, Long configVersionId) {

	public CalibrationMeasurement(UUID snapshotGeneration, long snapshotSequence, long capturedAt,
		int configuredCellCount, Double ambientTemperatureC, Double rawCurrentA, Double domainCurrentA,
		Long currentMeasuredAt, BmsCalculationSnapshot.CurrentQuality currentQuality, String currentWarning,
		DischargeCurrentDirection currentDirection, long mappingVersion, Double stringSocPct, Double stringSohPct,
		Double stringVoltageV, Double midpointVoltageV,
		Double averageVoltageV, Double averageTemperatureC, Double averageResistanceUohm,
		Map<Integer, Cell> cells, String stringWarning, String socMethod, String sohMethod) {
		this(snapshotGeneration, snapshotSequence, capturedAt, configuredCellCount, ambientTemperatureC, rawCurrentA,
			domainCurrentA, currentMeasuredAt, currentQuality, currentWarning, currentDirection, mappingVersion,
			stringSocPct, stringSohPct, stringVoltageV, midpointVoltageV, averageVoltageV, averageTemperatureC,
			averageResistanceUohm, cells, stringWarning, socMethod, sohMethod, null);
	}

	public CalibrationMeasurement {
		cells = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(cells, "cells")));
	}

	public CalibrationMeasurement(UUID snapshotGeneration,long snapshotSequence,long capturedAt,int configuredCellCount,
			Double ambientTemperatureC,Double rawCurrentA,Double domainCurrentA,Long currentMeasuredAt,BmsCalculationSnapshot.CurrentQuality currentQuality,String currentWarning,
			DischargeCurrentDirection currentDirection,long mappingVersion,Double stringSocPct,Double stringSohPct,Double stringVoltageV,Double midpointVoltageV,
			Double averageVoltageV,Double averageTemperatureC,Double averageResistanceUohm,Map<Integer,Cell> cells,String stringWarning) {
		this(snapshotGeneration,snapshotSequence,capturedAt,configuredCellCount,ambientTemperatureC,rawCurrentA,domainCurrentA,currentMeasuredAt,currentQuality,currentWarning,currentDirection,mappingVersion,
				stringSocPct,stringSohPct,stringVoltageV,midpointVoltageV,averageVoltageV,averageTemperatureC,averageResistanceUohm,cells,stringWarning,null,null);
	}

	public static CalibrationMeasurement fromSnapshot(BmsCalculationSnapshot snapshot,
			CalibrationEventConfiguration configuration) {
		Objects.requireNonNull(snapshot, "snapshot");
		Objects.requireNonNull(configuration, "configuration");
		Double domainCurrent = snapshot.stringCurrent() == null ? null
				: configuration.currentDirection().toDomainCurrent(snapshot.stringCurrent());
		var cells = new LinkedHashMap<Integer, Cell>();
		for (var entry : snapshot.cells().entrySet()) {
			var cell = entry.getValue();
			cells.put(entry.getKey(), new Cell(cell.cellId(), cell.voltage(), cell.temperature(),
					cell.internalResistance(), cell.soc(), cell.soh(), cell.ir(), cell.availabilityWarning(),
					cell.socEstimator()==null?null:cell.socEstimator().method(),cell.sohEstimator()==null?null:cell.sohEstimator().method(),cell.measuredAt(),cell.quality().name()));
		}
		return new CalibrationMeasurement(snapshot.generation(), snapshot.sequence(), snapshot.capturedAt(),
				snapshot.configuredCellCount(), snapshot.ambientTemperature(), snapshot.stringCurrent(), domainCurrent,
				snapshot.currentMeasuredAt(), snapshot.currentQuality(), snapshot.currentWarning(),
				configuration.currentDirection(), configuration.mappingVersion(), snapshot.stringSoc(), snapshot.stringSoh(),
				snapshot.stringVoltage(), snapshot.midpointVoltage(),
				snapshot.averageVoltage(), snapshot.averageTemperature(),
				snapshot.averageResistance(), cells, snapshot.stringWarning(),snapshot.socEstimator()==null?null:snapshot.socEstimator().method(),snapshot.sohEstimator()==null?null:snapshot.sohEstimator().method(), snapshot.configVersionId());
	}

	public record Cell(int cellId, Double voltageV, Double temperatureC, Integer internalResistanceUohm,
			Double socPct, Double sohPct, Double ir, String availabilityWarning,String socMethod,String sohMethod,Long measuredAt,String quality) {
		public Cell(int cellId,Double voltageV,Double temperatureC,Integer internalResistanceUohm,Double socPct,Double sohPct,Double ir,String availabilityWarning) {
			this(cellId,voltageV,temperatureC,internalResistanceUohm,socPct,sohPct,ir,availabilityWarning,null,null,null,"FRESH");
		}
	}
}
