package io.openems.edge.bms.service.alarms.implement.persistence;

import io.openems.edge.bms.service.alarms.implement.AlarmConditionResolver;
import io.openems.edge.bms.service.alarms.implement.AlarmLifecyclePolicy;
import io.openems.edge.bms.service.alarms.implement.AlarmLifecycleStateMachine;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.openems.edge.bms.service.history.implement.persistence.R3FloatAlarmHistory;
import io.openems.edge.bms.service.monitoring.model.ActiveCalibrationContext;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.Alarm;
import io.openems.edge.bms.service.alarms.implement.AlarmLifecycleStateMachine.Observation;
import io.openems.edge.bms.service.alarms.implement.AlarmLifecycleStateMachine.State;
import io.openems.edge.bms.service.alarms.implement.AlarmLifecycleStateMachine.Status;
import io.openems.edge.bms.service.alarms.implement.AlarmLifecycleStateMachine.Transition;
import io.openems.edge.bms.service.monitoring.contracts.MonitoringAlarmService;
import io.openems.edge.bms.service.monitoring.contracts.MonitoringAlarmService.AcknowledgeResult;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;

/** Transactional durable alarm lifecycle driven by atomic monitoring frames. */
public final class MonitoringAlarmStore {
	/** State of the committed string-level Sensor/Module Failure alarm. */
	public enum SensorOutputState {
		ACTIVE, INACTIVE, UNKNOWN, STRING_NOT_FOUND
	}

	public enum ProcessResult {
		PROCESSED, DUPLICATE, LATE, STRING_NOT_FOUND, WAITING_FOR_SOURCE
	}

	/** Bounded evidence for a sampled journal entry; never allocated with tracing off. */
	public static final class EvaluationTrace {
		private static final int MAX_CELL_DECISIONS = 6;
		private final List<String> stringDecisions = new ArrayList<>();
		private final List<String> cellDecisions = new ArrayList<>();
		private int omittedCells;

		private void capture(SubjectKey key, StoredState previous, AlarmConditionResolver.Result evaluation,
				AlarmLifecycleStateMachine.Result next, AlarmLifecyclePolicy.Rule rule) {
			if (key.cellIndex() != null && previous.occurrenceId() == null && next.transitions().isEmpty()
					&& evaluation.observation() != Observation.ACTIVE) {
				return;
			}
			var decisions = key.cellIndex() == null ? this.stringDecisions : this.cellDecisions;
			if (key.cellIndex() != null && decisions.size() >= MAX_CELL_DECISIONS) {
				this.omittedCells++;
				return;
			}
			decisions.add(key.alarm() + "/" + key.subjectKey() + " " + evaluation.observation()
					+ " observed=" + evaluation.observed() + " threshold=" + evaluation.threshold()
					+ " margin=" + rule.hysteresis() + "/" + rule.hysteresisUnit()
					+ " clearCount=" + next.state().clearCount() + "/" + rule.clearSamples()
					+ " state=" + previous.state().status() + "->" + next.state().status()
					+ " transitions=" + next.transitions() + " reason=" + evaluation.reason());
		}

		@Override
		public String toString() {
			return "stringDecisions=" + this.stringDecisions + " cellDecisions=" + this.cellDecisions
					+ " omittedCells=" + this.omittedCells;
		}
	}

	private final BmsDatabase database;

	public MonitoringAlarmStore(BmsDatabase database) {
		this.database = database;
	}

	/** Atomic committed projection for external alarm outputs. Pending raise never energizes data relays. */
	public record IoAlarmSource(boolean configured, boolean known, boolean dataActive, boolean sensorActive,
			List<String> activeDataAlarms) {}

	public IoAlarmSource ioOutputSource(String stringKey, java.util.Set<Alarm> selected,
			UUID expectedGeneration, long expectedRevision) throws SQLException {
		return ioOutputSource(stringKey,selected,expectedGeneration,expectedRevision,Instant.now(),60);
	}

	public IoAlarmSource ioOutputSource(String stringKey, java.util.Set<Alarm> selected,
			UUID expectedGeneration, long expectedRevision, Instant now, int maxLagSeconds) throws SQLException {
		if(now==null || maxLagSeconds<1) throw new IllegalArgumentException("Invalid output source freshness");
		if (selected == null || selected.contains(Alarm.SENSOR_MODULE_FAILURE))
			throw new IllegalArgumentException("Data alarm selection must exclude sensor failure");
		String sql = this.database.usesR3Schema() ? """
			SELECT p.alarm_last_publication_generation,p.alarm_last_publication_revision,a.alarm_type,a.lifecycle_status,a.subject_key,p.alarm_updated_at
			FROM bms.battery_string s
			LEFT JOIN bms.string_runtime p ON p.string_id=s.id AND p.alarm_initialized
			LEFT JOIN bms.alarm_condition a ON a.string_id=s.id
			WHERE s.config_present AND s.string_key=?
			""" : """
			SELECT p.last_publication_generation,p.last_publication_revision,a.alarm_type,a.lifecycle_status,a.subject_key,p.updated_at
			FROM bms.bms_string s
			LEFT JOIN bms.monitoring_alarm_processor_state p ON p.string_id=s.id
			LEFT JOIN bms.monitoring_alarm_state a ON a.string_id=s.id
			WHERE s.string_key=?
			""";
		try (var c=this.database.getConnection(); var q=c.prepareStatement(sql)) {
			q.setString(1,stringKey);
			try(var rows=q.executeQuery()) {
				boolean configured=false, checkpoint=false, sensorFound=false, sensorActive=false;
				var active=new LinkedHashSet<String>();
				while(rows.next()) {
					configured=true;
					checkpoint=expectedGeneration!=null && expectedGeneration.equals(rows.getObject(1))
							&& rows.getObject(2)!=null && rows.getLong(2)<=expectedRevision
							&& (rows.getLong(2)==expectedRevision || (rows.getTimestamp(6)!=null
									&& !rows.getTimestamp(6).toInstant().isBefore(now.minusSeconds(maxLagSeconds))));
					String alarm=rows.getString(3), status=rows.getString(4);
					boolean confirmed=List.of("ACTIVE","PENDING_CLEAR","LATCHED").contains(status==null?"":status);
					if (Alarm.SENSOR_MODULE_FAILURE.name().equals(alarm) && "STRING".equals(rows.getString(5))) {
						sensorFound=true; sensorActive|=confirmed;
					} else if (alarm!=null && selected.stream().anyMatch(a->a.name().equals(alarm)) && confirmed) active.add(alarm);
				}
				boolean known=configured && checkpoint && sensorFound;
				return new IoAlarmSource(configured,known,known&&!active.isEmpty(),known&&sensorActive,
						known?List.copyOf(active):List.of());
			}
		}
	}

	public SensorOutputState sensorOutputState(String stringKey) throws SQLException {
		try (var connection = this.database.getConnection();
				var statement = connection.prepareStatement(this.database.usesR3Schema() ? """
					SELECT p.alarm_last_publication_generation,a.lifecycle_status
					FROM bms.battery_string s
					LEFT JOIN bms.string_runtime p ON p.string_id=s.id AND p.alarm_initialized
					LEFT JOIN bms.alarm_condition a ON a.string_id=s.id
					    AND a.alarm_type='SENSOR_MODULE_FAILURE' AND a.subject_key='STRING'
					WHERE s.config_present AND s.string_key=?
					""" : """
					SELECT p.last_publication_generation,a.lifecycle_status
					FROM bms.bms_string s
					LEFT JOIN bms.monitoring_alarm_processor_state p ON p.string_id=s.id
					LEFT JOIN bms.monitoring_alarm_state a ON a.string_id=s.id
						AND a.alarm_type='SENSOR_MODULE_FAILURE' AND a.subject_key='STRING'
					WHERE s.string_key=?
					""")) {
			statement.setString(1, stringKey);
			try (var rows = statement.executeQuery()) {
				if (!rows.next()) return SensorOutputState.STRING_NOT_FOUND;
				if (rows.getObject(1) == null || rows.getString(2) == null) return SensorOutputState.UNKNOWN;
				return "INACTIVE".equals(rows.getString(2)) ? SensorOutputState.INACTIVE : SensorOutputState.ACTIVE;
			}
		}
	}

