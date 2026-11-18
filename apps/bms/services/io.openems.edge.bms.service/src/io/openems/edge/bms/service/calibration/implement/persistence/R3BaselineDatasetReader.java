package io.openems.edge.bms.service.calibration.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;

import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.EventDetail;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.Sample;
import io.openems.edge.bms.service.calibration.model.InitialBaselineReferenceDataset;
import io.openems.edge.bms.service.calibration.model.InitialBaselineReferenceDataset.CellCutoff;
import io.openems.edge.bms.service.calibration.model.InitialBaselineReferenceDataset.CellMeasurement;
import io.openems.edge.bms.service.calibration.model.InitialBaselineReferenceDataset.CurvePoint;
import io.openems.edge.bms.service.calibration.model.InitialBaselineReferenceDataset.CurveVersion;
import io.openems.edge.bms.service.calibration.model.InitialBaselineReferenceDataset.Evidence;
import io.openems.edge.bms.service.calibration.model.InitialBaselineReferenceDataset.PersistedSnapshot;

/** Reads the same approved R3 evidence used by the report into the live calculation contract. */
public final class R3BaselineDatasetReader {
	private R3BaselineDatasetReader() { }

	public static List<InitialBaselineReferenceDataset> active(Connection connection, Object string) throws SQLException {
		var ids = new ArrayList<Long>();
		try (var query = connection.prepareStatement("""
				SELECT stage.event_id FROM bms.battery_string b
				JOIN bms.calibration_run r ON r.id=b.active_baseline_run_id
				JOIN bms.calibration_step process ON process.id=r.step_id
				JOIN bms.calibration_step stage ON stage.id=process.parent_stage_id
				WHERE b.config_present AND (?::text IS NULL OR b.id::text=? OR b.string_key=?) ORDER BY b.id
				""")) {
			for (int i = 1; i <= 3; i++) query.setString(i, Objects.toString(string, null));
			try (var row = query.executeQuery()) {
				while (row.next()) ids.add(row.getLong(1));
			}
		}
		var result = new ArrayList<InitialBaselineReferenceDataset>();
		for (long id : ids) result.add(load(connection, id));
		return List.copyOf(result);
	}

	public static InitialBaselineReferenceDataset load(Connection connection, long eventId) throws SQLException {
		var detail = CalibrationEventStore.readR3Detail(connection, eventId);
		var curve = detail.referenceCurve();
		if (curve == null) throw new IllegalArgumentException("Approved Initial Baseline curve was not found");
		var process = curve.calibrationProcessId();
		var attempt = curve.processAttemptNumber();
		var points = new ArrayList<CurvePoint>(curve.pointCount());
		for (int offset = 0; offset < curve.pointCount(); offset += 2000) {
			for (var point : CalibrationEventStore.r3CurvePoints(connection, eventId, process, attempt, null,
					offset, 2000).points()) {
				points.add(new CurvePoint(point.cellIndex(), point.pointOrder(), point.calibrationSampleId(),
						point.milestonePercent(), point.normalizedActualDodPercent(), point.dischargedAh(),
						point.cellVoltageV(), point.cellTemperatureC(), point.cellResistanceUohm(), null, null,
						point.stringVoltageV(), point.averageVoltageV(), point.quality(), point.usable()));
			}
		}
		var samples = CalibrationEventStore.samplesR3(connection, eventId);
		var byId = new HashMap<Long, Sample>();
		for (var sample : samples) byId.put(sample.id(), sample);
		var cutoffs = points.stream().filter(point -> point.normalizedActualDodPercent() == 100)
				.map(point -> new CellCutoff(point.cellIndex(), point.calibrationSampleId(), point.cellVoltageV(),
						byId.get(point.calibrationSampleId()).measurementTime(), point.dischargedAh())).toList();
		var recovery = finalSnapshot(detail, samples, "RECOVERY_FLOAT_STABILIZATION");
		var voc = finalSnapshot(detail, samples, "VOC_BASELINE_CAPTURE");
		var evidence = new HashMap<String, Evidence>();
		for (var item : CalibrationEventStore.historyR3(connection, eventId).evidence()) {
			if (item.numericValue() != null) evidence.put(item.evidenceType(), new Evidence(item.id(), item.evidenceType(),
					item.status(), item.numericValue(), item.unit(), item.calibrationSampleId(), item.recordedAt()));
		}
		var version = new CurveVersion(process, attempt, curve.curveSchemaVersion(), curve.capacityReferenceAh(),
				curve.stringSafeUsableCapacityAh(), curve.allCellsEndpointAh(), curve.cellCount(), curve.pointCount(),
				curve.publishedAt());
		var event = detail.event();
		return new InitialBaselineReferenceDataset(eventId, event.stringId(), detail.configuration().stringKey(),
				curve.cellCount(), detail.configuration().ratedCapacityAh(), event.closedAt(), event.baselineApprovedAt(),
				event.baselineApprovedBy(), version, recovery, voc, evidence, cutoffs, points, null, curve.selectedAt(),
				curve.selectionEpoch());
	}

	private static PersistedSnapshot finalSnapshot(EventDetail detail,
			List<Sample> samples, String type) {
		var process = detail.processes().stream().filter(p -> type.equals(p.type())).findFirst().orElseThrow();
		var sample = samples.stream().filter(s -> Objects.equals(s.calibrationProcessId(), process.id())
				&& Objects.equals(s.processAttemptNumber(), process.attemptNumber()) && "FINAL_SNAPSHOT".equals(s.persistenceReason())
				&& "VALID".equals(s.quality())).reduce((earlier, later) -> later).orElseThrow();
		var cells = sample.cells().stream().map(c -> new CellMeasurement(c.cellIndex(), c.voltageV(), c.temperatureC(),
				c.resistanceUohm(), c.socPct(), c.sohPct(), c.quality(), c.availabilityWarning())).toList();
		return new PersistedSnapshot(sample.id(), process.id(), process.attemptNumber(), sample.snapshotGeneration(),
				sample.snapshotSequence(), sample.measurementTime(), sample.rawCurrentA(), sample.domainCurrentA(),
				sample.stringVoltageV(), sample.midpointVoltageV(), sample.averageVoltageV(), sample.ambientTemperatureC(),
				sample.averageCellTemperatureC(), cells);
	}
}
