package io.openems.edge.bms.service.measurement.model;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Typed, immutable observation shared by selected history and calibration evidence. */
public record CanonicalMeasurement(UUID stringId, Source source, Context context, Values values, List<Cell> cells) {

	public CanonicalMeasurement {
		Objects.requireNonNull(stringId, "stringId");
		Objects.requireNonNull(source, "source");
		Objects.requireNonNull(context, "context");
		Objects.requireNonNull(values, "values");
		cells = Objects.requireNonNull(cells, "cells").stream()
				.sorted(Comparator.comparingInt(Cell::cellIndex)).toList();
		var indexes = new HashSet<Integer>();
		for (var cell : cells) {
			if (cell.cellIndex() > context.configuredCellCount()) {
				throw new IllegalArgumentException("Measurement cell exceeds configured cell count");
			}
			if (!indexes.add(cell.cellIndex())) {
				throw new IllegalArgumentException("Duplicate measurement cell index");
			}
		}
	}

	/** Physical source identity is a candidate key, not proof of equal computed values. */
	public record Source(UUID generation, long sequence, Instant measuredAt) {
		public Source {
			Objects.requireNonNull(generation, "generation");
			Objects.requireNonNull(measuredAt, "measuredAt");
			measuredAt = measuredAt.truncatedTo(ChronoUnit.MICROS);
			if (sequence < 0) {
				throw new IllegalArgumentException("Negative source sequence");
			}
		}
	}

	/** Computation and quality inputs needed to distinguish two observations. */
	public record Context(int configuredCellCount, Long currentMeasuredAt, String currentQuality,
			String currentDirection, long mappingVersion, String qualityCode, String currentWarning,
			String stringWarning, String socMethod, String sohMethod, Double rawCurrentA,
			Double domainCurrentA, boolean stale, Long configVersionId) {

		public Context(int configuredCellCount, Long currentMeasuredAt, String currentQuality,
			String currentDirection, long mappingVersion, String qualityCode, String currentWarning,
			String stringWarning, String socMethod, String sohMethod, Double rawCurrentA,
			Double domainCurrentA, boolean stale) {
			this(configuredCellCount, currentMeasuredAt, currentQuality, currentDirection, mappingVersion, qualityCode,
				currentWarning, stringWarning, socMethod, sohMethod, rawCurrentA, domainCurrentA,
				stale, null);
		}
		public Context {
			if (configuredCellCount < 0 || mappingVersion < 0) {
				throw new IllegalArgumentException("Negative measurement configuration");
			}
			rawCurrentA = finite(rawCurrentA);
			domainCurrentA = finite(domainCurrentA);
		}
	}

	/** The seventeen section-14 signals plus explicit extrema subjects and coverage. */
	public record Values(Double batteryVoltageV, Double midpointVoltageV, Double batteryCurrentA,
			Double batteryPowerW, Double floatCurrentA, Double minCellVoltageV, Double maxCellVoltageV,
			Double averageCellVoltageV, Double maxCellResistanceUohm, Double averageCellResistanceUohm,
			Double ambientTemperatureC, Double maxCellTemperatureC, Double averageCellTemperatureC,
			Double batterySocPct, Double remainingDischargeHours, Double batterySohAveragePct,
			Double minimumCellSohPct, Integer minVoltageCellIndex, Integer maxVoltageCellIndex,
			Integer maxResistanceCellIndex, Integer maxTemperatureCellIndex, Integer minimumSohCellIndex,
			Integer validCellCount) {
		public Values {
			batteryVoltageV = finite(batteryVoltageV);
			midpointVoltageV = finite(midpointVoltageV);
			batteryCurrentA = finite(batteryCurrentA);
			batteryPowerW = finite(batteryPowerW);
			floatCurrentA = finite(floatCurrentA);
			minCellVoltageV = finite(minCellVoltageV);
			maxCellVoltageV = finite(maxCellVoltageV);
			averageCellVoltageV = finite(averageCellVoltageV);
			maxCellResistanceUohm = finite(maxCellResistanceUohm);
			averageCellResistanceUohm = finite(averageCellResistanceUohm);
			ambientTemperatureC = finite(ambientTemperatureC);
			maxCellTemperatureC = finite(maxCellTemperatureC);
			averageCellTemperatureC = finite(averageCellTemperatureC);
			batterySocPct = finite(batterySocPct);
			remainingDischargeHours = finite(remainingDischargeHours);
			batterySohAveragePct = finite(batterySohAveragePct);
			minimumCellSohPct = finite(minimumCellSohPct);
			positive(minVoltageCellIndex);
			positive(maxVoltageCellIndex);
			positive(maxResistanceCellIndex);
			positive(maxTemperatureCellIndex);
			positive(minimumSohCellIndex);
			if (validCellCount != null && validCellCount < 0) {
				throw new IllegalArgumentException("Negative valid cell count");
			}
		}
	}

	/** Only persisted for a selected sample requiring individual-cell evidence. */
	public record Cell(int cellIndex, Double voltageV, Double resistanceUohm, Double temperatureC,
			Double socPct, Double sohPct, Double ir, String qualityCode, String availabilityWarning,
			Long measuredAtEpochMs, String socMethod, String sohMethod) {
		public Cell {
			positive(cellIndex);
			voltageV = finite(voltageV);
			resistanceUohm = finite(resistanceUohm);
			temperatureC = finite(temperatureC);
			socPct = finite(socPct);
			sohPct = finite(sohPct);
			ir = finite(ir);
		}
	}

	private static Double finite(Double value) {
		if (value != null && !Double.isFinite(value)) {
			throw new IllegalArgumentException("Non-finite measurement value");
		}
		// PostgreSQL NUMERIC has no signed zero; canonicalize before comparison.
		if (value == null) {
			return null;
		}
		return value == 0D ? Double.valueOf(0D) : value;
	}

	private static void positive(Integer value) {
		if (value != null && value < 1) {
			throw new IllegalArgumentException("Invalid cell index");
		}
	}
}