	public boolean sensorOutputCheckpointMatches(String stringKey, UUID generation, long revision)
			throws SQLException {
		try (var connection = this.database.getConnection();
				var statement = connection.prepareStatement(this.database.usesR3Schema() ? """
					SELECT 1 FROM bms.string_runtime p JOIN bms.battery_string s ON s.id=p.string_id
					WHERE s.config_present AND p.alarm_initialized AND s.string_key=?
					    AND p.alarm_last_publication_generation=? AND p.alarm_last_publication_revision=?
					""" : """
					SELECT 1 FROM bms.monitoring_alarm_processor_state p
					JOIN bms.bms_string s ON s.id=p.string_id
					WHERE s.string_key=? AND p.last_publication_generation=?
						AND p.last_publication_revision=?
					""")) {
			statement.setString(1, stringKey);
			statement.setObject(2, generation);
			statement.setLong(3, revision);
			try (var rows = statement.executeQuery()) {
				return rows.next();
			}
		}
	}

	public List<MonitoringAlarmService.AlarmOccurrence> list(String stringKey, boolean includeCleared, int offset,
			int limit) throws SQLException {
		return listWithCheckpoint(stringKey, includeCleared, offset, limit).alarms();
	}

	public MonitoringAlarmService.AlarmListResult listWithCheckpoint(String stringKey, boolean includeCleared,
			int offset, int limit) throws SQLException {
        return listWithCheckpoint(stringKey, includeCleared, offset, limit, MonitoringAlarmService.AlarmFilter.none());
    }
    public MonitoringAlarmService.AlarmListResult listWithCheckpoint(String stringKey, boolean includeCleared,
            int offset, int limit, MonitoringAlarmService.AlarmFilter filter) throws SQLException {
		return listWithCheckpoint(stringKey, includeCleared, offset, limit, filter, false);
	}

	/** Read the Alarm history and the checkpoint from the R3 schema. */
	public MonitoringAlarmService.AlarmListResult listR3(String stringKey, boolean includeCleared,
			int offset, int limit, MonitoringAlarmService.AlarmFilter filter) throws SQLException {
		return listWithCheckpoint(stringKey, includeCleared, offset, limit, filter, true);
	}

	private MonitoringAlarmService.AlarmListResult listWithCheckpoint(String stringKey, boolean includeCleared,
			int offset, int limit, MonitoringAlarmService.AlarmFilter filter, boolean r3) throws SQLException {
		if (offset < 0) throw new IllegalArgumentException("Alarm offset must not be negative");
        if(filter.cursorAt()!=null&&offset!=0)throw new IllegalArgumentException("Use cursor or offset, not both");
		if (limit < 1 || limit > 200) throw new IllegalArgumentException("Alarm limit must be between 1 and 200");
		if (stringKey != null && stringKey.isBlank()) throw new IllegalArgumentException("stringKey must not be blank");
		try (var connection = this.database.getConnection()) {
			connection.setReadOnly(true);
			connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
			connection.setAutoCommit(false);
			try {
				var checkpoint = readProcessorCheckpoint(connection, stringKey, r3);
				var alarms = readOccurrences(connection, stringKey, includeCleared, offset, limit, filter, r3);
				connection.commit();
				return new MonitoringAlarmService.AlarmListResult(alarms, checkpoint);
			} catch (SQLException | RuntimeException e) {
				connection.rollback();
				throw e;
			}
		}
	}

	private static MonitoringAlarmService.ProcessorCheckpoint readProcessorCheckpoint(Connection connection,
			String stringKey, boolean r3) throws SQLException {
		if (stringKey == null) return MonitoringAlarmService.ProcessorCheckpoint.unavailable();
		try (var statement = connection.prepareStatement(r3 ? """
			SELECT p.alarm_last_publication_generation,p.alarm_last_publication_revision,p.alarm_updated_at
			FROM bms.string_runtime p JOIN bms.battery_string s ON s.id=p.string_id
			WHERE p.alarm_initialized AND s.string_key=?
			""" : """
			SELECT p.last_publication_generation,p.last_publication_revision,p.updated_at
			FROM bms.monitoring_alarm_processor_state p
			JOIN bms.bms_string s ON s.id=p.string_id WHERE s.string_key=?
			""")) {
			statement.setString(1, stringKey);
			try (var rows = statement.executeQuery()) {
				if (!rows.next()) return MonitoringAlarmService.ProcessorCheckpoint.unavailable();
				var generation = rows.getObject(1, UUID.class);
				var revision = (Long) rows.getObject(2);
				if (generation == null || revision == null) {
					return MonitoringAlarmService.ProcessorCheckpoint.unavailable();
				}
				return new MonitoringAlarmService.ProcessorCheckpoint(generation, revision, instant(rows, 3));
			}
		}
	}

