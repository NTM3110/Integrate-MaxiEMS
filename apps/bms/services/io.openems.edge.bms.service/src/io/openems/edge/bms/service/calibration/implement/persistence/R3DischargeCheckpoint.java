package io.openems.edge.bms.service.calibration.implement.persistence;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

import io.openems.edge.bms.service.calibration.implement.monitors.DischargeStageMonitor.*;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.SampleWrite;
import io.openems.edge.bms.service.calibration.model.CalibrationStageEvaluation.MilestoneType;
import io.openems.edge.bms.service.calibration.model.CalibrationStageEvaluation.PersistenceReason;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.WorkerEvent;
import io.openems.edge.bms.service.measurement.implement.persistence.MeasurementSampleStore;
import io.openems.edge.bms.service.measurement.implement.persistence.MeasurementSampleStore.R3Context;

/** Typed discharge progress and evidence. All mutations run in the worker transaction. */
final class R3DischargeCheckpoint {

	private R3DischargeCheckpoint() {
	}

	static Checkpoint load(Connection c, long run, double capacity) throws SQLException {
		try (var q = c.prepareStatement("""
				SELECT r.*,m.source_generation AS endpoint_generation,m.source_sequence AS endpoint_sequence,
				    m.measured_at AS endpoint_time
				FROM bms.calibration_runtime r
				LEFT JOIN bms.measurement_use u ON u.id=r.endpoint_sample_id
				LEFT JOIN bms.measurement m ON m.id=u.measurement_id WHERE r.run_id=?
				""")) {
			q.setLong(1, run);
			try (var row = q.executeQuery()) {
				if (!row.next()) return null;
				var cells = new LinkedHashMap<Integer, PerCellState>();
				var triggers = new java.util.ArrayList<SafetyTrigger>();
				try (var children = c.prepareStatement("""
						SELECT * FROM bms.calibration_cell WHERE run_id=? AND last_initialized ORDER BY cell_index
						""")) {
					children.setLong(1, run);
					try (var cell = children.executeQuery()) {
						while (cell.next()) {
							cells.put(cell.getInt("cell_index"), new PerCellState(cell.getDouble("last_last_voltage_v"),
									cell.getDouble("last_last_raw_used_ah"), cell.getBoolean("cutoff_initialized"),
									number(cell, "cutoff_measured_voltage_v"), number(cell, "cutoff_raw_used_ah")));
						}
					}
				}
				try (var qTriggers = c.prepareStatement("""
						SELECT cell_index,safety_observed_value FROM bms.calibration_detail
						WHERE run_id=? AND kind='SAFETY_TRIGGER' ORDER BY ordinal
						""")) {
					qTriggers.setLong(1, run);
					try (var found = qTriggers.executeQuery()) {
						while (found.next()) triggers.add(new SafetyTrigger(found.getInt(1), found.getDouble(2)));
					}
				}
				var type = row.getString("endpoint_endpoint_type");
				var endpoint = type == null ? null : new Endpoint(EndpointType.valueOf(type),
						row.getObject("endpoint_cell_index", Integer.class), null,
						row.getObject("endpoint_generation", UUID.class), row.getLong("endpoint_sequence"),
						row.getTimestamp("endpoint_time").getTime(), row.getDouble("endpoint_raw_used_ah"),
						row.getDouble("endpoint_representative_temp_c"), number(row, "endpoint_kc_factor"),
						number(row, "endpoint_corrected_ah"), CapacityResultMethod.valueOf(row.getString("endpoint_result_method")),
						number(row, "endpoint_capacity_soh_pct"));
				var raw = row.getDouble("discharge_raw_used_ah");
				var frozen = number(row, "safety_frozen_used_ah");
				return new Checkpoint(row.getObject("accepted_generation", UUID.class), row.getLong("accepted_sequence"),
						row.getTimestamp("accepted_captured_at").getTime(), row.getTimestamp("accepted_current_measured_at").getTime(),
						row.getDouble("accepted_domain_current_a"), row.getDouble("discharge_last_delta_ah"), raw,
						raw / capacity * 100, row.getInt("discharge_last_dod_milestone_pct"),
						row.getDouble("discharge_temperature_sum"), row.getInt("discharge_temperature_count"),
						endpoint, cells, List.of(), row.getObject("safety_confirmed_action_id") != null ? SafetyState.STOP_CONFIRMED
								: frozen == null ? SafetyState.CLEAR : SafetyState.LATCHED, frozen,
						triggers, List.of(), row.getInt("discharge_wrong_direction_count"));
			}
		}
	}

