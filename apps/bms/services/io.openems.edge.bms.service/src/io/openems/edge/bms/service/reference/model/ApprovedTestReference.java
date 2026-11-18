package io.openems.edge.bms.service.reference.model;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

/** Approved calibration results shared by Asset and Alarm. */
public record ApprovedTestReference(Identity identity, BigDecimal vocV, BigDecimal floatVoltageV,
		BigDecimal floatCurrentA, BigDecimal averageResistanceUohm, BigDecimal averageCellTemperatureC,
		BigDecimal socPct, BigDecimal sohPct, Map<Integer, Double> cellResistancesUohm) {

	public ApprovedTestReference {
		cellResistancesUohm = Map.copyOf(cellResistancesUohm);
	}

	public record Identity(long calibrationEventId, String eventType, Instant approvedAt, Long floatSampleId) {
	}
}