	private static List<MonitoringAlarmService.AlarmOccurrence> readOccurrences(Connection connection,
			String stringKey, boolean includeCleared, int offset, int limit, MonitoringAlarmService.AlarmFilter filter,
			boolean r3) throws SQLException {
		var source = r3 ? """
			SELECT o.id,s.string_key,o.alarm_type,o.subject_key,o.cell_index,o.status,o.condition_active,
				o.raised_at,o.condition_cleared_at,o.cleared_at,ack.occurred_at,a.actor_name_at_action,
				o.trigger_observed_value::float8,o.trigger_threshold_value::float8,o.trigger_reason,
				o.trigger_source_generation,o.trigger_source_sequence,o.trigger_captured_at,
				e.id,stage.id,CASE WHEN step.step_kind='PROCESS' THEN step.id END,
				e.event_type,stage.step_type,CASE WHEN step.step_kind='PROCESS' THEN step.step_type END,
				o.trigger_charge_current_limit_a::float8,o.trigger_lifecycle_rule_version,
				o.trigger_raise_samples,o.trigger_clear_samples,o.trigger_hysteresis_value,
				CASE o.trigger_hysteresis_unit WHEN 'FRACTION' THEN 'THRESHOLD_FRACTION' ELSE o.trigger_hysteresis_unit END,
				o.trigger_latching,o.trigger_policy_epoch,o.trigger_reference_kind,
				o.trigger_reference_value::float8,o.trigger_unit,run.attempt_number,
				o.trigger_reference_sample_id,reference_stage.event_id,reference_process.id,reference_run.attempt_number,
				o.affected_cell_indices,o.current_affected_cell_indices,o.trigger_affected_cell_indices
			FROM bms.alarm_occurrence o
			JOIN bms.battery_string s ON s.id=o.string_id
			LEFT JOIN bms.alarm_transition ack ON (ack.id,ack.occurrence_id)=(o.ack_transition_id,o.id)
			LEFT JOIN bms.audit_action a ON a.id=ack.action_id
			LEFT JOIN bms.calibration_run run ON run.id=o.trigger_run_id
			LEFT JOIN bms.calibration_step step ON step.id=run.step_id
			LEFT JOIN bms.calibration_step stage ON stage.id=COALESCE(step.parent_stage_id,step.id)
			LEFT JOIN bms.calibration_event e ON e.id=COALESCE(stage.event_id,o.trigger_draft_event_id)
			LEFT JOIN bms.measurement_use reference_sample ON reference_sample.id=o.trigger_reference_sample_id
			LEFT JOIN bms.calibration_run reference_run ON reference_run.id=reference_sample.run_id
			LEFT JOIN bms.calibration_step reference_process ON reference_process.id=reference_run.step_id
			LEFT JOIN bms.calibration_step reference_stage ON reference_stage.id=reference_process.parent_stage_id
			""" : """
			SELECT o.id,s.string_key,o.alarm_type,o.subject_key,o.cell_index,o.status,o.condition_active,
				o.raised_at,o.condition_cleared_at,o.cleared_at,o.acknowledged_at,o.acknowledged_by,
				o.trigger_observed_value,o.trigger_threshold_value,o.trigger_reason,o.trigger_generation,
				o.trigger_sequence,o.trigger_captured_at,o.active_calibration_event_id,
				o.active_calibration_stage_id,o.active_calibration_process_id,o.active_event_type,
				o.active_stage_type,o.active_process_type,o.active_charge_current_limit_a,o.policy_version,
				o.raise_samples,o.clear_samples,o.hysteresis_value,o.hysteresis_unit,o.latching,o.trigger_policy_version,o.trigger_reference_kind,o.trigger_reference_value,o.trigger_unit,NULL::integer,NULL::bigint,NULL::bigint,NULL::bigint,NULL::integer,NULL::integer[],NULL::integer[],NULL::integer[]
			FROM bms.monitoring_alarm_occurrence o
			JOIN bms.bms_string s ON s.id=o.string_id
			""";
		try (var statement = connection.prepareStatement(source + """
			WHERE (?::text IS NULL OR s.string_key=?) AND (? OR o.cleared_at IS NULL)
                AND (?::text IS NULL OR o.alarm_type=?) AND (?::text IS NULL OR o.status=?)
                AND (?::integer IS NULL OR %s) AND (?::timestamptz IS NULL OR o.raised_at>=?)
                AND (?::timestamptz IS NULL OR o.raised_at<=?)
                AND (?::timestamptz IS NULL OR (o.raised_at,o.id)<(?,?))
			ORDER BY o.raised_at DESC,o.id DESC OFFSET ? LIMIT ?
			""".formatted(r3 ? "?=ANY(o.affected_cell_indices || CASE WHEN o.cell_index IS NULL THEN '{}'::integer[] ELSE ARRAY[o.cell_index] END)" : "o.cell_index=?"))) {
			statement.setString(1, stringKey);
			statement.setString(2, stringKey);
			statement.setBoolean(3, includeCleared);
			            statement.setString(4, filter.alarm()); statement.setString(5, filter.alarm());
            statement.setString(6, filter.status()); statement.setString(7, filter.status());
            statement.setObject(8, filter.cellIndex()); statement.setObject(9, filter.cellIndex());
            statement.setTimestamp(10, filter.from() == null ? null : Timestamp.from(filter.from()));
            statement.setTimestamp(11, filter.from() == null ? null : Timestamp.from(filter.from()));
            statement.setTimestamp(12, filter.to() == null ? null : Timestamp.from(filter.to()));
            statement.setTimestamp(13, filter.to() == null ? null : Timestamp.from(filter.to()));
            statement.setTimestamp(14,filter.cursorAt()==null?null:Timestamp.from(filter.cursorAt()));
            statement.setTimestamp(15,filter.cursorAt()==null?null:Timestamp.from(filter.cursorAt()));statement.setObject(16,filter.cursorId());
            statement.setInt(17, offset); statement.setInt(18, limit);
			var values = new ArrayList<MonitoringAlarmService.AlarmOccurrence>();
			try (var rows = statement.executeQuery()) {
				while (rows.next()) {
                    var active = new ActiveCalibrationContext(
                            (Long) rows.getObject(19), (Long) rows.getObject(20), (Long) rows.getObject(21),
                            rows.getString(22), rows.getString(23), rows.getString(24), (Double) rows.getObject(25),
                            rows.getObject(36, Integer.class));
					var occurrenceId = rows.getLong(1);
					var referenceEventId = rows.getObject(38, Long.class);
					var reference = referenceEventId == null ? null : new BmsMonitoringSnapshot.ReferenceIdentity(
							referenceEventId, rows.getLong(39), rows.getInt(40));
					values.add(new MonitoringAlarmService.AlarmOccurrence(occurrenceId, rows.getString(2),
							Alarm.valueOf(rows.getString(3)), rows.getString(4), (Integer) rows.getObject(5),
							rows.getString(6), rows.getBoolean(7), instant(rows, 8), instant(rows, 9), instant(rows, 10),
							instant(rows, 11), rows.getString(12), (Double) rows.getObject(13),
							(Double) rows.getObject(14), rows.getString(15), rows.getObject(16, UUID.class),
							rows.getLong(17), instant(rows, 18), reference, active, rows.getInt(26), rows.getInt(27),
							rows.getInt(28), rows.getDouble(29), rows.getString(30), rows.getBoolean(31),
							transitions(connection, occurrenceId, r3), rows.getLong(32),
							new MonitoringAlarmService.TriggerFacts(rows.getString(33), (Double) rows.getObject(34),
									rows.getString(35), rows.getObject(37, Long.class)),
							readIndices(rows,41),readIndices(rows,42),readIndices(rows,43)));
				}
			}
			return List.copyOf(values);
		}
	}

	private static List<MonitoringAlarmService.AlarmTransition> transitions(Connection connection, long occurrenceId,
			boolean r3) throws SQLException {
		try (var statement = connection.prepareStatement(r3 ? """
			SELECT t.id,t.transition_type,t.occurred_at,a.actor_name_at_action,t.observed_value::float8,
				t.threshold_value::float8,t.reason,t.source_generation,t.source_sequence,t.captured_at,
				t.lifecycle_rule_version,t.affected_cell_indices
			FROM bms.alarm_transition t JOIN bms.audit_action a ON a.id=t.action_id
			WHERE t.occurrence_id=? ORDER BY t.id
			""" : """
			SELECT id,transition_type,transitioned_at,actor,observed_value,threshold_value,reason,
				source_generation,source_sequence,source_captured_at,policy_version,NULL::integer[]
			FROM bms.monitoring_alarm_transition WHERE occurrence_id=? ORDER BY id
			""")) {
			statement.setLong(1, occurrenceId);
			var result = new ArrayList<MonitoringAlarmService.AlarmTransition>();
			try (var rows = statement.executeQuery()) {
				while (rows.next()) {

					result.add(new MonitoringAlarmService.AlarmTransition(rows.getLong(1), rows.getString(2),
							instant(rows, 3), rows.getString(4), (Double) rows.getObject(5),
							(Double) rows.getObject(6), rows.getString(7), null, rows.getObject(8, UUID.class),
							rows.getLong(9), instant(rows, 10), rows.getInt(11), readIndices(rows,12)));
				}
			}
			return List.copyOf(result);
		}
	}

	public ProcessResult process(BmsMonitoringSnapshot frame, AlarmLifecyclePolicy policy, Instant processedAt)
			throws SQLException {
		return this.process(frame, policy, processedAt, 0.2, 60);
	}

	public ProcessResult process(BmsMonitoringSnapshot frame, AlarmLifecyclePolicy policy, Instant processedAt,
			double deadband, int freshnessSeconds) throws SQLException {
		return this.process(frame, policy, processedAt, deadband, freshnessSeconds, null);
	}