	static boolean save(Connection c, WorkerEvent expected, SampleWrite write) throws SQLException {
		if (!(write.evaluation().checkpoint() instanceof Checkpoint next)) return false;
		long run;
		long epoch;
		try (var lock = c.prepareStatement("""
				SELECT r.id,r.execution_epoch FROM bms.calibration_event e
				JOIN bms.battery_string s ON s.id=e.string_id
				JOIN bms.calibration_run sr ON sr.id=e.current_stage_run_id
				JOIN bms.calibration_step p ON p.parent_stage_id=sr.step_id
				JOIN bms.calibration_run r ON r.id=p.current_run_id AND r.parent_stage_run_id=sr.id
				WHERE e.id=? AND e.status='ACTIVE' AND sr.step_id=? AND sr.state='ACTIVE'
				    AND p.id=? AND r.attempt_number=? AND r.state='ACTIVE'
				FOR UPDATE OF s,e,r
				""")) {
			lock.setLong(1, expected.eventId());
			lock.setLong(2, expected.stageId());
			lock.setLong(3, expected.processId());
			lock.setInt(4, expected.processAttemptNumber());
			try (var row = lock.executeQuery()) {
				if (!row.next()) return false;
				run = row.getLong(1);
				epoch = row.getLong(2);
			}
		}
		var prior = load(c, run, expected.configuration().capacityReferenceAh());
		if (prior != null && ((prior.endpoint() != null && prior.effectiveSafetyState() != SafetyState.LATCHED) || next.lastCapturedAt() <= prior.lastCapturedAt()
				|| next.snapshotGeneration().equals(prior.snapshotGeneration())
						&& next.snapshotSequence() <= prior.snapshotSequence())) return false;
		var seen = expected.runtimeCheckpoint();
		if (prior != null && (seen == null || !seen.isJsonObject()
				|| seen.getAsJsonObject().get("lastCapturedAt").getAsLong() != prior.lastCapturedAt())) return false;

		var reasons = write.evaluation().persistenceReasons();
		boolean firstAccepted = "VALID".equals(write.quality()) && next.lastDomainCurrentA() > expected.configuration().currentDeadbandA()
				&& (prior == null || prior.temperatureSampleCount() == 0);
		if (firstAccepted && !reasons.contains(PersistenceReason.START_SNAPSHOT)) {
			reasons = new java.util.ArrayList<>(reasons);
			reasons.add(PersistenceReason.START_SNAPSHOT);
		}
		Long use = null;
		if (!write.evaluation().milestones().isEmpty() || !next.newCutoffEndpoints().isEmpty()
				|| !next.newSafetyTriggers().isEmpty() || next.endpoint() != null && (prior == null || prior.endpoint() == null)
				|| reasons.contains(PersistenceReason.START_SNAPSHOT)) {
			use = saveEvidence(c, expected, write, run, next, reasons);
		}
		saveRuntime(c, write, run, epoch, next, use);
		saveCells(c, expected, run, next, use);
		if (!next.newSafetyTriggers().isEmpty()) {
			int ordinal = prior == null ? 1 : prior.safetyTriggers().size() + 1;
			for (var trigger : next.newSafetyTriggers()) {
				execute(c, """
						INSERT INTO bms.calibration_detail (kind,run_id,ordinal,cell_index,measurement_use_id,
						    safety_trigger_code,safety_threshold,safety_observed_value,safety_unit)
						VALUES ('SAFETY_TRIGGER',?,?,?,?, 'SAFETY_FLOOR_REACHED',?,?,'V')
						""", run, ordinal++, trigger.cellIndex(), use, expected.configuration().safetyFloorVoltagePerCell(),
						trigger.voltageV());
			}
		}
		return true;
	}

