package io.openems.edge.bms.service.calibration.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.CellSample;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.Sample;

/** Estimates remaining Ah using the approved target sample and the event's frozen discharge curve. */
final class R3PartialDischargeCapacity {

	private static final String METHOD = "FROZEN_BASELINE_VOLTAGE_V1";

	private R3PartialDischargeCapacity() {
	}

	static Estimate read(Connection connection, long eventId, int cellCount, Sample sample) throws SQLException {
		Long baselineRunId = null;
		var curves = new HashMap<Integer, List<Point>>();
		try (var query = connection.prepareStatement("""
				SELECT e.frozen_reference_run_id,c.cell_index,c.cell_voltage_v,c.discharged_ah,c.normalized_actual_dod_pct=100
				FROM bms.calibration_event e
				LEFT JOIN LATERAL (
				    SELECT point.* FROM bms.calibration_run r
				    JOIN bms.calibration_step process ON process.id=r.step_id
				        AND process.step_type='CONTROLLED_DISCHARGE'
				    JOIN bms.calibration_step stage ON stage.id=process.parent_stage_id AND stage.step_type='DISCHARGE'
				    JOIN bms.calibration_event baseline ON baseline.id=stage.event_id AND baseline.string_id=e.string_id
				        AND baseline.event_type='INITIAL_BASELINE' AND baseline.status='COMPLETED'
				        AND baseline.cell_count=e.cell_count
				    JOIN bms.calibration_curve_point point ON point.run_id=r.id
				    JOIN bms.measurement_use source ON source.id=point.sample_id AND source.run_id=r.id
				        AND source.purpose='CALIBRATION' AND source.quality='VALID'
				    WHERE r.id=e.frozen_reference_run_id AND r.state='COMPLETED' AND r.approved_at IS NOT NULL
				        AND r.result_published_at IS NOT NULL AND r.result_integrity_status='VALID'
				) c ON true
				WHERE e.id=? AND e.event_type='SIX_MONTH_INSPECTION'
				ORDER BY c.cell_index,c.point_order
				""")) {
			query.setLong(1, eventId);
			try (var rows = query.executeQuery()) {
				while (rows.next()) {
					baselineRunId = rows.getObject(1, Long.class);
					var cellIndex = rows.getObject(2, Integer.class);
					if (cellIndex != null) {
						curves.computeIfAbsent(cellIndex, ignored -> new ArrayList<>())
								.add(new Point(rows.getDouble(3), rows.getDouble(4), rows.getBoolean(5)));
					}
				}
			}
		}
		if (!"TARGET_DOD".equals(sample.persistenceReason()) || !"VALID".equals(sample.quality())
				|| !"FRESH".equals(sample.currentQuality()) || sample.domainCurrentA() == null
				|| !Double.isFinite(sample.domainCurrentA()) || sample.domainCurrentA() <= 0) {
			return insufficient(baselineRunId, sample.id());
		}
		return estimate(baselineRunId, sample.id(), cellCount, sample.rawUsedAh(), sample.cells(), curves);
	}

	static Estimate estimate(Long baselineRunId, long sampleId, int cellCount, Double rawUsedAh,
			List<CellSample> cells, Map<Integer, List<Point>> curves) {
		if (baselineRunId == null || cellCount <= 0 || cells.size() != cellCount || curves.size() != cellCount
				|| rawUsedAh == null || !Double.isFinite(rawUsedAh) || rawUsedAh <= 0) {
			return insufficient(baselineRunId, sampleId);
		}
		var observed = new HashMap<Integer, Double>();
		for (var cell : cells) {
			var voltage = cell.voltageV();
			if (cell.cellIndex() < 1 || cell.cellIndex() > cellCount || voltage == null || !Double.isFinite(voltage)
					|| voltage <= 0 || !("VALID".equals(cell.quality()) || "FRESH".equals(cell.quality()))
					|| observed.put(cell.cellIndex(), voltage) != null) {
				return insufficient(baselineRunId, sampleId);
			}
		}
		double minimumAh = Double.POSITIVE_INFINITY;
		double minimumSohPct = Double.POSITIVE_INFINITY;
		int limitingCell = 0;
		for (int index = 1; index <= cellCount; index++) {
			var curve = curves.get(index);
			var remaining = remainingAh(curve, observed.get(index));
			if (remaining == null) {
				return insufficient(baselineRunId, sampleId);
			}
			double sohPct = (rawUsedAh + remaining) / curve.getLast().usedAh() * 100.0;
			if (!Double.isFinite(sohPct)) {
				return insufficient(baselineRunId, sampleId);
			}
			minimumSohPct = Math.min(minimumSohPct, sohPct);
			if (remaining < minimumAh) {
				minimumAh = remaining;
				limitingCell = index;
			}
		}
		return new Estimate(METHOD, Status.ESTIMATED, minimumAh, limitingCell, minimumSohPct, baselineRunId, sampleId);
	}

	private static Double remainingAh(List<Point> points, double observedVoltage) {
		if (points == null || points.size() < 2 || points.getLast().usedAh() <= 0) {
			return null;
		}
		Double matchedAh = null;
		for (int i = 0; i < points.size(); i++) {
			var point = points.get(i);
			var previous = i == 0 ? null : points.get(i - 1);
			if (!Double.isFinite(point.voltageV()) || point.voltageV() <= 0 || !Double.isFinite(point.usedAh())
					|| point.usedAh() < 0 || point.cutoff() != (i == points.size() - 1)
					|| (previous != null && point.usedAh() <= previous.usedAh())) {
				return null;
			}
			if (observedVoltage == point.voltageV()) {
				boolean descending = (previous != null && previous.voltageV() > point.voltageV())
						|| (i + 1 < points.size() && point.voltageV() > points.get(i + 1).voltageV());
				if (matchedAh != null || !descending) {
					return null;
				}
				matchedAh = point.usedAh();
			} else if (previous != null && observedVoltage < previous.voltageV() && observedVoltage > point.voltageV()) {
				if (matchedAh != null) {
					return null;
				}
				double fraction = (previous.voltageV() - observedVoltage) / (previous.voltageV() - point.voltageV());
				matchedAh = previous.usedAh() + fraction * (point.usedAh() - previous.usedAh());
			} else if (previous != null && observedVoltage > previous.voltageV() && observedVoltage < point.voltageV()) {
				return null;
			}
		}
		return matchedAh == null ? null : points.getLast().usedAh() - matchedAh;
	}

	private static Estimate insufficient(Long baselineRunId, long sampleId) {
		return new Estimate(METHOD, Status.INSUFFICIENT_EVIDENCE, null, null, null, baselineRunId, sampleId);
	}

	enum Status {
		ESTIMATED, INSUFFICIENT_EVIDENCE
	}

	record Estimate(String method, Status status, Double remainingCapacityAh, Integer limitingCellIndex,
			Double minimumEstimatedSohPct, Long baselineRunId, long sampleId) {
	}

	record Point(double voltageV, double usedAh, boolean cutoff) {
	}
}