	public ProcessResult process(BmsMonitoringSnapshot frame, AlarmLifecyclePolicy policy, Instant processedAt,
			double deadband, int freshnessSeconds, EvaluationTrace trace) throws SQLException {
		if (frame.calculationSnapshot() == null
				&& BmsMonitoringSnapshot.NO_SOURCE_GENERATION.equals(frame.snapshotGeneration())
				&& frame.alarmEvaluations().get(Alarm.SENSOR_MODULE_FAILURE) == BmsMonitoringSnapshot.AlarmEvaluation.UNAVAILABLE) {
			return ProcessResult.WAITING_FOR_SOURCE;
		}
		try (var connection = this.database.getConnection()) {
			connection.setAutoCommit(false);
			var r3 = this.database.usesR3Schema();
			try {
				if (r3) AlarmHistoryClearStore.lockMutation(connection);
				var stringId = findStringId(connection, frame.stringKey(), r3);
				if (stringId == null) {
					connection.rollback();
					return ProcessResult.STRING_NOT_FOUND;
				}
				ensureProcessorState(connection, stringId, r3);
				var checkpoint = lockProcessorState(connection, stringId, r3);
				var replay = replayResult(checkpoint, frame);
				if (replay != null) {
					connection.commit();
					return replay;
				}
				var states = loadStates(connection, stringId, r3);
				var keys = subjects(frame, states, r3);
				boolean newMeasurement = !java.util.Objects.equals(checkpoint.generation(), frame.snapshotGeneration())
						|| !java.util.Objects.equals(checkpoint.sequence(), frame.snapshotSequence());
				for (var key : keys) {
					var stored = states.getOrDefault(key, StoredState.inactive(key));
					var rule = policy.rule(key.alarm());
					var observation = r3 && key.alarm() == Alarm.SENSOR_MODULE_FAILURE && key.cellIndex() == null
							? SensorBatchEvidence.resolve(frame)
							: AlarmConditionResolver.resolve(frame, key.alarm(), key.cellIndex(),
									stored.occurrenceId() == null ? null : rule);
					// Re-evaluation can cancel a pending transition or apply an immediate
					// clear, but must not add another physical debounce sample.
					var observed = observation.observation();
					boolean applyClear = observed == Observation.CLEAR
							&& (rule.clearSamples() == 1 || stored.occurrenceId() == null);
					boolean applyActive = observed == Observation.ACTIVE
							&& (key.alarm() == Alarm.SENSOR_MODULE_FAILURE || stored.state().status() == Status.PENDING_CLEAR);
					var result = newMeasurement || applyClear || applyActive
							? AlarmLifecycleStateMachine.apply(stored.state(), observation.observation(), rule)
							: new AlarmLifecycleStateMachine.Result(stored.state(), List.of());
					if (trace != null) {
						trace.capture(key, stored, observation, result, rule);
					}
					var applied = applyTransitions(connection, stringId, stored.occurrenceId(), key, result,
							observation, frame, rule, processedAt, r3);
					var evidenceId = applied.occurrenceId() > 0 ? Long.valueOf(applied.occurrenceId()) : stored.occurrenceId();
					if (r3 && key.alarm() == Alarm.SENSOR_MODULE_FAILURE && key.cellIndex() == null
							&& evidenceId != null && evidenceId > 0 && newMeasurement) {
						updateSensorEvidence(connection, evidenceId, SensorBatchEvidence.cells(frame));
					}
					upsertState(connection, stringId, key,
							applied.forceInactive() ? State.inactive() : result.state(), applied.occurrenceId(),
							observation, frame, r3);
					if (r3 && newMeasurement && applied.occurrenceId() > 0 && result.state().conditionActive()) {
						R3FloatAlarmHistory.record(connection, frame, key.alarm(), applied.occurrenceId(), observation,
								checkpoint.capturedAt(), deadband, freshnessSeconds, processedAt);
					}
				}
				updateProcessorState(connection, stringId, frame, r3);
				connection.commit();
				return ProcessResult.PROCESSED;
			} catch (SQLException | RuntimeException e) {
				connection.rollback();
				throw e;
			}
		}
	}

	public AcknowledgeResult acknowledge(long occurrenceId, String actor, Instant acknowledgedAt)
			throws SQLException {
		if (actor == null || actor.isBlank()) throw new IllegalArgumentException("Acknowledgement actor is required");
		try (var connection = this.database.getConnection()) {
			connection.setAutoCommit(false);
			try {
				if (this.database.usesR3Schema()) AlarmHistoryClearStore.lockMutation(connection);
				// Keep the same state -> occurrence lock order as frame processing to avoid
				// deadlocks between acknowledgement and a simultaneous clear transition.
				var state = lockStateForOccurrence(connection, occurrenceId);
				var occurrence = lockOccurrence(connection, occurrenceId);
				if (occurrence == null) return rollback(connection, AcknowledgeResult.NOT_FOUND);
				if (occurrence.cleared()) return rollback(connection, AcknowledgeResult.NOT_ACTIVE);
				if (occurrence.acknowledged()) {
					return rollback(connection, AcknowledgeResult.ALREADY_ACKNOWLEDGED);
				}
				if (state == null) return rollback(connection, AcknowledgeResult.NOT_ACTIVE);
				markAcknowledged(connection, occurrenceId, actor, acknowledgedAt);
				insertAckTransition(connection, occurrence, state, actor, acknowledgedAt);
				if (!state.state().conditionActive()) {
					clearOccurrence(connection, occurrenceId, acknowledgedAt);
					insertTransition(connection, occurrenceId, "CLEARED", state.observed(), state.threshold(),
							"Latched alarm cleared after acknowledgement", state.frame(),
							occurrence.rule(), acknowledgedAt, actor);
					setInactive(connection, occurrence.stringId(), occurrence.alarm(), occurrence.subjectKey());
					connection.commit();
					return AcknowledgeResult.ACKNOWLEDGED_AND_CLEARED;
				}
				connection.commit();
				return AcknowledgeResult.ACKNOWLEDGED_ACTIVE;
			} catch (SQLException | RuntimeException e) {
				connection.rollback();
				throw e;
			}
		}
	}

	private static ProcessResult replayResult(Checkpoint state, BmsMonitoringSnapshot frame) {
		if (java.util.Objects.equals(state.publicationGeneration(), frame.publicationGeneration())
				&& state.publicationRevision() != null && frame.publicationRevision() <= state.publicationRevision()) {
			return frame.publicationRevision() == state.publicationRevision() ? ProcessResult.DUPLICATE : ProcessResult.LATE;
		}
		if (state.generation() == null) return null;
		if (state.generation().equals(frame.snapshotGeneration())) {
			if (state.sequence() != null && frame.snapshotSequence() == state.sequence()) {
				return null;
			}
			if (state.sequence() != null && frame.snapshotSequence() < state.sequence()) return ProcessResult.LATE;
		}
		// Missing-source publications have no physical capture time. Their timestamp
		// is the detection time; neither entering nor leaving that state should
		// reject the next real measurement as an out-of-order acquisition.
		if (!BmsMonitoringSnapshot.NO_SOURCE_GENERATION.equals(frame.snapshotGeneration())
				&& !BmsMonitoringSnapshot.NO_SOURCE_GENERATION.equals(state.generation())
				&& state.capturedAt() != null && !frame.capturedAt().isAfter(state.capturedAt())) {
			return ProcessResult.LATE;
		}
		return null;
	}

	private static LinkedHashSet<SubjectKey> subjects(BmsMonitoringSnapshot frame,
			Map<SubjectKey, StoredState> states, boolean r3) {
		var result = new LinkedHashSet<SubjectKey>();
		for (var entry : states.entrySet()) {
			var key = entry.getKey();
			if (r3 && key.alarm() == Alarm.SENSOR_MODULE_FAILURE && key.cellIndex() != null
					&& entry.getValue().state().status() == Status.INACTIVE) continue;
			result.add(key);
		}
		// The sensor alarm can be derived from frame quality even if a malformed or
		// older producer omitted its AlarmDetail. Always evaluate its string subject.
		result.add(new SubjectKey(Alarm.SENSOR_MODULE_FAILURE, null));
		for (var detail : frame.alarmDetails()) {
			if (r3 && detail.alarm() == Alarm.SENSOR_MODULE_FAILURE && detail.cellIndex() != null) continue;
			result.add(new SubjectKey(detail.alarm(), detail.cellIndex()));
		}
		return result;
	}