	private static long saveEvidence(Connection c, WorkerEvent event, SampleWrite write, long run, Checkpoint checkpoint,
			List<PersistenceReason> reasons)
			throws SQLException {
		var measurement = write.measurement();
		long configEpoch;
		try (var q = c.prepareStatement("""
				SELECT source_config_epoch FROM bms.battery_string_config_version WHERE id=? AND string_id=?
				""")) {
			q.setObject(1, measurement.configVersionId());
			q.setObject(2, event.stringId());
			try (var row = q.executeQuery()) {
				if (!row.next()) throw new SQLException("Discharge evidence requires the original string configuration");
				configEpoch = row.getLong(1);
			}
		}
		var canonical = CalibrationMeasurementAdapter.from(event.stringId(), measurement, write.quality(), false);
		var id = MeasurementSampleStore.findOrInsertR3(c, canonical, new R3Context(configEpoch, null, null));
		long revision;
		try (var q = c.prepareStatement("""
				UPDATE bms.calibration_event SET measurement_revision=measurement_revision+1 WHERE id=?
				RETURNING measurement_revision
				""")) {
			q.setLong(1, event.eventId());
			try (var row = q.executeQuery()) {
				row.next();
				revision = row.getLong(1);
			}
		}
		long use;
		try (var q = c.prepareStatement("""
				INSERT INTO bms.measurement_use (run_id,measurement_id,selected_at,quality,raw_used_ah,purpose,measurement_revision)
				VALUES (?,?,now(),?,?,'CALIBRATION',?) RETURNING id
				""")) {
			q.setLong(1, run);
			q.setLong(2, id);
			q.setString(3, write.quality());
			q.setDouble(4, checkpoint.rawUsedAh());
			q.setLong(5, revision);
			try (var row = q.executeQuery()) {
				row.next();
				use = row.getLong(1);
			}
		}
		int ordinal = 1;
		var typedReasons = new HashSet<String>();
		for (var milestone : write.evaluation().milestones()) {
			boolean nominalPercentage = milestone.type() == MilestoneType.DOD_PERCENT;
			var code = nominalPercentage ? PersistenceReason.DOD_MILESTONE_5_PERCENT.name() : milestone.type().name();
			var type = nominalPercentage ? MilestoneType.DISCHARGED_AH : milestone.type();
			var value = BigDecimal.valueOf(milestone.value());
			if (nominalPercentage) {
				value = value.multiply(BigDecimal.valueOf(event.configuration().ratedCapacityAh())).movePointLeft(2);
			}
			execute(c, """
					INSERT INTO bms.measurement_reason (use_id,ordinal,reason_code,milestone_type,milestone_value)
					VALUES (?,?,?,?,?)
					""", use, ordinal++, code, type.name(), value);
			typedReasons.add(code);
		}
		for (var reason : reasons) {
			if (typedReasons.contains(reason.name())) continue;
			execute(c, "INSERT INTO bms.measurement_reason (use_id,ordinal,reason_code) VALUES (?,?,?)",
					use, ordinal++, reason.name());
		}
		return use;
	}

	private static void saveRuntime(Connection c, SampleWrite write, long run, long epoch, Checkpoint next, Long use)
			throws SQLException {
		var endpoint = next.endpoint();
		execute(c, """
				INSERT INTO bms.calibration_runtime AS previous (run_id,execution_epoch,monitor_kind,checkpoint_revision,
				    quality,recommendation,targets_initialized,comparison_initialized,frame_initialized,
				    accepted_generation,accepted_sequence,accepted_captured_at,accepted_current_measured_at,
				    accepted_domain_current_a,discharge_raw_used_ah,discharge_last_delta_ah,
				    discharge_last_dod_milestone_pct,discharge_temperature_sum,discharge_temperature_count,
				    discharge_wrong_direction_count,safety_frozen_used_ah,endpoint_endpoint_type,endpoint_cell_index,
				    endpoint_sample_id,endpoint_raw_used_ah,endpoint_representative_temp_c,endpoint_kc_factor,
				    endpoint_corrected_ah,endpoint_capacity_soh_pct,endpoint_result_method)
				VALUES (?,?,'DISCHARGE',1,?,?,false,false,false,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
				ON CONFLICT (run_id) DO UPDATE SET checkpoint_revision=previous.checkpoint_revision+1,
				    quality=excluded.quality,recommendation=excluded.recommendation,accepted_generation=excluded.accepted_generation,
				    accepted_sequence=excluded.accepted_sequence,accepted_captured_at=excluded.accepted_captured_at,
				    accepted_current_measured_at=excluded.accepted_current_measured_at,
				    accepted_domain_current_a=excluded.accepted_domain_current_a,
				    discharge_raw_used_ah=excluded.discharge_raw_used_ah,discharge_last_delta_ah=excluded.discharge_last_delta_ah,
				    discharge_last_dod_milestone_pct=excluded.discharge_last_dod_milestone_pct,
				    discharge_temperature_sum=excluded.discharge_temperature_sum,discharge_temperature_count=excluded.discharge_temperature_count,
				    discharge_wrong_direction_count=excluded.discharge_wrong_direction_count,
				    safety_frozen_used_ah=excluded.safety_frozen_used_ah,endpoint_endpoint_type=excluded.endpoint_endpoint_type,
				    endpoint_cell_index=excluded.endpoint_cell_index,endpoint_sample_id=COALESCE(excluded.endpoint_sample_id,previous.endpoint_sample_id),
				    endpoint_raw_used_ah=excluded.endpoint_raw_used_ah,endpoint_representative_temp_c=excluded.endpoint_representative_temp_c,
				    endpoint_kc_factor=excluded.endpoint_kc_factor,endpoint_corrected_ah=excluded.endpoint_corrected_ah,
				    endpoint_capacity_soh_pct=excluded.endpoint_capacity_soh_pct,endpoint_result_method=excluded.endpoint_result_method
				""", run, epoch, write.quality(), write.evaluation().recommendation().name(), next.snapshotGeneration(),
				next.snapshotSequence(), new Timestamp(next.lastCapturedAt()), new Timestamp(next.lastCurrentMeasuredAt()),
				next.lastDomainCurrentA(), next.rawUsedAh(), next.lastDeltaAh(), next.lastDodMilestonePercent(),
				next.temperatureSum(), next.temperatureSampleCount(), next.consecutiveWrongCurrentDirectionSamples(),
				next.frozenUsedAh(), endpoint == null ? null : endpoint.type().name(), endpoint == null ? null : endpoint.cellId(),
				endpoint == null ? null : use, endpoint == null ? null : endpoint.rawUsedAh(),
				endpoint == null ? null : endpoint.representativeTemperatureC(), endpoint == null ? null : endpoint.kcFactor(),
				endpoint == null ? null : endpoint.correctedAh(), endpoint == null ? null : endpoint.capacitySohPercent(),
				endpoint == null ? null : endpoint.resultMethod().name());
	}