	private static AppliedTransitions applyTransitions(Connection connection, UUID stringId, Long previousOccurrenceId,
			SubjectKey key, AlarmLifecycleStateMachine.Result result, AlarmConditionResolver.Result observation,
			BmsMonitoringSnapshot frame, AlarmLifecyclePolicy.Rule rule, Instant at, boolean r3) throws SQLException {
		Long occurrenceId = previousOccurrenceId;
		boolean forceInactive = false;
		for (var transition : result.transitions()) {
			if (transition == Transition.RAISED) {
				occurrenceId = r3 ? insertR3Occurrence(connection, stringId, key, observation, frame, rule, at)
						: insertOccurrence(connection, stringId, key, observation, frame, rule, at);
			}
			if (occurrenceId == null) throw new SQLException("Alarm transition has no open occurrence");
			writeLifecycleTransition(connection, occurrenceId, transition, result.state().status(), observation,
					frame, rule, at, r3);
			if (transition == Transition.CONDITION_CLEARED) {
				markConditionCleared(connection, occurrenceId, result.state().status(), at, r3);
				if (rule.latching() && occurrenceAcknowledged(connection, occurrenceId, r3)) {
					clearOccurrence(connection, occurrenceId, at, r3);
					if (r3) {
						writeLifecycleTransition(connection, occurrenceId, Transition.CLEARED, Status.INACTIVE,
								observation, frame, rule, at, true);
					} else {
						insertTransition(connection, occurrenceId, Transition.CLEARED.name(), observation.observed(),
								observation.threshold(), "Condition cleared after prior acknowledgement",
								FrameIdentity.of(frame), rule, at, null);
					}
					occurrenceId = null;
					forceInactive = true;
				}
			}
			if (transition == Transition.CONDITION_REACTIVATED) reactivateOccurrence(connection, occurrenceId, r3);
			if (transition == Transition.CLEARED) {
				clearOccurrence(connection, occurrenceId, at, r3);
				occurrenceId = null;
			}
		}
		return new AppliedTransitions(occurrenceId == null ? 0 : occurrenceId, forceInactive);
	}

	private static UUID findStringId(Connection connection, String stringKey, boolean r3) throws SQLException {
		try (var statement = connection.prepareStatement(r3
				? "SELECT id FROM bms.battery_string WHERE config_present AND string_key=? FOR UPDATE"
				: "SELECT id FROM bms.bms_string WHERE string_key=?")) {
			statement.setString(1, stringKey);
			try (var result = statement.executeQuery()) {
				return result.next() ? result.getObject(1, UUID.class) : null;
			}
		}
	}

	private static void ensureProcessorState(Connection connection, UUID stringId, boolean r3) throws SQLException {
		try (var statement = connection.prepareStatement(r3 ? """
			INSERT INTO bms.string_runtime (string_id,soc_initialized,history_initialized,alarm_initialized)
			VALUES (?,false,false,false) ON CONFLICT DO NOTHING
			""" : """
			INSERT INTO bms.monitoring_alarm_processor_state(string_id) VALUES (?) ON CONFLICT DO NOTHING
			""")) {
			statement.setObject(1, stringId);
			statement.executeUpdate();
		}
	}

	private static Checkpoint lockProcessorState(Connection connection, UUID stringId, boolean r3) throws SQLException {
		try (var statement = connection.prepareStatement(r3 ? """
			SELECT alarm_last_generation,alarm_last_sequence,alarm_last_captured_at,
			    alarm_last_publication_generation,alarm_last_publication_revision
			FROM bms.string_runtime WHERE string_id=? FOR UPDATE
			""" : """
			SELECT last_generation,last_sequence,last_captured_at,last_publication_generation,last_publication_revision
			FROM bms.monitoring_alarm_processor_state WHERE string_id=? FOR UPDATE
			""")) {
			statement.setObject(1, stringId);
			try (var result = statement.executeQuery()) {
				if (!result.next()) throw new SQLException("Alarm processor state was not created");
				return new Checkpoint(result.getObject(1, UUID.class), (Long) result.getObject(2), instant(result, 3),
						result.getObject(4, UUID.class), (Long) result.getObject(5));
			}
		}
	}

	private static Map<SubjectKey, StoredState> loadStates(Connection connection, UUID stringId, boolean r3)
			throws SQLException {
		var result = new LinkedHashMap<SubjectKey, StoredState>();
		try (var statement = connection.prepareStatement("""
			SELECT alarm_type,cell_index,lifecycle_status,raise_count,clear_count,condition_active,
				occurrence_id,last_observed_value::float8,last_threshold_value::float8,last_reason,last_generation,
				last_sequence,last_captured_at
			FROM %s WHERE string_id=? FOR UPDATE
			""".formatted(conditionTable(r3)))) {
			statement.setObject(1, stringId);
			try (var rows = statement.executeQuery()) {
				while (rows.next()) {
					var key = new SubjectKey(Alarm.valueOf(rows.getString(1)), (Integer) rows.getObject(2));
					var state = new State(Status.valueOf(rows.getString(3)), rows.getInt(4), rows.getInt(5),
							rows.getBoolean(6));
					result.put(key, new StoredState(key, state, (Long) rows.getObject(7),
							(Double) rows.getObject(8), (Double) rows.getObject(9), rows.getString(10),
							new FrameIdentity(rows.getObject(11, UUID.class), value(rows, 12), instant(rows, 13))));
				}
			}
		}
		return result;
	}

	private static void updateProcessorState(Connection connection, UUID stringId, BmsMonitoringSnapshot frame,
			boolean r3) throws SQLException {
		try (var statement = connection.prepareStatement(r3 ? """
			UPDATE bms.string_runtime SET alarm_initialized=true,
			    alarm_last_generation=?,alarm_last_sequence=?,alarm_last_captured_at=?,alarm_last_publication_generation=?,
			    alarm_last_publication_revision=?,alarm_updated_at=now() WHERE string_id=?
			""" : """
			UPDATE bms.monitoring_alarm_processor_state
			SET last_generation=?,last_sequence=?,last_captured_at=?,last_publication_generation=?,
				last_publication_revision=?,updated_at=now() WHERE string_id=?
			""")) {
			statement.setObject(1, frame.snapshotGeneration());
			statement.setLong(2, frame.snapshotSequence());
			statement.setTimestamp(3, Timestamp.from(frame.capturedAt()));
			statement.setObject(4, frame.publicationGeneration());
			statement.setLong(5, frame.publicationRevision());
			statement.setObject(6, stringId);
			statement.executeUpdate();
		}
	}

	private static void upsertState(Connection connection, UUID stringId, SubjectKey key, State state,
			long occurrenceId, AlarmConditionResolver.Result observation, BmsMonitoringSnapshot frame, boolean r3) throws SQLException {
		try (var statement = connection.prepareStatement("""
			INSERT INTO %s AS prior (
				string_id,alarm_type,subject_key,cell_index,lifecycle_status,raise_count,clear_count,
				condition_active,occurrence_id,last_observed_value,last_threshold_value,last_reason,
				last_generation,last_sequence,last_captured_at,updated_at)
			VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,now())
			ON CONFLICT (string_id,alarm_type,subject_key) DO UPDATE SET
				lifecycle_status=EXCLUDED.lifecycle_status,raise_count=EXCLUDED.raise_count,
				clear_count=EXCLUDED.clear_count,condition_active=EXCLUDED.condition_active,
				occurrence_id=EXCLUDED.occurrence_id,last_observed_value=COALESCE(EXCLUDED.last_observed_value,
					prior.last_observed_value),
				last_threshold_value=COALESCE(EXCLUDED.last_threshold_value,
					prior.last_threshold_value),last_reason=EXCLUDED.last_reason,
				last_generation=EXCLUDED.last_generation,last_sequence=EXCLUDED.last_sequence,
				last_captured_at=EXCLUDED.last_captured_at,updated_at=now()
			""".formatted(conditionTable(r3)))) {
			int index = 1;
			statement.setObject(index++, stringId);
			statement.setString(index++, key.alarm().name());
			statement.setString(index++, key.subjectKey());
			setInteger(statement, index++, key.cellIndex());
			statement.setString(index++, state.status().name());
			statement.setInt(index++, state.raiseCount());
			statement.setInt(index++, state.clearCount());
			statement.setBoolean(index++, state.conditionActive());
			if (occurrenceId == 0) statement.setNull(index++, Types.BIGINT); else statement.setLong(index++, occurrenceId);
			setDouble(statement, index++, observation.observed());
			setDouble(statement, index++, observation.threshold());
			statement.setString(index++, observation.reason());
			statement.setObject(index++, frame.snapshotGeneration());
			statement.setLong(index++, frame.snapshotSequence());
			statement.setTimestamp(index, Timestamp.from(frame.capturedAt()));
			statement.executeUpdate();
		}
	}

	private static String conditionTable(boolean r3) {
		return r3 ? "bms.alarm_condition" : "bms.monitoring_alarm_state";
	}

	private static String occurrenceTable(boolean r3) {
		return r3 ? "bms.alarm_occurrence" : "bms.monitoring_alarm_occurrence";
	}

	private static long insertR3Occurrence(Connection connection, UUID stringId, SubjectKey key,
			AlarmConditionResolver.Result observation, BmsMonitoringSnapshot frame, AlarmLifecyclePolicy.Rule rule,
			Instant at) throws SQLException {
		try (var insert = connection.prepareStatement("""
				INSERT INTO bms.alarm_occurrence (
				    string_id,alarm_type,subject_key,cell_index,status,condition_active,raised_at,
				    trigger_observed_value,trigger_threshold_value,trigger_reason,trigger_source_generation,
				    trigger_source_sequence,trigger_captured_at,trigger_lifecycle_rule_version,trigger_raise_samples,
				    trigger_clear_samples,trigger_hysteresis_value,trigger_hysteresis_unit,trigger_latching,
				    trigger_policy_epoch,trigger_reference_kind,trigger_reference_value,trigger_unit,
				    trigger_run_id,trigger_charge_current_limit_a,trigger_reference_sample_id)
				VALUES (?,?,?,?,'ACTIVE',true,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING id
				""")) {
			int i = 1;
			insert.setObject(i++, stringId);
			insert.setString(i++, key.alarm().name());
			insert.setString(i++, key.subjectKey());
			setInteger(insert, i++, key.cellIndex());
			insert.setTimestamp(i++, Timestamp.from(at));
			setDouble(insert, i++, observation.observed());
			setDouble(insert, i++, observation.threshold());
			insert.setString(i++, observation.reason());
			insert.setObject(i++, frame.snapshotGeneration());
			insert.setLong(i++, frame.snapshotSequence());
			insert.setTimestamp(i++, Timestamp.from(frame.capturedAt()));
			i = setRule(insert, i, rule, true);
			insert.setLong(i++, frame.thresholds() == null ? 0 : frame.thresholds().policyVersion());
			var facts = triggerFacts(frame, key.alarm(), observation);
			insert.setString(i++, facts.referenceKind());
			setDouble(insert, i++, facts.referenceValue());
			insert.setString(i++, facts.unit());
			var context = frame.activeCalibration();
			setLong(insert, i++, findTriggerRun(connection, stringId, context));
			setDouble(insert, i++, context == null ? null : context.chargeCurrentLimitA());
			setLong(insert, i, facts.sampleId());
			try (var row = insert.executeQuery()) {
				row.next();
				var id = row.getLong(1);
				if (key.alarm() == Alarm.SENSOR_MODULE_FAILURE) {
					var cells = SensorBatchEvidence.cells(frame);
					try (var update=connection.prepareStatement("UPDATE bms.alarm_occurrence SET trigger_affected_cell_indices=?,affected_cell_indices=?,current_affected_cell_indices=? WHERE id=?")) {
						var array=connection.createArrayOf("integer",cells.toArray());update.setArray(1,array);update.setArray(2,array);update.setArray(3,array);update.setLong(4,id);update.executeUpdate();
					}
				}
				return id;
			}
		}
	}

	private static List<Integer> readIndices(ResultSet rows, int index) throws SQLException {
		var array=rows.getArray(index);
		if(array==null)return List.of();
		try { return List.of((Integer[])array.getArray()); } finally { array.free(); }
	}

	private static void updateSensorEvidence(Connection connection,long id,List<Integer> cells) throws SQLException {
		try(var query=connection.prepareStatement("""
			UPDATE bms.alarm_occurrence SET current_affected_cell_indices=?,
			 affected_cell_indices=ARRAY(SELECT DISTINCT value FROM unnest(affected_cell_indices || ?::integer[]) value ORDER BY value)
			 WHERE id=?
			""")) {
			var array=connection.createArrayOf("integer",cells.toArray());query.setArray(1,array);query.setArray(2,array);query.setLong(3,id);query.executeUpdate();
		}
	}

	private static Long findTriggerRun(Connection connection, UUID stringId, ActiveCalibrationContext context)
			throws SQLException {
		if (context == null || !context.active() || context.calibrationStageId() == null
				|| context.calibrationProcessId() == null
				|| context.processAttemptNumber() == null) {
			return null;
		}
		// Match the attempt captured in the frame, even if a different run is now current.
		try (var query = connection.prepareStatement("""
				SELECT run.id FROM bms.calibration_run run
				JOIN bms.calibration_step process ON process.id=run.step_id
				JOIN bms.calibration_step stage ON stage.id=process.parent_stage_id
				JOIN bms.calibration_event event ON event.id=stage.event_id
				WHERE event.string_id=? AND event.id=? AND stage.id=? AND process.id=? AND run.attempt_number=?
				""")) {
			query.setObject(1, stringId);
			query.setLong(2, context.calibrationEventId());
			query.setLong(3, context.calibrationStageId());
			query.setLong(4, context.calibrationProcessId());
			query.setInt(5, context.processAttemptNumber());
			try (var rows = query.executeQuery()) {
				return rows.next() ? rows.getLong(1) : null;
			}
		}
	}

	private static void writeLifecycleTransition(Connection connection, long occurrenceId, Transition transition,
			Status nextStatus, AlarmConditionResolver.Result observation, BmsMonitoringSnapshot frame,
			AlarmLifecyclePolicy.Rule rule, Instant at, boolean r3) throws SQLException {
		if (!r3) {
			insertTransition(connection, occurrenceId, transition.name(), observation.observed(),
					observation.threshold(), observation.reason(), FrameIdentity.of(frame), rule, at, null);
			return;
		}
		var toStatus = switch (transition) {
		case CLEARED -> "CLEARED";
		case CONDITION_CLEARED -> nextStatus == Status.LATCHED ? "LATCHED" : "ACTIVE";
		default -> "ACTIVE";
		};
		try (var insert = connection.prepareStatement("""
				WITH action AS (
				    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_name_at_action,command_code,outcome)
				    VALUES (?,'SYSTEM','BMS',?,'SUCCESS') RETURNING id
				)
				INSERT INTO bms.alarm_transition (occurrence_id,action_id,transition_type,occurred_at,
				    from_status,to_status,source_generation,source_sequence,captured_at,observed_value,
				    threshold_value,reason,unit,lifecycle_rule_version,raise_samples,clear_samples,
				    hysteresis_value,hysteresis_unit,latching,affected_cell_indices)
				SELECT o.id,a.id,?,?,CASE WHEN ? THEN NULL ELSE o.status END,?,?,?,?,?,?,?,o.trigger_unit,?,?,?,?,?,?,CASE WHEN o.alarm_type='SENSOR_MODULE_FAILURE' THEN ?::integer[] ELSE '{}'::integer[] END
				FROM bms.alarm_occurrence o CROSS JOIN action a WHERE o.id=?
				""")) {
			int i = 1;
			insert.setTimestamp(i++, Timestamp.from(at));
			insert.setString(i++, "ALARM_" + transition.name());
			insert.setString(i++, transition.name());
			insert.setTimestamp(i++, Timestamp.from(at));
			insert.setBoolean(i++, transition == Transition.RAISED);
			insert.setString(i++, toStatus);
			insert.setObject(i++, frame.snapshotGeneration());
			insert.setLong(i++, frame.snapshotSequence());
			insert.setTimestamp(i++, Timestamp.from(frame.capturedAt()));
			setDouble(insert, i++, observation.observed());
			setDouble(insert, i++, observation.threshold());
			insert.setString(i++, observation.reason());
			i = setRule(insert, i, rule, true);
			insert.setArray(i++, connection.createArrayOf("integer", SensorBatchEvidence.cells(frame).toArray()));
			insert.setLong(i, occurrenceId);
			if (insert.executeUpdate() != 1) {
				throw new SQLException("Missing R3 alarm occurrence for transition");
			}
		}
	}