	private static void saveCells(Connection c, WorkerEvent expected, long run, Checkpoint next, Long use) throws SQLException {
		for (var entry : next.perCellState().entrySet()) {
			var cell = entry.getValue();
			boolean cutoff = Boolean.TRUE.equals(cell.cutoffReached());
			execute(c, """
					INSERT INTO bms.calibration_cell AS previous (run_id,cell_index,last_last_voltage_v,last_last_raw_used_ah,
					    last_anchor_generation,last_initialized,frame_initialized,cutoff_initialized,
					    cutoff_endpoint_sample_id,cutoff_measured_voltage_v,cutoff_raw_used_ah,cutoff_cutoff_threshold_v)
					VALUES (?,?,?,?,?,true,false,?,?,?,?,?)
					ON CONFLICT (run_id,cell_index) DO UPDATE SET last_last_voltage_v=excluded.last_last_voltage_v,
					    last_last_raw_used_ah=excluded.last_last_raw_used_ah,last_anchor_generation=excluded.last_anchor_generation,
					    cutoff_initialized=previous.cutoff_initialized OR excluded.cutoff_initialized,
					    cutoff_endpoint_sample_id=COALESCE(previous.cutoff_endpoint_sample_id,excluded.cutoff_endpoint_sample_id),
					    cutoff_measured_voltage_v=COALESCE(previous.cutoff_measured_voltage_v,excluded.cutoff_measured_voltage_v),
					    cutoff_raw_used_ah=COALESCE(previous.cutoff_raw_used_ah,excluded.cutoff_raw_used_ah),
					    cutoff_cutoff_threshold_v=COALESCE(previous.cutoff_cutoff_threshold_v,excluded.cutoff_cutoff_threshold_v)
					""", run, entry.getKey(), cell.lastVoltageV(), cell.lastRawUsedAh(), next.snapshotGeneration(),
					cutoff, cutoff ? use : null, cell.cutoffVoltageV(), cell.cellUsableCapacityAh(),
					cutoff ? expected.configuration().cutoffVoltagePerCell() : null);
		}
	}

	private static void execute(Connection c, String sql, Object... values) throws SQLException {
		try (var q = c.prepareStatement(sql)) {
			for (int i = 0; i < values.length; i++) q.setObject(i + 1, values[i]);
			q.executeUpdate();
		}
	}

	private static Double number(ResultSet row, String column) throws SQLException {
		var value = row.getBigDecimal(column);
		return value == null ? null : value.doubleValue();
	}
}