	private static long insertOccurrence(Connection connection, UUID stringId, SubjectKey key,
			AlarmConditionResolver.Result observation, BmsMonitoringSnapshot frame, AlarmLifecyclePolicy.Rule rule,
			Instant at) throws SQLException {
		try (var statement = connection.prepareStatement("""
			INSERT INTO bms.monitoring_alarm_occurrence (
				string_id,alarm_type,subject_key,cell_index,status,condition_active,raised_at,
				trigger_observed_value,trigger_threshold_value,trigger_reason,trigger_generation,
				trigger_sequence,trigger_captured_at,active_calibration_event_id,active_calibration_stage_id,
				active_calibration_process_id,active_event_type,active_stage_type,active_process_type,
				active_charge_current_limit_a,policy_version,raise_samples,clear_samples,hysteresis_value,
				hysteresis_unit,latching,trigger_policy_version,trigger_reference_kind,trigger_reference_value,trigger_unit)
			VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING id
			""")) {
			int index = 1;
			statement.setObject(index++, stringId);
			statement.setString(index++, key.alarm().name());
			statement.setString(index++, key.subjectKey());
			setInteger(statement, index++, key.cellIndex());
			statement.setString(index++, "ACTIVE");
			statement.setBoolean(index++, true);
			statement.setTimestamp(index++, Timestamp.from(at));
			setDouble(statement, index++, observation.observed());
			setDouble(statement, index++, observation.threshold());
			statement.setString(index++, observation.reason());
			statement.setObject(index++, frame.snapshotGeneration());
			statement.setLong(index++, frame.snapshotSequence());
			statement.setTimestamp(index++, Timestamp.from(frame.capturedAt()));
			var context = frame.activeCalibration();
			setLong(statement, index++, context.calibrationEventId());
			setLong(statement, index++, context.calibrationStageId());
			setLong(statement, index++, context.calibrationProcessId());
			statement.setString(index++, context.eventType());
			statement.setString(index++, context.stageType());
			statement.setString(index++, context.processType());
			setDouble(statement, index++, context.chargeCurrentLimitA());
			index=setRule(statement, index, rule);
            statement.setLong(index++,frame.thresholds()==null?0:frame.thresholds().policyVersion());
            var facts=triggerFacts(frame,key.alarm(),observation);
            statement.setString(index++,facts.referenceKind());setDouble(statement,index++,facts.referenceValue());statement.setString(index,facts.unit());
			try (var result = statement.executeQuery()) {
				result.next();
				return result.getLong(1);
			}
		}
	}

    private static MonitoringAlarmService.TriggerFacts triggerFacts(BmsMonitoringSnapshot frame,Alarm alarm,AlarmConditionResolver.Result observation) {
        String kind=null;Double value=null;
        if(frame.thresholds()!=null) switch(alarm) {
            case LOW_CELL_VOLTAGE,HIGH_CELL_VOLTAGE -> {kind="LIVE_AVERAGE";value=frame.string().averageCellVoltageV();}
            case CELL_RESISTANCE -> {
				if (frame.liveResistanceAlarmReferenceUohm() != null) {
					kind = "LIVE_AVERAGE";
					value = frame.liveResistanceAlarmReferenceUohm();
				} else {
					kind = frame.alarmTestReference() != null ? "APPROVED_RECOVERY_FLOAT"
							: frame.referenceAvailable() ? "INITIAL_BASELINE" : null;
					double multiplier = frame.thresholds().resistanceBaselineMultiplier();
					if (kind != null && observation.threshold() != null && multiplier > 0) {
						value = observation.threshold() / multiplier;
					}
				}
            }
            case FLOAT_CHARGE_OVERCURRENT -> {
                kind = frame.alarmTestReference() != null ? "APPROVED_RECOVERY_FLOAT" : "INITIAL_BASELINE_FLOAT_CURRENT";
				var multiplier = frame.thresholds().floatCurrentBaselineMultiplier();
                if(observation.threshold()!=null&&multiplier>0)value=observation.threshold()/multiplier;
            }
            case CELL_TEMPERATURE -> {
                boolean ambient=observation.reason()!=null&&observation.reason().toLowerCase(java.util.Locale.ROOT).contains("ambient");
                kind=ambient?"AMBIENT_TEMPERATURE":"LIVE_AVERAGE";
                value=ambient?frame.string().ambientTemperatureC():frame.string().averageCellTemperatureC();
            }
            default -> { }
        }
        String unit=switch(alarm) {
            case LOW_CELL_VOLTAGE,HIGH_CELL_VOLTAGE,BATTERY_VOLTAGE_LOW,BATTERY_VOLTAGE_HIGH,MIDPOINT_VOLTAGE -> "V";
            case CELL_RESISTANCE -> "uohm";
            case CELL_TEMPERATURE,HIGH_AMBIENT_TEMPERATURE -> "°C";
            case FLOAT_CHARGE_OVERCURRENT,CHARGE_OVERCURRENT -> "A";
            case LOW_SOC -> "%";
            case SENSOR_MODULE_FAILURE -> null;
        };
        var reference = frame.alarmTestReference();
		var sampleId = reference != null
				&& (alarm == Alarm.FLOAT_CHARGE_OVERCURRENT || "APPROVED_RECOVERY_FLOAT".equals(kind))
				? reference.floatSampleId() : null;
		return new MonitoringAlarmService.TriggerFacts(kind, value, unit, sampleId);
    }

	private static void insertTransition(Connection connection, long occurrenceId, String type, Double observed,
			Double threshold, String reason, FrameIdentity frame,
			AlarmLifecyclePolicy.Rule rule, Instant at, String actor) throws SQLException {
		try (var statement = connection.prepareStatement("""
			INSERT INTO bms.monitoring_alarm_transition (
				occurrence_id,transition_type,transitioned_at,actor,observed_value,threshold_value,reason,
				source_generation,source_sequence,source_captured_at,policy_version,raise_samples,clear_samples,hysteresis_value,hysteresis_unit,latching,unit)
			VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,(SELECT trigger_unit FROM bms.monitoring_alarm_occurrence WHERE id=?)) ON CONFLICT DO NOTHING
			""")) {
			int index = 1;
			statement.setLong(index++, occurrenceId);
			statement.setString(index++, type);
			statement.setTimestamp(index++, Timestamp.from(at));
			statement.setString(index++, actor);
			setDouble(statement, index++, observed);
			setDouble(statement, index++, threshold);
			statement.setString(index++, reason);
			statement.setObject(index++, frame.generation());
			statement.setLong(index++, frame.sequence());
			statement.setTimestamp(index++, Timestamp.from(frame.capturedAt()));
			setRule(statement, index, rule);
			statement.setLong(17,occurrenceId);
			statement.executeUpdate();
		}
	}

	private static void markConditionCleared(Connection connection, long occurrenceId, Status status, Instant at, boolean r3)
			throws SQLException {
		try (var statement = connection.prepareStatement("""
			UPDATE %s SET condition_active=FALSE,condition_cleared_at=?,status=?%s WHERE id=?
			""".formatted(occurrenceTable(r3),r3 ? ",current_affected_cell_indices='{}'::integer[]" : ""))) {
			statement.setTimestamp(1, Timestamp.from(at));
			statement.setString(2, status == Status.LATCHED ? "LATCHED" : "ACTIVE");
			statement.setLong(3, occurrenceId);
			statement.executeUpdate();
		}
	}

	private static void reactivateOccurrence(Connection connection, long occurrenceId, boolean r3) throws SQLException {
		try (var statement = connection.prepareStatement("""
			UPDATE %s
			SET condition_active=TRUE,condition_cleared_at=NULL,status='ACTIVE' WHERE id=?
			""".formatted(occurrenceTable(r3)))) {
			statement.setLong(1, occurrenceId);
			statement.executeUpdate();
		}
	}

	private static void clearOccurrence(Connection connection, long occurrenceId, Instant at) throws SQLException {
		clearOccurrence(connection, occurrenceId, at, false);
	}

	private static void clearOccurrence(Connection connection, long occurrenceId, Instant at, boolean r3) throws SQLException {
		try (var statement = connection.prepareStatement("""
			UPDATE %s SET condition_active=FALSE,status='CLEARED',cleared_at=?%s WHERE id=?
			""".formatted(occurrenceTable(r3),r3 ? ",current_affected_cell_indices='{}'::integer[]" : ""))) {
			statement.setTimestamp(1, Timestamp.from(at));
			statement.setLong(2, occurrenceId);
			statement.executeUpdate();
		}
	}

	private static boolean occurrenceAcknowledged(Connection connection, long occurrenceId, boolean r3) throws SQLException {
		try (var statement = connection.prepareStatement(
				r3 ? "SELECT ack_transition_id IS NOT NULL FROM bms.alarm_occurrence WHERE id=?"
						: "SELECT acknowledged_at IS NOT NULL FROM bms.monitoring_alarm_occurrence WHERE id=?")) {
			statement.setLong(1, occurrenceId);
			try (var result = statement.executeQuery()) {
				result.next();
				return result.getBoolean(1);
			}
		}
	}

	private static Occurrence lockOccurrence(Connection connection, long occurrenceId) throws SQLException {
		try (var statement = connection.prepareStatement("""
			SELECT string_id,alarm_type,subject_key,cleared_at IS NOT NULL,acknowledged_at IS NOT NULL,
				raise_samples,clear_samples,hysteresis_value,hysteresis_unit,latching
			FROM bms.monitoring_alarm_occurrence WHERE id=? FOR UPDATE
			""")) {
			statement.setLong(1, occurrenceId);
			try (var row = statement.executeQuery()) {
				if (!row.next()) return null;
                var rule = new AlarmLifecyclePolicy.Rule(row.getInt(6), row.getInt(7), row.getDouble(8),
                        AlarmLifecyclePolicy.HysteresisUnit.valueOf(row.getString(9)), row.getBoolean(10));
				return new Occurrence(row.getObject(1, UUID.class), Alarm.valueOf(row.getString(2)), row.getString(3),
						row.getBoolean(4), row.getBoolean(5), rule);
			}
		}
	}

	private static StoredState lockStateForOccurrence(Connection connection, long occurrenceId) throws SQLException {
		try (var statement = connection.prepareStatement("""
			SELECT alarm_type,cell_index,lifecycle_status,raise_count,clear_count,condition_active,
				last_observed_value,last_threshold_value,last_reason,last_generation,last_sequence,last_captured_at
			FROM bms.monitoring_alarm_state WHERE occurrence_id=? FOR UPDATE
			""")) {
			statement.setLong(1, occurrenceId);
			try (var row = statement.executeQuery()) {
				if (!row.next()) return null;
				var key = new SubjectKey(Alarm.valueOf(row.getString(1)), (Integer) row.getObject(2));
				return new StoredState(key, new State(Status.valueOf(row.getString(3)), row.getInt(4), row.getInt(5),
						row.getBoolean(6)), occurrenceId, (Double) row.getObject(7), (Double) row.getObject(8),
						row.getString(9), new FrameIdentity(row.getObject(10, UUID.class), row.getLong(11), instant(row, 12)));
			}
		}
	}

	private static void markAcknowledged(Connection connection, long occurrenceId, String actor, Instant at)
			throws SQLException {
		try (var statement = connection.prepareStatement("""
			UPDATE bms.monitoring_alarm_occurrence SET acknowledged_at=?,acknowledged_by=? WHERE id=?
			""")) {
			statement.setTimestamp(1, Timestamp.from(at));
			statement.setString(2, actor);
			statement.setLong(3, occurrenceId);
			statement.executeUpdate();
		}
	}

	private static void insertAckTransition(Connection connection, Occurrence occurrence, StoredState state,
			String actor, Instant at) throws SQLException {
		insertTransition(connection, state.occurrenceId(), "ACKNOWLEDGED", state.observed(), state.threshold(),
				"Alarm acknowledged", state.frame(), occurrence.rule(), at, actor);
	}

	private static void setInactive(Connection connection, UUID stringId, Alarm alarm, String subjectKey)
			throws SQLException {
		try (var statement = connection.prepareStatement("""
			UPDATE bms.monitoring_alarm_state SET lifecycle_status='INACTIVE',raise_count=0,clear_count=0,
				condition_active=FALSE,occurrence_id=NULL,updated_at=now()
			WHERE string_id=? AND alarm_type=? AND subject_key=?
			""")) {
			statement.setObject(1, stringId);
			statement.setString(2, alarm.name());
			statement.setString(3, subjectKey);
			statement.executeUpdate();
		}
	}

	private static <T> T rollback(Connection connection, T result) throws SQLException {
		connection.rollback();
		return result;
	}


	private static int setRule(PreparedStatement statement, int index, AlarmLifecyclePolicy.Rule rule)
			throws SQLException {
		return setRule(statement, index, rule, false);
	}

	private static int setRule(PreparedStatement statement, int index, AlarmLifecyclePolicy.Rule rule, boolean r3)
			throws SQLException {
		statement.setInt(index++, AlarmLifecyclePolicy.VERSION);
		statement.setInt(index++, rule.raiseSamples());
		statement.setInt(index++, rule.clearSamples());
		statement.setDouble(index++, rule.hysteresis());
		// R3 stores this unit in VARCHAR(16). The history API exposes the public name.
		statement.setString(index++, r3 && rule.hysteresisUnit() == AlarmLifecyclePolicy.HysteresisUnit.THRESHOLD_FRACTION
				? "FRACTION" : rule.hysteresisUnit().name());
		statement.setBoolean(index++, rule.latching());
		return index;
	}

	private static void setDouble(PreparedStatement statement, int index, Double value) throws SQLException {
		if (value == null || !Double.isFinite(value)) statement.setNull(index, Types.DOUBLE);
		else statement.setDouble(index, value);
	}

	private static void setInteger(PreparedStatement statement, int index, Integer value) throws SQLException {
		if (value == null) statement.setNull(index, Types.INTEGER); else statement.setInt(index, value);
	}

	private static void setLong(PreparedStatement statement, int index, Long value) throws SQLException {
		if (value == null) statement.setNull(index, Types.BIGINT); else statement.setLong(index, value);
	}

	private static Instant instant(ResultSet result, int index) throws SQLException {
		var value = result.getTimestamp(index);
		return value == null ? null : value.toInstant();
	}

	private static long value(ResultSet result, int index) throws SQLException {
		var value = (Long) result.getObject(index);
		return value == null ? 0 : value;
	}

	private record SubjectKey(Alarm alarm, Integer cellIndex) {
		String subjectKey() {
			return this.cellIndex == null ? "STRING" : "CELL:" + this.cellIndex;
		}
	}

	private record Checkpoint(UUID generation, Long sequence, Instant capturedAt,
			UUID publicationGeneration, Long publicationRevision) {
	}

	private record FrameIdentity(UUID generation, long sequence, Instant capturedAt) {
		static FrameIdentity of(BmsMonitoringSnapshot frame) {
			return new FrameIdentity(frame.snapshotGeneration(), frame.snapshotSequence(), frame.capturedAt());
		}
	}

	private record StoredState(SubjectKey key, State state, Long occurrenceId, Double observed, Double threshold,
			String reason, FrameIdentity frame) {
		static StoredState inactive(SubjectKey key) {
			return new StoredState(key, State.inactive(), null, null, null, null, null);
		}
	}

	private record Occurrence(UUID stringId, Alarm alarm, String subjectKey, boolean cleared, boolean acknowledged,
			AlarmLifecyclePolicy.Rule rule) {
	}

	private record AppliedTransitions(long occurrenceId, boolean forceInactive) {
	}
}
