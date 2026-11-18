package io.openems.edge.bms.service.calibration.implement.persistence;

import io.openems.edge.bms.service.calibration.implement.CalibrationCalculations;
import io.openems.edge.bms.service.calibration.implement.CalibrationCommandValidator;
import io.openems.edge.bms.service.calibration.implement.CalibrationDemoTimeScale;
import io.openems.edge.bms.service.calibration.implement.CalibrationDischargeSampling;
import io.openems.edge.bms.service.calibration.model.CalibrationEventConfiguration.DischargeEndpointMode;
import io.openems.edge.bms.service.calibration.model.CalibrationEventConfiguration.DischargeMethod;
import io.openems.edge.bms.service.discharge.model.DischargeCurrentDirection;
import io.openems.edge.bms.service.calibration.implement.CalibrationManualEvidencePolicy;
import io.openems.edge.bms.service.calibration.implement.CalibrationProcessDefinition;
import io.openems.edge.bms.service.calibration.implement.CalibrationRetainedCurrentPolicy;
import io.openems.edge.bms.service.calibration.implement.CalibrationSamplePersistencePolicy;
import io.openems.edge.bms.service.calibration.implement.InitialBaselineCurveIntegrity;
import io.openems.edge.bms.service.calibration.implement.monitors.ChargeStageMonitor;
import io.openems.edge.bms.service.calibration.implement.monitors.CooldownStageMonitor;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ManualCompletionCriterion;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ManualCompletionPreview;
import io.openems.edge.bms.service.calibration.implement.monitors.DischargeStageMonitor;
import io.openems.edge.bms.service.calibration.implement.monitors.FloatChargeStageMonitor;
import io.openems.edge.bms.service.calibration.implement.monitors.InspectionStageMonitor;

import io.openems.edge.bms.service.calibration.implement.CalibrationConflictException;
import io.openems.edge.bms.service.calibration.model.CalibrationEventConfiguration;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels;
import io.openems.edge.bms.service.calibration.model.CalibrationEventType;
import io.openems.edge.bms.service.calibration.model.CalibrationMeasurement;
import io.openems.edge.bms.service.calibration.implement.CalibrationEventWorker;
import io.openems.edge.bms.service.calculation.implement.checkpoint.persistence.R3SocEstimatorCheckpointRepository;
import io.openems.edge.bms.service.calculation.contracts.BmsStringCalculator;
import io.openems.edge.common.component.ComponentManager;
import io.openems.edge.bms.service.calibration.model.CalibrationStageEvaluation;
import io.openems.edge.bms.service.calibration.model.CalibrationStageType;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.postgresql.util.PGobject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ActionCode;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.AllowedAction;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.CreateCommand;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.DeleteDraftCommand;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.DeletedEvent;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.EventDetail;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.EventStatus;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.EventSummary;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ReferenceCurve;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.CurvePoint;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.CurvePointPage;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ExecuteActionCommand;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.EventHistory;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ManualEvidence;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ManualEvidenceCommand;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.RedoStageCommand;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.Report;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.Sample;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.CellSample;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.CompleteProcessCommand;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ConfirmDischargeStoppedCommand;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ConfigureDemoTimeScaleCommand;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ConfigureDischargeSafetyFloorCommand;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ConfigureDischargeMonitorCommand;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ConfigureFloatStablePolicyCommand;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ConfigureActiveFloatCurrentRangeCommand;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ConfigureActiveVocDeadbandCommand;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.Process;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ProcessState;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.Transition;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.SampleWrite;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.StartProcessCommand;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.Stage;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.StageState;
import io.openems.edge.bms.service.calibration.model.CalibrationEventModels.WorkerEvent;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;
import io.openems.edge.bms.service.persistence.implement.StringConfigVersionStore;

/** One JDBC transaction owner for the complete calibration aggregate. */
@Component(name = "io.openems.edge.bms.platform.calibration.CalibrationEventStore", service = CalibrationEventStore.class)
public class CalibrationEventStore {

	private static final Gson GSON = new GsonBuilder().serializeNulls().create();
	private static final Gson R3_REPORT_GSON = new GsonBuilder().serializeNulls()
			.registerTypeAdapter(Instant.class, (com.google.gson.JsonSerializer<Instant>)
					(value, type, context) -> new com.google.gson.JsonPrimitive(value.toString()))
			.create();
	private static final Logger LOG = LoggerFactory.getLogger(CalibrationEventStore.class);

	@Reference
	private BmsDatabase database;
	@Reference
	private ComponentManager componentManager;
	private final Set<Long> warnedIncompatibleWorkerEvents = ConcurrentHashMap.newKeySet();

	public EventDetail create(CreateCommand command) throws SQLException {
		try (var connection = this.database.getConnection()) {
			return transaction(connection, c -> {
				if (this.database.usesR3Schema()) {
					return createR3Draft(c, command);
				}
				if (command.configuration().eventType() == CalibrationEventType.PERIODIC_DISCHARGE
						&& command.referenceCalibrationEventId() == null) {
					throw new IllegalArgumentException("Periodic Discharge requires an approved Initial Baseline reference");
				}
				var referenceBaselineAh = validateReference(c, command.stringId(),
						command.referenceCalibrationEventId());
				var configuration = withReference(command.configuration(), command.configuration().eventType(), referenceBaselineAh);
				long eventId;
				try (var insert = c.prepareStatement("""
					INSERT INTO bms.calibration_event
						(string_id,event_type,
						 created_by,created_by_name)
					VALUES (?,?,?,?) RETURNING id
					""")) {
					insert.setObject(1, command.stringId());
					insert.setString(2, configuration.eventType().name());
					insert.setObject(3, command.actor().id());
					insert.setString(4, command.actor().name());
					try (var result = insert.executeQuery()) {
						result.next();
						eventId = result.getLong(1);
					}
				}
				CalibrationConfigurationRepository.insert(c,eventId,configuration);
				CalibrationListsRepository.writeEventMissingEvidence(c,eventId,initialMissingEvidence(configuration.eventType()));
				return loadDetail(c, eventId, false);
			});
		}
	}

	private static EventDetail createR3Draft(Connection connection, CreateCommand command) throws SQLException {
		var config = command.configuration();
		var type = config.eventType() == CalibrationEventType.PERIODIC_DISCHARGE
				? CalibrationEventType.SIX_MONTH_INSPECTION : config.eventType();
		lockR3ConfiguredString(connection, command.stringId());
		var current = currentStringVersion(connection, command.stringId(), true);
		if (current == null) throw new IllegalArgumentException("The battery string has no current configuration");
		config = applyStringVersion(config, current);
		FrozenBaseline baseline = null;
		if (type == CalibrationEventType.SIX_MONTH_INSPECTION) {
			if (config.dischargeEndpointMode() != DischargeEndpointMode.PARTIAL_DOD) {
				throw new IllegalArgumentException("Six Month Inspection requires PARTIAL_DOD with a target of 35 to 65 percent");
			}
			baseline = activeR3Baseline(connection, command.stringId(), config.cellCount());
			if (command.referenceCalibrationEventId() != null
					&& command.referenceCalibrationEventId().longValue() != baseline.eventId()) {
				throw new IllegalArgumentException("Six Month Inspection must use the string's active capacity baseline");
			}
			config = withReference(config, type, baseline.capacityAh());
		} else if (command.referenceCalibrationEventId() != null) {
			throw new IllegalArgumentException("A reference baseline applies only to Six Month Inspection");
		}
		long id;
		try (var insert = connection.prepareStatement("""
				INSERT INTO bms.calibration_event (
				    string_id,event_type,status,event_version,measurement_revision,created_at,string_key_at_create,
				    frozen_reference_run_id,cell_count,rated_capacity_ah,capacity_reference_ah,reference_baseline_ah,cutoff_cell_v,float_cell_v,boost_cell_v,
				    float_temp_coefficient_mv,boost_temp_coefficient_mv,float_tolerance_per_cell_v,
				    boost_tolerance_per_cell_v,current_direction,mapping_version,deadband_a,initial_float_limit_a,
				    periodic_float_limit_a,float_overcurrent_reference_a,charge_current_limit_a,sample_interval_s,
				    freshness_s,discharge_method,endpoint_mode,target_dod_pct,voltage_floor_policy,float_stable_minutes,
				    float_tolerance_string_v,float_current_min_a,float_current_max_a,safety_floor_cell_v)
				VALUES (?,?,'DRAFT',1,0,now(),?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
				RETURNING id
				""")) {
			Object[] values = { command.stringId(), config.eventType().name(), config.stringKey(),
					baseline == null ? null : baseline.runId(), config.cellCount(),
					config.ratedCapacityAh(), config.capacityReferenceAh(), config.referenceBaselineAh(), config.cutoffVoltagePerCell(),
					config.floatVoltagePerCell(), config.boostVoltagePerCell(), config.floatTemperatureCoefficientMvPerCellC(),
					config.boostTemperatureCoefficientMvPerCellC(), config.floatVoltageTolerancePerCellV(),
					config.boostVoltageTolerancePerCellV(), config.currentDirection().name(), config.mappingVersion(),
					config.currentDeadbandA(), config.initialFloatCurrentLimitA(), config.periodicFloatCurrentLimitA(),
					config.floatOvercurrentReferenceA(), config.chargeCurrentLimitA(), config.sampleIntervalSeconds(),
					config.snapshotFreshnessSeconds(), config.dischargeMethod() == null ? null : config.dischargeMethod().name(),
					config.dischargeEndpointMode() == null ? null : config.dischargeEndpointMode().name(),
					config.targetDodPercent(), config.dischargeVoltageFloorPolicy(), config.floatStableDurationMinutes(),
					config.floatVoltageToleranceV(), config.floatCurrentMinA(), config.floatCurrentMaxA(),
					config.safetyFloorVoltagePerCell() };
			for (int i = 0; i < values.length; i++) insert.setObject(i + 1, values[i]);
			try (var row = insert.executeQuery()) {
				row.next();
				id = row.getLong(1);
			}
		}
		var actor = command.actor();
		try (var audit = connection.prepareStatement("""
				WITH action AS (
				    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
				        actor_role_at_action,command_code,outcome)
				    SELECT now(),'ACCOUNT',id,display_name,bms_role,'CREATE_EVENT','SUCCESS'
				    FROM bms.account WHERE id=? AND enabled RETURNING id
				)
				INSERT INTO bms.calibration_action (action_id,event_id,event_action_order,resulting_event_version,
				    event_state_after,scope_order,scope_kind,effect_kind)
				SELECT id,?,0,1,'DRAFT',0,'EVENT','LIFECYCLE' FROM action
				""")) {
			audit.setObject(1, actor.id());
			audit.setLong(2, id);
			if (audit.executeUpdate() != 1) throw new SQLException("Unable to record R3 draft creator");
		}
		return readR3Detail(connection, id);
	}

	private static void lockR3ConfiguredString(Connection connection, UUID stringId) throws SQLException {
		try (var lock = connection.prepareStatement("SELECT id FROM bms.battery_string WHERE id=? AND config_present FOR UPDATE")) {
			lock.setObject(1, stringId);
			try (var row = lock.executeQuery()) {
				if (!row.next()) throw new IllegalArgumentException("Battery string does not exist");
			}
		}
	}

	private record FrozenBaseline(long runId, long eventId, double capacityAh) { }

	private static FrozenBaseline activeR3Baseline(Connection connection, UUID stringId, int cellCount)
			throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT r.id,e.id,rt.endpoint_corrected_ah
				FROM bms.battery_string b
				JOIN bms.calibration_run r ON r.id=b.active_baseline_run_id
				JOIN bms.calibration_runtime rt ON rt.run_id=r.id
				JOIN bms.calibration_step process ON process.id=r.step_id AND process.step_type='CONTROLLED_DISCHARGE'
				JOIN bms.calibration_step stage ON stage.id=process.parent_stage_id AND stage.step_type='DISCHARGE'
				JOIN bms.calibration_event e ON e.id=stage.event_id AND e.string_id=b.id
				WHERE b.id=? AND e.cell_count=? AND e.event_type='INITIAL_BASELINE'
				    AND e.status='COMPLETED' AND e.endpoint_mode='FULL_CUTOFF'
				    AND r.state='COMPLETED' AND r.approved_at IS NOT NULL AND r.result_published_at IS NOT NULL
				    AND r.result_integrity_status='VALID' AND rt.endpoint_endpoint_type='CUTOFF'
				    AND rt.endpoint_corrected_ah>0 AND rt.safety_frozen_used_ah IS NULL
				""")) {
			query.setObject(1, stringId);
			query.setInt(2, cellCount);
			try (var row = query.executeQuery()) {
				if (!row.next()) {
					throw new IllegalArgumentException("Select an approved capacity baseline for this battery string before creating a Six Month Inspection");
				}
				return new FrozenBaseline(row.getLong(1), row.getLong(2), row.getDouble(3));
			}
		}
	}

	public List<EventSummary> list(UUID stringId) throws SQLException {
		var events = new ArrayList<EventSummary>();
		var sql = this.database.usesR3Schema() ? """
			SELECT e.id,e.string_id,e.event_type,e.status,current_run.step_id,e.event_version,e.measurement_revision,
			    created.actor_account_id,created.actor_name_at_action,e.created_at,e.closed_at,
			    approved.recorded_at,approved.actor_account_id,approved.actor_name_at_action
			FROM bms.calibration_event e
			LEFT JOIN bms.calibration_run current_run ON current_run.id=e.current_stage_run_id
			LEFT JOIN LATERAL (
			    SELECT a.actor_account_id,a.actor_name_at_action FROM bms.calibration_action c
			    JOIN bms.audit_action a ON a.id=c.action_id
			    WHERE c.event_id=e.id AND c.scope_kind='EVENT' AND a.command_code='CREATE_EVENT'
			    ORDER BY c.event_action_order LIMIT 1
			) created ON true
			LEFT JOIN LATERAL (
			    SELECT a.recorded_at,a.actor_account_id,a.actor_name_at_action FROM bms.calibration_action c
			    JOIN bms.audit_action a ON a.id=c.action_id
			    WHERE c.event_id=e.id AND c.effect_kind='BASELINE_APPROVAL'
			    ORDER BY c.event_action_order DESC LIMIT 1
			) approved ON true
			WHERE (?::uuid IS NULL OR e.string_id=?) ORDER BY e.created_at DESC,e.id DESC
			""" : """
			SELECT id,string_id,event_type,status,current_stage_id,event_version,measurement_revision,
				created_by,created_by_name,created_at,closed_at,baseline_approved_at,baseline_approved_by,
				baseline_approved_by_name
			FROM bms.calibration_event WHERE (? IS NULL OR string_id=?) ORDER BY created_at DESC
			""";
		try (var connection = this.database.getConnection(); var query = connection.prepareStatement(sql)) {
			query.setObject(1, stringId);
			query.setObject(2, stringId);
			try (var result = query.executeQuery()) {
				while (result.next()) {
					events.add(summary(result));
				}
			}
		}
		return List.copyOf(events);
	}

	static EventDetail readR3Detail(Connection connection, long id) throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT e.*,r.step_id AS current_step_id,reference_stage.event_id AS reference_event_id,
				    reference_event.cell_count AS reference_cell_count,created.actor_account_id,created.actor_name_at_action,
				    approved.recorded_at AS approved_at,approved.actor_account_id AS approved_id,approved.actor_name_at_action AS approved_name
				FROM bms.calibration_event e
				LEFT JOIN bms.calibration_run r ON r.id=e.current_stage_run_id
				LEFT JOIN bms.calibration_run reference_run ON reference_run.id=e.frozen_reference_run_id
				LEFT JOIN bms.calibration_step reference_process ON reference_process.id=reference_run.step_id
				LEFT JOIN bms.calibration_step reference_stage ON reference_stage.id=reference_process.parent_stage_id
				LEFT JOIN bms.calibration_event reference_event ON reference_event.id=reference_stage.event_id
				LEFT JOIN LATERAL (
				    SELECT a.actor_account_id,a.actor_name_at_action FROM bms.calibration_action c
				    JOIN bms.audit_action a ON a.id=c.action_id
				    WHERE c.event_id=e.id AND c.scope_kind='EVENT' AND a.command_code='CREATE_EVENT'
				    ORDER BY c.event_action_order LIMIT 1
				) created ON true
				LEFT JOIN LATERAL (
				    SELECT a.recorded_at,a.actor_account_id,a.actor_name_at_action FROM bms.calibration_action c
				    JOIN bms.audit_action a ON a.id=c.action_id
				    WHERE c.event_id=e.id AND c.effect_kind='BASELINE_APPROVAL'
				    ORDER BY c.event_action_order DESC LIMIT 1
				) approved ON true WHERE e.id=?
				""")) {
			query.setLong(1, id);
			try (var row = query.executeQuery()) {
				if (!row.next()) throw new IllegalArgumentException("Calibration event was not found");
				var type = CalibrationEventType.valueOf(row.getString("event_type"));
				var state = EventStatus.valueOf(row.getString("status"));
				var method = row.getString("discharge_method");
				var endpoint = row.getString("endpoint_mode");
				var referenceEvent = row.getObject("reference_event_id", Long.class);
				var config = new CalibrationEventConfiguration(type, row.getString("string_key_at_create"),
						row.getInt("cell_count"), row.getDouble("rated_capacity_ah"), row.getDouble("capacity_reference_ah"),
						number(row, row.findColumn("reference_baseline_ah")), row.getDouble("cutoff_cell_v"),
						row.getDouble("float_cell_v"), row.getDouble("boost_cell_v"),
						DischargeCurrentDirection.parse(row.getString("current_direction")), row.getLong("mapping_version"),
						row.getDouble("float_temp_coefficient_mv"), row.getDouble("boost_temp_coefficient_mv"),
						row.getDouble("deadband_a"), row.getInt("sample_interval_s"), row.getInt("freshness_s"),
						method == null ? null : DischargeMethod.valueOf(method),
						endpoint == null ? null : DischargeEndpointMode.valueOf(endpoint),
						number(row, row.findColumn("target_dod_pct")), row.getDouble("initial_float_limit_a"),
						row.getDouble("periodic_float_limit_a"), row.getDouble("float_overcurrent_reference_a"),
						row.getString("voltage_floor_policy"), row.getInt("float_stable_minutes"),
						row.getDouble("float_tolerance_string_v"), row.getDouble("float_current_min_a"),
						row.getDouble("float_current_max_a"), row.getDouble("charge_current_limit_a"),
						row.getDouble("safety_floor_cell_v"), number(row, row.findColumn("float_tolerance_per_cell_v")),
						number(row, row.findColumn("boost_tolerance_per_cell_v")));
				var summary = new EventSummary(id, row.getObject("string_id", UUID.class), type, state, row.getObject("current_step_id", Long.class),
						row.getLong("event_version"), row.getLong("measurement_revision"),
						row.getObject("actor_account_id", UUID.class), row.getString("actor_name_at_action"),
						row.getTimestamp("created_at").toInstant(), instant(row.getTimestamp("closed_at")),
						instant(row.getTimestamp("approved_at")), row.getObject("approved_id", UUID.class),
						row.getString("approved_name"));
				var blockers = List.<String>of();
				if (state == EventStatus.DRAFT) {
					var version = currentStringVersion(connection, summary.stringId(), true);
					if (version == null) {
						blockers = List.of("STRING_CONFIGURATION_UNAVAILABLE");
					} else {
						try {
							config = applyStringVersion(config, version);
						} catch (IllegalArgumentException invalid) {
							blockers = List.of("STRING_CONFIGURATION_INVALID");
						}
						if (referenceEvent != null && version.cells() != row.getInt("reference_cell_count")) {
							blockers = List.of("REFERENCE_BASELINE_CELL_COUNT_MISMATCH");
						}
					}
				}
				var stages = new ArrayList<Stage>();
				var processes = new ArrayList<Process>();
				readR3Steps(connection, id, config, stages, processes);
				var missing = r3MissingEvidence(type, stages);
				try (var evidence = connection.prepareStatement("""
						SELECT d.manual_evidence_type FROM bms.calibration_detail d
						JOIN bms.calibration_run run ON run.id=d.run_id
						JOIN bms.calibration_step step ON step.current_run_id=run.id
						WHERE step.event_id=? AND d.kind='MANUAL' AND d.manual_status IN ('PASS','RECORDED')
						""")) {
					evidence.setLong(1, id);
					try (var accepted = evidence.executeQuery()) {
						while (accepted.next()) missing.remove(accepted.getString(1));
					}
				}
				var curve = state == EventStatus.COMPLETED && type == CalibrationEventType.INITIAL_BASELINE
						? loadR3ReferenceCurve(connection, id, null, null) : null;
				return new EventDetail(summary, config, referenceEvent, blockers, missing, stages, processes, curve, List.of());
			}
		}
	}

	private static void readR3Steps(Connection connection, long eventId, CalibrationEventConfiguration config,
			List<Stage> stages, List<Process> processes) throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT s.id,s.step_kind,s.step_order,s.step_type,s.parent_stage_id,r.attempt_number,r.state,
				    r.result,r.started_at,r.finished_at,parent.step_type,ARRAY(
				        SELECT DISTINCT d.manual_evidence_type FROM bms.calibration_detail d
				        WHERE d.run_id=r.id AND d.kind='MANUAL' AND d.manual_status IN ('PASS','RECORDED')
				        ORDER BY d.manual_evidence_type), (
				        SELECT count(DISTINCT child.step_type) FROM bms.calibration_step child
				        JOIN bms.calibration_run cr ON cr.id=child.current_run_id AND cr.parent_stage_run_id=r.id
				        JOIN bms.measurement_use u ON u.run_id=cr.id AND u.purpose='CALIBRATION' AND u.quality='VALID'
				        JOIN bms.measurement_reason reason ON reason.use_id=u.id AND reason.reason_code='FINAL_SNAPSHOT'
				        WHERE child.parent_stage_id=s.id AND cr.state='COMPLETED' AND child.step_type IN
				            ('BOOST_CHARGE_TO_VBOOST','FLOAT_SETTLEMENT_TO_VFLOAT','RECOVERY_CHARGE_TO_VBOOST','RECOVERY_FLOAT_STABILIZATION','VOC_BASELINE_CAPTURE')), EXISTS (
				        SELECT 1 FROM bms.calibration_run dr
				        JOIN bms.calibration_step ds ON ds.id=dr.step_id AND ds.current_run_id=dr.id
				        WHERE dr.parent_stage_run_id=r.id AND dr.state='COMPLETED'
				            AND ds.step_type='CONTROLLED_DISCHARGE' AND dr.report_selected_sample_id IS NOT NULL), r.id,
				    rt.recommendation,rt.endpoint_sample_id,rt.quality, EXISTS (
				        SELECT 1 FROM bms.calibration_run child
				        JOIN bms.calibration_runtime discharge ON discharge.run_id=child.id
				        WHERE child.parent_stage_run_id=r.id AND discharge.safety_confirmed_action_id IS NOT NULL),
				    r.demo_time_scale_factor,r.policy_float_min_a,r.policy_float_max_a,r.policy_voc_deadband_a,r.policy_epoch,
				    COALESCE(r.policy_safety_floor_cell_v,s.policy_safety_floor_cell_v),
				    COALESCE(r.policy_max_wrong_direction_samples,s.policy_max_wrong_direction_samples),
				    voc.use_id,voc.battery_voltage_v
				FROM bms.calibration_step s
				LEFT JOIN bms.calibration_step parent ON parent.id=s.parent_stage_id
				LEFT JOIN bms.calibration_run r ON r.id=s.current_run_id
				LEFT JOIN bms.calibration_runtime rt ON rt.run_id=r.id
				LEFT JOIN LATERAL (
				    SELECT u.id AS use_id,m.battery_voltage_v
				    FROM bms.measurement_use u JOIN bms.measurement m ON m.id=u.measurement_id
				    JOIN bms.measurement_reason reason ON reason.use_id=u.id AND reason.reason_code='FINAL_SNAPSHOT'
				    WHERE s.step_type IN ('VOC_BASELINE_CAPTURE','RECOVERY_FLOAT_STABILIZATION')
					        AND r.state='COMPLETED' AND u.run_id=r.id
				        AND u.purpose='CALIBRATION' AND u.quality='VALID'
				    ORDER BY u.measurement_revision DESC,u.id DESC LIMIT 1
				) voc ON true
				WHERE s.event_id=? OR parent.event_id=?
				ORDER BY COALESCE(parent.step_order,s.step_order),s.parent_stage_id NULLS FIRST,s.step_order
				""")) {
			query.setLong(1, eventId);
			query.setLong(2, eventId);
			try (var rows = query.executeQuery()) {
				while (rows.next()) {
					var id = rows.getLong(1);
					var type = rows.getString(4);
					var state = rows.getString(7);
					var start = instant(rows.getTimestamp(9));
					var finish = instant(rows.getTimestamp(10));
					if ("STAGE".equals(rows.getString(2))) {
						var properties = new JsonObject();
						properties.addProperty("attemptNumber", rows.getInt(6));
						if (rows.getObject(20) != null) {
							properties.addProperty(CalibrationDemoTimeScale.STAGE_PROPERTY, rows.getInt(20));
						}
						if (CalibrationStageType.INITIAL_CHARGE.name().equals(type) && rows.getInt(13) == 2
								|| Set.of("RECHARGE", "POST_RECHARGE_FLOAT", "BASELINE_CAPTURE").contains(type)
										&& rows.getInt(13) == 1
								|| CalibrationStageType.DISCHARGE.name().equals(type) && rows.getBoolean(14)) {
							properties.addProperty("recommendation", "READY_TO_COMPLETE");
						}
						if (CalibrationStageType.MONTHLY_INSPECTION.name().equals(type) && rows.getObject(15) != null) {
							readR3MonthlyAssessment(connection, rows.getLong(15), properties,
									config.snapshotFreshnessSeconds(), "ACTIVE".equals(state));
						}
						var accepted = rows.getArray(12);
						try {
							var types = (Object[]) accepted.getArray();
							properties.add("manualEvidenceTypes", GSON.toJsonTree(types));
							properties.addProperty("manualEvidenceRecorded", types.length != 0);
						} finally {
							accepted.free();
						}
						stages.add(new Stage(id, eventId, rows.getInt(3), CalibrationStageType.valueOf(type),
								state == null ? StageState.NOT_STARTED : StageState.valueOf(state),
								properties, rows.getString(8), rows.getBoolean(19) ? "SAFETY_FLOOR_REACHED" : null, null, start, finish, null,
								null, null, null, null, List.of()));
					} else {
						var definition = CalibrationProcessDefinition.processes(config.eventType(),
								CalibrationStageType.valueOf(rows.getString(11))).get(rows.getInt(3));
						var settings = initialProcessProperties(type, config);
						if (rows.getObject(21) != null) settings.addProperty("floatCurrentMinA", rows.getDouble(21));
						if (rows.getObject(22) != null) settings.addProperty("floatCurrentMaxA", rows.getDouble(22));
						if (rows.getObject(23) != null) settings.addProperty("vocCurrentDeadbandA", rows.getDouble(23));
						if (rows.getObject(24) != null) settings.addProperty("policyRevision", rows.getLong(24));
						if (rows.getObject(25) != null) settings.addProperty("safetyFloorVoltagePerCell", rows.getDouble(25));
						if (rows.getObject(26) != null) settings.addProperty(DischargeStageMonitor.MAX_WRONG_CURRENT_DIRECTION_SAMPLES_PROPERTY,
								rows.getInt(26));
						JsonObject runtime = null;
						JsonObject dischargeRuntime = null;
						var run = rows.getObject(15, Long.class);
						if ("CONTROLLED_DISCHARGE".equals(type) && run != null) {
							var checkpoint = R3DischargeCheckpoint.load(connection, run, config.capacityReferenceAh());
							if (checkpoint != null) {
								runtime = new JsonObject();
								runtime.add("checkpoint", GSON.toJsonTree(checkpoint));
								runtime.addProperty("recommendation", rows.getString(16));
								runtime.addProperty("endpointSampleId", rows.getObject(17, Long.class));
								dischargeRuntime = r3DischargeResult(checkpoint, config.cellCount());
								dischargeRuntime.addProperty("canConfirmDischargeStopped",
										checkpoint.effectiveSafetyState() == DischargeStageMonitor.SafetyState.LATCHED
										&& "VALID".equals(rows.getString(18))
										&& checkpoint.lastCurrentMeasuredAt() > System.currentTimeMillis()
												- config.snapshotFreshnessSeconds() * 1000L
										&& Math.abs(checkpoint.lastDomainCurrentA()) <= config.currentDeadbandA());
							}
						}
						if (rows.getObject(27) != null) {
							runtime = new JsonObject();
							var finalSnapshot = new JsonObject();
							finalSnapshot.addProperty("calibrationSampleId", rows.getLong(27));
							finalSnapshot.addProperty("stringVoltageV", number(rows, 28));
							runtime.add("latestMeasurement", finalSnapshot);
						}
						processes.add(new Process(id, eventId, rows.getLong(5), rows.getInt(3), type,
								rows.getInt(6), state == null ? ProcessState.NOT_STARTED : ProcessState.valueOf(state),
								definition.samplingPolicy().name(), settings, runtime, dischargeRuntime, settings, start, finish));
					}
				}
			}
		}
	}

	private static void readR3MonthlyAssessment(Connection connection, long runId, JsonObject properties,
			int freshnessSeconds, boolean active) throws SQLException {
		try (var q = connection.prepareStatement("""
				SELECT evaluated_sequence,inspection_string_voltage_v,inspection_midpoint_voltage_v,
				    inspection_float_current_a,inspection_float_current_pass,inspection_ambient_temp_c,
				    inspection_ambient_temp_pass,comparison_previous_float_current_a,comparison_previous_measured_at,
				    comparison_relative_deviation_pct,comparison_comparison_result,recommendation,evaluated_captured_at
				FROM bms.calibration_runtime WHERE run_id=?
				""")) {
			q.setLong(1, runId);
			try (var row = q.executeQuery()) {
				if (!row.next()) return;
				properties.addProperty("snapshotSequence", row.getLong(1));
				var stringVoltage = number(row, 2);
				properties.addProperty("stringVoltageV", stringVoltage);
				properties.addProperty("midpointVoltageV", number(row, 3));
				properties.addProperty("floatCurrentA", number(row, 4));
				properties.addProperty("floatCurrentPass", row.getObject(5, Boolean.class));
				properties.addProperty("ambientTemperatureC", number(row, 6));
				properties.addProperty("ambientTemperaturePass", row.getObject(7, Boolean.class));
				properties.addProperty("previousMonthlyFloatCurrentA", number(row, 8));
				var prior = row.getTimestamp(9);
				if (prior != null) properties.addProperty("previousMonthlyMeasuredAt", prior.getTime());
				properties.addProperty("relativeDeviationPercent", number(row, 10));
				properties.addProperty("comparisonResult", row.getString(11));
				var captured = row.getTimestamp(13).toInstant();
				properties.addProperty("recommendation", stringVoltage == null
						|| active && captured.plusSeconds(freshnessSeconds).isBefore(Instant.now())
						? "BLOCKED" : row.getString(12));
			}
		}
	}

	private static JsonObject r3DischargeResult(DischargeStageMonitor.Checkpoint checkpoint, int cellCount) {
		var result = new JsonObject();
		result.addProperty("lastDeltaAh", checkpoint.lastDeltaAh());
		result.addProperty("rawUsedAh", checkpoint.rawUsedAh());
		result.addProperty("officialUsedAh",
				checkpoint.frozenUsedAh() == null ? checkpoint.rawUsedAh() : checkpoint.frozenUsedAh());
		result.addProperty("nextDodMilestonePercent", checkpoint.lastDodMilestonePercent() + 5);
		result.add("perCellState", GSON.toJsonTree(checkpoint.perCellState()));
		var capacities = checkpoint.perCellState().values().stream()
				.filter(cell -> Boolean.TRUE.equals(cell.cutoffReached()))
				.map(DischargeStageMonitor.PerCellState::cellUsableCapacityAh).filter(Objects::nonNull).toList();
		result.addProperty("crossedCellCount", capacities.size());
		result.addProperty("configuredCellCount", cellCount);
		result.addProperty("stringSafeUsableCapacityAh", capacities.stream().min(Double::compareTo).orElse(null));
		result.addProperty("allCellsEndpointAh", capacities.size() == cellCount
				? capacities.stream().max(Double::compareTo).orElse(null) : null);
		result.addProperty("safetyState", checkpoint.effectiveSafetyState().name());
		result.addProperty("frozenUsedAh", checkpoint.frozenUsedAh());
		result.add("safetyTriggerCells", GSON.toJsonTree(checkpoint.safetyTriggers()));
		result.addProperty("canConfirmDischargeStopped", false);
		return result;
	}

	private static EventDetail startR3(Connection connection, long eventId, long expectedVersion,
			AuthenticatedPrincipal actor) throws SQLException {
		try (var lock = connection.prepareStatement("""
				SELECT s.id FROM bms.battery_string s JOIN bms.calibration_event e ON e.string_id=s.id
				WHERE e.id=? FOR UPDATE OF s
				""")) {
			lock.setLong(1, eventId);
			try (var row = lock.executeQuery()) {
				if (!row.next()) throw new IllegalArgumentException("Calibration event was not found");
			}
		}
		var draft = readR3Detail(connection, eventId);
		CalibrationCommandValidator.requireVersion(draft, expectedVersion);
		if (draft.event().status() != EventStatus.DRAFT || !draft.stages().isEmpty()) {
			throw new IllegalArgumentException("Only an unstarted calibration draft can be started");
		}
		var version = currentStringVersion(connection, draft.event().stringId(), true);
		if (version == null) throw new IllegalArgumentException("The draft string is no longer configured.");
		var config = applyStringVersion(draft.configuration(), version);
		if (draft.blockers().contains("REFERENCE_BASELINE_CELL_COUNT_MISMATCH")) {
			throw new IllegalArgumentException("Current string cell count differs from the frozen capacity baseline");
		}
		var stages = CalibrationProcessDefinition.r3Stages(config.eventType());
		long firstStep = 0;
		for (int order = 0; order < stages.size(); order++) {
			var type = stages.get(order);
			var step = insertR3Step(connection, eventId, null, order, type.name());
			if (order == 0) firstStep = step;
			var processes = CalibrationProcessDefinition.processes(config.eventType(), type);
			for (int index = 0; index < processes.size(); index++) {
				insertR3Step(connection, null, step, index, processes.get(index).type());
			}
		}
		long run;
		try (var insert = connection.prepareStatement("""
				INSERT INTO bms.calibration_run (step_id,attempt_number,state,execution_epoch,started_at,included_in_report)
				VALUES (?,1,'ACTIVE',1,now(),false) RETURNING id
				""")) {
			insert.setLong(1, firstStep);
			try (var row = insert.executeQuery()) {
				row.next();
				run = row.getLong(1);
			}
		}
		try (var update = connection.prepareStatement("UPDATE bms.calibration_step SET current_run_id=? WHERE id=?")) {
			update.setLong(1, run);
			update.setLong(2, firstStep);
			update.executeUpdate();
		}
		try (var update = connection.prepareStatement("""
				UPDATE bms.calibration_event SET status='ACTIVE',event_version=event_version+1,current_stage_run_id=?,
				    cell_count=?,rated_capacity_ah=?,capacity_reference_ah=?,cutoff_cell_v=?,float_cell_v=?,boost_cell_v=?,
				    float_tolerance_per_cell_v=?,boost_tolerance_per_cell_v=?
				WHERE id=? AND status='DRAFT' AND event_version=?
				""")) {
			update.setLong(1, run);
			update.setInt(2, config.cellCount());
			update.setDouble(3, config.ratedCapacityAh());
			update.setDouble(4, config.capacityReferenceAh());
			update.setDouble(5, config.cutoffVoltagePerCell());
			update.setDouble(6, config.floatVoltagePerCell());
			update.setDouble(7, config.boostVoltagePerCell());
			update.setObject(8, config.floatVoltageTolerancePerCellV());
			update.setObject(9, config.boostVoltageTolerancePerCellV());
			update.setLong(10, eventId);
			update.setLong(11, expectedVersion);
			if (update.executeUpdate() != 1) throw new SQLException("Calibration draft changed concurrently", "40001");
		}
		try (var audit = connection.prepareStatement("""
				WITH action AS (
				    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
				        actor_role_at_action,command_code,outcome)
				    SELECT now(),'ACCOUNT',id,display_name,bms_role,'START_EVENT','SUCCESS'
				    FROM bms.account WHERE id=? AND enabled RETURNING id
				)
				INSERT INTO bms.calibration_action (action_id,event_id,step_id,run_id,event_action_order,
				    resulting_event_version,event_state_before,event_state_after,scope_order,scope_kind,effect_kind)
				SELECT id,?,?,?,?,?,'DRAFT','ACTIVE',0,'EVENT','LIFECYCLE' FROM action
				""")) {
			audit.setObject(1, actor.id());
			audit.setLong(2, eventId);
			audit.setLong(3, firstStep);
			audit.setLong(4, run);
			audit.setInt(5, 1);
			audit.setLong(6, expectedVersion + 1);
			if (audit.executeUpdate() != 1) throw new SQLException("Unable to record R3 start actor");
		}
		return readR3Detail(connection, eventId);
	}

	private static long insertR3Step(Connection connection, Long eventId, Long parent, int order, String type)
			throws SQLException {
		try (var insert = connection.prepareStatement("""
				INSERT INTO bms.calibration_step (step_kind,event_id,parent_stage_id,step_type,step_order)
				VALUES (?,?,?,?,?) RETURNING id
				""")) {
			insert.setString(1, parent == null ? "STAGE" : "PROCESS");
			insert.setObject(2, eventId);
			insert.setObject(3, parent);
			insert.setString(4, type);
			insert.setInt(5, order);
			try (var row = insert.executeQuery()) {
				row.next();
				return row.getLong(1);
			}
		}
	}

	public EventDetail get(long eventId) throws SQLException {
		try (var connection = this.database.getConnection()) {
			return this.database.usesR3Schema() ? readR3Detail(connection, eventId) : loadDetail(connection, eventId, false);
		}
	}

	static EventHistory historyR3(Connection connection, long eventId) throws SQLException {
		var detail = readR3Detail(connection, eventId);
		var transitions = new ArrayList<Transition>();
		var evidence = new ArrayList<ManualEvidence>();
		try (var q = connection.prepareStatement("""
				SELECT a.id,COALESCE(p.parent_stage_id,c.step_id,0),
				    COALESCE(c.run_state_before,c.event_state_before),COALESCE(c.run_state_after,c.event_state_after),
				    a.command_code,a.reason,a.actor_account_id,a.actor_name_at_action,c.resulting_event_version,
				    c.event_action_order,a.recorded_at,d.id,d.manual_evidence_type,d.manual_status,d.manual_numeric_value,
				    d.manual_text_value,d.manual_unit,d.manual_instrument_id,d.manual_instrument_resolution,
				    d.manual_instrument_accuracy,d.manual_calibration_reference,d.manual_note,d.manual_external_reference,
				    d.measurement_use_id,c.safety_state_after,
				    saved.id,p.step_type,c.run_result_after,m.measured_at,m.battery_voltage_v,m.domain_current_a,
				    m.ambient_temperature_c,m.max_cell_temperature_c,saved.quality,saved.used_policy_boost_target_v,
				    saved.used_policy_float_target_v,saved.used_policy_float_tolerance_string_v,
				    saved.used_policy_float_min_a,saved.used_policy_float_max_a
				FROM bms.calibration_action c JOIN bms.audit_action a ON a.id=c.action_id
				LEFT JOIN bms.calibration_step p ON p.id=c.step_id
				LEFT JOIN bms.calibration_detail d ON d.action_id=a.id AND d.kind='MANUAL'
				LEFT JOIN bms.calibration_detail measurement_detail ON measurement_detail.action_id=a.id
				    AND measurement_detail.kind='ACTION_MEASUREMENT'
				    AND measurement_detail.measurement_purpose='FINAL_SNAPSHOT'
				    AND a.command_code='COMPLETE_PROCESS' AND a.reason='OPERATOR_CONFIRMED'
				LEFT JOIN bms.measurement_use saved ON saved.id=measurement_detail.measurement_use_id
				LEFT JOIN bms.measurement m ON m.id=saved.measurement_id
				WHERE c.event_id=? ORDER BY c.event_action_order,c.scope_order
				""")) {
			q.setLong(1, eventId);
			try (var rows = q.executeQuery()) {
				while (rows.next()) {
					var actor = rows.getObject(7, UUID.class);
					var at = rows.getTimestamp(11).toInstant();
					var stage = rows.getLong(2);
					if (rows.getObject(12) != null) {
						evidence.add(new ManualEvidence(rows.getLong(12), eventId, stage, rows.getString(13),
								rows.getString(14), number(rows, 15), rows.getString(16), rows.getString(17),
								rows.getString(18), number(rows, 19), number(rows, 20), rows.getString(21),
								actor, rows.getString(8), rows.getString(22), rows.getString(23),
								rows.getObject(24, Long.class), at));
					}
					var transitionData = new JsonObject();
					var safetyState = rows.getString(25);
					if (safetyState != null) transitionData.addProperty("safetyState", safetyState);
					if (rows.getObject(26) != null) {
						transitionData.addProperty("calibrationSampleId", rows.getLong(26));
						transitionData.addProperty("processType", rows.getString(27));
						transitionData.addProperty("assessment", rows.getString(28));
						transitionData.addProperty("measuredAt", rows.getTimestamp(29).toInstant().toString());
						transitionData.addProperty("stringVoltageV", number(rows, 30));
						transitionData.addProperty("currentA", number(rows, 31));
						transitionData.addProperty("ambientTemperatureC", number(rows, 32));
						transitionData.addProperty("quality", rows.getString(34));
						// Earlier completions did not persist temperature-compensated limits.
						if (rows.getString(28) != null) {
							transitionData.add("criteria", R3_REPORT_GSON.toJsonTree(manualCompletionCriteria(
									rows.getString(27), detail.configuration(), number(rows, 30), number(rows, 31),
									number(rows, 32), number(rows, 33), number(rows, 35), number(rows, 36),
									number(rows, 37), number(rows, 38), number(rows, 39))));
						}
					}
					transitions.add(new Transition(rows.getLong(1), eventId, stage, rows.getString(3),
							rows.getString(4), rows.getString(5), rows.getString(6), actor, rows.getString(8),
							transitionData, rows.getLong(9), rows.getInt(10), at));
				}
			}
		}
		Report report = null;
		boolean monthly = detail.event().eventType() == CalibrationEventType.MONTHLY_INSPECTION
				&& detail.event().status() == EventStatus.COMPLETED;
		if (detail.event().baselineApprovedAt() != null || monthly) {
			var data = new JsonObject();
			data.addProperty("reportSchemaVersion", 2);
			data.addProperty("calibrationEventId", eventId);
			data.addProperty("eventType", detail.event().eventType().name());
			data.addProperty("finalStatus", detail.event().status().name());
			data.addProperty("resultingEventVersion", detail.event().eventVersion());
			data.add("configuration", R3_REPORT_GSON.toJsonTree(detail.configuration()));
			data.add("stages", R3_REPORT_GSON.toJsonTree(detail.stages()));
			var samples = samplesR3(connection, eventId);
			if (!monthly) {
				var endpoint = approvedR3DischargeSample(connection, eventId, samples);
				data.add("dischargeResult", R3_REPORT_GSON.toJsonTree(endpoint));
				if (detail.event().eventType() == CalibrationEventType.SIX_MONTH_INSPECTION) {
					var estimate = R3PartialDischargeCapacity.read(connection, eventId,
							detail.configuration().cellCount(), endpoint);
					data.add("remainingCapacityEstimate", R3_REPORT_GSON.toJsonTree(estimate));
				}
			}
			data.add("samples", R3_REPORT_GSON.toJsonTree(samples));
			report = new Report(2, data, monthly ? detail.event().closedAt() : detail.event().baselineApprovedAt(),
					monthly ? transitions.getLast().actorId() : detail.event().baselineApprovedBy(), null);
		}
		return new EventHistory(transitions, evidence, report);
	}

	private static Sample approvedR3DischargeSample(Connection connection, long eventId, List<Sample> samples)
			throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT r.report_selected_sample_id FROM bms.calibration_action a
				JOIN bms.calibration_run r ON r.id=a.run_id
				WHERE a.event_id=? AND a.effect_kind='BASELINE_APPROVAL'
				ORDER BY a.event_action_order DESC LIMIT 1
				""")) {
			query.setLong(1, eventId);
			try (var row = query.executeQuery()) {
				if (!row.next()) throw new SQLException("Approved discharge run was not found");
				long sampleId = row.getLong(1);
				return samples.stream().filter(sample -> sample.id() == sampleId).findFirst()
						.orElseThrow(() -> new SQLException("Approved discharge sample was not found"));
			}
		}
	}

	public EventHistory history(long eventId) throws SQLException {
		try (var connection = this.database.getConnection()) {
			// Also provides a consistent not-found contract for empty history.
			if (this.database.usesR3Schema()) {
				connection.setReadOnly(true);
				connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
				connection.setAutoCommit(false);
				var result = historyR3(connection, eventId);
				connection.commit();
				return result;
			}
			loadDetail(connection, eventId, false);
			var transitions = new ArrayList<Transition>();
			try (var query = connection.prepareStatement("""
				SELECT id,calibration_event_id,calibration_stage_id,from_state,to_state,action,reason,actor_id,
					actor_name,bms.calibration_transition_evidence(id),resulting_event_version,transition_order,occurred_at
				FROM bms.calibration_transition WHERE calibration_event_id=?
				ORDER BY resulting_event_version,transition_order,id
				""")) {
				query.setLong(1, eventId);
				try (var result = query.executeQuery()) {
					while (result.next()) transitions.add(new Transition(result.getLong(1), result.getLong(2),
							result.getLong(3), result.getString(4), result.getString(5), result.getString(6),
							result.getString(7), result.getObject(8, UUID.class), result.getString(9),
							parse(result.getString(10)), result.getLong(11), result.getInt(12),
							instant(result.getTimestamp(13))));
				}
			}
			var evidence = new ArrayList<ManualEvidence>();
			try (var query = connection.prepareStatement("""
				SELECT id,calibration_event_id,calibration_stage_id,evidence_type,status,numeric_value,text_value,unit,
					instrument_id,instrument_resolution,instrument_accuracy,calibration_reference,actor_id,actor_name,
						note,external_reference,calibration_sample_id,recorded_at
				FROM bms.calibration_manual_evidence WHERE calibration_event_id=? ORDER BY recorded_at,id
				""")) {
				query.setLong(1, eventId);
				try (var result = query.executeQuery()) {
					while (result.next()) evidence.add(new ManualEvidence(result.getLong(1), result.getLong(2),
							result.getLong(3), result.getString(4), result.getString(5), number(result, 6),
							result.getString(7), result.getString(8), result.getString(9), number(result, 10),
							number(result, 11), result.getString(12), result.getObject(13, UUID.class),
								result.getString(14), result.getString(15), result.getString(16),
								result.getObject(17, Long.class), instant(result.getTimestamp(18))));
				}
			}
			Report report = null;
			try (var query = connection.prepareStatement("""
				SELECT report_schema_version,bms.calibration_report_json(calibration_event_id),generated_at,generated_by,NULL::text
				FROM bms.calibration_report WHERE calibration_event_id=?
				""")) {
				query.setLong(1, eventId);
				try (var result = query.executeQuery()) {
					if (result.next()) report = new Report(result.getInt(1), parse(result.getString(2)),
							instant(result.getTimestamp(3)), result.getObject(4, UUID.class), result.getString(5));
				}
			}
			return new EventHistory(transitions, evidence, report);
		}
	}

	static List<Sample> samplesR3(Connection connection, long eventId) throws SQLException {
		var result = new ArrayList<Sample>();
		try (var q = connection.prepareStatement("""
				SELECT u.id,u.measurement_id,COALESCE(s.parent_stage_id,s.id),s.parent_stage_id,s.id,r.attempt_number,
				    u.quality,u.raw_used_ah,u.used_policy_float_target_v,u.used_policy_boost_target_v,u.selected_at,
				    reason.reason_code,rt.endpoint_representative_temp_c,rt.endpoint_kc_factor,rt.endpoint_corrected_ah,
				    e.capacity_reference_ah
				FROM bms.measurement_use u JOIN bms.measurement m ON m.id=u.measurement_id
				JOIN bms.calibration_run r ON r.id=u.run_id JOIN bms.calibration_step s ON s.id=r.step_id
				LEFT JOIN bms.calibration_step parent ON parent.id=s.parent_stage_id
				JOIN bms.calibration_event e ON e.id=COALESCE(s.event_id,parent.event_id)
				LEFT JOIN bms.calibration_runtime rt ON rt.endpoint_sample_id=u.id
				LEFT JOIN LATERAL (
				    SELECT reason_code FROM bms.measurement_reason WHERE use_id=u.id
				    ORDER BY CASE reason_code WHEN 'CUTOFF' THEN 0 WHEN 'TARGET_DOD' THEN 1
				        WHEN 'FINAL_SNAPSHOT' THEN 2 WHEN 'DOD_MILESTONE_5_PERCENT' THEN 3 ELSE 4 END, ordinal LIMIT 1
				) reason ON true WHERE u.purpose='CALIBRATION' AND e.id=? ORDER BY m.measured_at,u.id
				""")) {
			q.setLong(1, eventId);
			try (var rows = q.executeQuery()) {
				while (rows.next()) {
					var sample = io.openems.edge.bms.service.measurement.implement.persistence.MeasurementSampleStore
							.loadR3(connection, rows.getLong(2));
					var ctx = sample.context();
					var v = sample.values();
					var cells = sample.cells().stream().map(cell -> new CellSample(cell.cellIndex(), cell.voltageV(),
							cell.temperatureC(), cell.resistanceUohm() == null ? null : cell.resistanceUohm().intValue(),
							cell.socPct(), cell.socMethod(), cell.sohPct(), cell.sohMethod(), cell.qualityCode(),
							cell.availabilityWarning())).toList();
					var ah = number(rows, 8);
					result.add(new Sample(rows.getLong(1), eventId, rows.getLong(3),
							rows.getObject(4) == null ? null : rows.getLong(5), rows.getInt(6),
							sample.source().generation(), sample.source().sequence(), sample.source().measuredAt(),
							rows.getString(12), rows.getString(7), null, ctx.rawCurrentA(), ctx.domainCurrentA(),
							ctx.currentDirection(), ctx.mappingVersion(),
							ctx.currentMeasuredAt() == null ? null : Instant.ofEpochMilli(ctx.currentMeasuredAt()),
							ctx.currentQuality(), v.batteryVoltageV(), v.midpointVoltageV(), v.averageCellVoltageV(),
							v.ambientTemperatureC(), v.averageCellTemperatureC(), null, null, ah, number(rows, 13),
							number(rows, 14), number(rows, 15), v.batterySocPct(), ctx.socMethod(),
							ah == null ? null : ah / rows.getDouble(16) * 100, number(rows, 9), number(rows, 10),
							rows.getTimestamp(11).toInstant(), cells, StringConfigVersionStore.settingsUsed(
									connection, sample.stringId(), ctx.configVersionId())));
				}
			}
		}
		return List.copyOf(result);
	}

	public List<Sample> samples(long eventId) throws SQLException {
		try (var connection = this.database.getConnection()) {
			if (this.database.usesR3Schema()) {
				connection.setReadOnly(true);
				connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
				connection.setAutoCommit(false);
				var result = samplesR3(connection, eventId);
				connection.commit();
				return result;
			}
			loadDetail(connection, eventId, false);
			var samples = new ArrayList<Sample>();
			var configByVersion = new HashMap<Long, Map<String, Object>>();
			try (var query = connection.prepareStatement("""
					SELECT id,calibration_event_id,calibration_stage_id,calibration_process_id,process_attempt_number,snapshot_generation,snapshot_sequence,measurement_time,
					persistence_reason,quality,blocker_reason,raw_current_a,domain_current_a,current_direction,mapping_version,
					current_measured_at,current_quality,string_voltage_v,midpoint_voltage_v,average_voltage_v,ambient_temperature_c,
					average_cell_temperature_c,delta_seconds,delta_ah,raw_used_ah,representative_discharge_temperature_c,
					temperature_factor_kc,corrected_used_ah,
					soc_pct,soc_method,dod_pct,float_target_voltage_v,boost_target_voltage_v,created_at,string_id,
					(SELECT m.config_version_id FROM bms.measurement_sample m WHERE m.id=e.measurement_sample_id)
				FROM bms.calibration_evidence_sample e WHERE calibration_event_id=? ORDER BY measurement_time,id
				""")) {
				query.setLong(1, eventId);
				try (var result = query.executeQuery()) {
					while (result.next()) {
						long sampleId = result.getLong(1);
						var versionId = result.getObject(36, Long.class);
						if (versionId != null && !configByVersion.containsKey(versionId)) {
							configByVersion.put(versionId, StringConfigVersionStore.settingsUsed(
									connection, result.getObject(35, UUID.class), versionId));
						}
						var usedConfig = versionId == null ? Map.<String, Object>of() : configByVersion.get(versionId);
							samples.add(new Sample(sampleId, result.getLong(2), result.getLong(3),
									result.getObject(4, Long.class), result.getObject(5, Integer.class), result.getObject(6, UUID.class),
									result.getLong(7), instant(result.getTimestamp(8)), result.getString(9), result.getString(10),
									result.getString(11), number(result, 12), number(result, 13), result.getString(14),
									result.getObject(15, Long.class), instant(result.getTimestamp(16)), result.getString(17), number(result, 18),
									number(result, 19), number(result, 20), number(result, 21), number(result, 22),
									number(result, 23), number(result, 24), number(result, 25), number(result, 26),
									number(result, 27), number(result, 28), number(result, 29), result.getString(30),
									number(result, 31), number(result, 32), number(result, 33), instant(result.getTimestamp(34)),
								cells(connection, sampleId), usedConfig));
					}
				}
			}
			return List.copyOf(samples);
		}
	}

	@Deprecated
	public CurvePointPage curvePoints(long eventId,Long retiredVersionId,Integer cellIndex,int offset,int limit)throws SQLException{
		if(retiredVersionId!=null)throw new IllegalArgumentException("Use calibrationProcessId and processAttemptNumber");
		return curvePoints(eventId,null,null,cellIndex,offset,limit);
	}

	public CurvePointPage curvePoints(long eventId, Long processId,Integer attempt, Integer cellIndex, int offset, int limit)
			throws SQLException {
		if (offset < 0) throw new IllegalArgumentException("offset must be at least zero");
		if (limit < 1 || limit > 2_000) throw new IllegalArgumentException("limit must be between 1 and 2000");
		if (cellIndex != null && cellIndex < 1) throw new IllegalArgumentException("cellIndex must be positive");
		try (var connection = this.database.getConnection()) {
			if (this.database.usesR3Schema()) {
				return r3CurvePoints(connection, eventId, processId, attempt, cellIndex, offset, limit);
			}
			loadDetail(connection, eventId, false);
			var curve = loadReferenceCurve(connection, eventId, processId,attempt);
			if (curve == null) throw new IllegalArgumentException("Published reference curve was not found");
			long total;
			try (var count = connection.prepareStatement("""
				SELECT count(*) FROM bms.calibration_discharge_curve_point
				WHERE process_id=? AND attempt_number=? AND (?::integer IS NULL OR cell_index=?)
				""")) {
				count.setLong(1,curve.calibrationProcessId());count.setInt(2,curve.processAttemptNumber());
				if (cellIndex == null) count.setNull(3, Types.INTEGER); else count.setInt(3, cellIndex);
				if (cellIndex == null) count.setNull(4, Types.INTEGER); else count.setInt(4, cellIndex);
				try (var result = count.executeQuery()) { result.next(); total = result.getLong(1); }
			}
			var points = new ArrayList<CurvePoint>();
			try(var query=connection.prepareStatement("""
				SELECT cell_index,point_order,calibration_sample_id,milestone_percent,normalized_actual_dod_percent,discharged_ah,
				 cell_voltage_v,cell_temperature_c,cell_resistance_uohm,cell_soc_pct,cell_soh_pct,string_voltage_v,average_voltage_v,quality,usable
				FROM bms.calibration_discharge_curve_point WHERE process_id=? AND attempt_number=? AND (?::integer IS NULL OR cell_index=?) ORDER BY cell_index,point_order LIMIT ? OFFSET ?
				""")){
				query.setLong(1,curve.calibrationProcessId());query.setInt(2,curve.processAttemptNumber());query.setObject(3,cellIndex);query.setObject(4,cellIndex);query.setInt(5,limit);query.setInt(6,offset);
				try(var row=query.executeQuery()){while(row.next())points.add(new CurvePoint(row.getInt(1),row.getInt(2),row.getLong(3),row.getDouble(4),row.getDouble(5),row.getDouble(6),row.getDouble(7),number(row,8),row.getObject(9,Integer.class),number(row,10),number(row,11),number(row,12),number(row,13),row.getString(14),row.getBoolean(15)));}
			}
			return new CurvePointPage(curve, offset, limit, total, points);
		}
	}

	private static ReferenceCurve loadR3ReferenceCurve(Connection connection, long eventId, Long processId,
			Integer attempt) throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT e.string_id,s.id,p.id,r.attempt_number,e.rated_capacity_ah,
				    min(c.discharged_ah) FILTER (WHERE c.normalized_actual_dod_pct=100),
				    max(c.discharged_ah) FILTER (WHERE c.normalized_actual_dod_pct=100),
				    e.cell_count,count(c.cell_index),r.result_published_at,b.active_baseline_run_id=r.id,
				    (SELECT a.recorded_at FROM bms.string_change change
				     JOIN bms.audit_action a ON a.id=change.action_id
				     WHERE change.string_id=e.string_id AND change.after_baseline_run_id=r.id
				         AND change.change_kind='BASELINE'
				     ORDER BY change.after_selection_epoch DESC NULLS LAST LIMIT 1),
				    CASE WHEN b.active_baseline_run_id=r.id THEN b.baseline_selection_epoch END
				FROM bms.calibration_event e JOIN bms.battery_string b ON b.id=e.string_id
				JOIN bms.calibration_step s ON s.event_id=e.id AND s.step_type='DISCHARGE'
				JOIN bms.calibration_step p ON p.parent_stage_id=s.id AND p.step_type='CONTROLLED_DISCHARGE'
				JOIN bms.calibration_run r ON r.step_id=p.id AND r.approved_at IS NOT NULL
				JOIN bms.calibration_curve_point c ON c.run_id=r.id
				WHERE e.id=? AND e.status='COMPLETED' AND r.result_published_at IS NOT NULL
				    AND (?::bigint IS NULL OR p.id=?) AND (?::integer IS NULL OR r.attempt_number=?)
				GROUP BY e.id,s.id,p.id,r.id,b.id ORDER BY r.approved_at DESC,r.id DESC LIMIT 1
				""")) {
			query.setLong(1, eventId);
			query.setObject(2, processId);
			query.setObject(3, processId);
			query.setObject(4, attempt);
			query.setObject(5, attempt);
			try (var row = query.executeQuery()) {
				if (!row.next()) return null;
				return new ReferenceCurve(eventId, row.getObject(1, UUID.class), row.getLong(2), row.getLong(3),
						row.getInt(4), 1, row.getDouble(5), row.getDouble(6), row.getDouble(7), row.getInt(8),
						row.getInt(9), row.getTimestamp(10).toInstant(), row.getBoolean(11), instant(row.getTimestamp(12)),
						row.getObject(13, Long.class));
			}
		}
	}

	static CurvePointPage r3CurvePoints(Connection connection, long eventId, Long processId, Integer attempt,
			Integer cellIndex, int offset, int limit) throws SQLException {
		var curve = loadR3ReferenceCurve(connection, eventId, processId, attempt);
		if (curve == null) throw new IllegalArgumentException("Published reference curve was not found");
		try (var query = connection.prepareStatement("""
				WITH points AS (
				    SELECT c.*,m.battery_voltage_v,m.average_cell_voltage_v
				    FROM bms.calibration_curve_point c
				    JOIN bms.calibration_run r ON r.id=c.run_id
				    JOIN bms.measurement_use u ON u.id=c.sample_id
				    JOIN bms.measurement m ON m.id=u.measurement_id
				    WHERE r.step_id=? AND r.attempt_number=? AND (?::integer IS NULL OR c.cell_index=?)
				)
				SELECT (SELECT count(*) FROM points),page.*
				FROM (VALUES (1)) anchor(n) LEFT JOIN LATERAL (
				    SELECT * FROM points ORDER BY cell_index,point_order LIMIT ? OFFSET ?
				) page ON true ORDER BY page.cell_index,page.point_order
				""")) {
			query.setLong(1, curve.calibrationProcessId());
			query.setInt(2, curve.processAttemptNumber());
			query.setObject(3, cellIndex);
			query.setObject(4, cellIndex);
			query.setInt(5, limit);
			query.setInt(6, offset);
			var points = new ArrayList<CurvePoint>();
			try (var row = query.executeQuery()) {
				long total = 0;
				while (row.next()) {
					total = row.getLong(1);
					if (row.getObject("run_id") == null) continue;
					var resistance = number(row, row.findColumn("cell_resistance_uohm"));
					points.add(new CurvePoint(row.getInt("cell_index"), row.getInt("point_order"),
							row.getLong("sample_id"), row.getDouble("milestone_pct"),
							row.getDouble("normalized_actual_dod_pct"), row.getDouble("discharged_ah"),
							row.getDouble("cell_voltage_v"), number(row, row.findColumn("cell_temperature_c")),
							resistance == null ? null : resistance.intValue(), null, null,
							number(row, row.findColumn("battery_voltage_v")),
							number(row, row.findColumn("average_cell_voltage_v")), "VALID", true));
				}
				return new CurvePointPage(curve, offset, limit, total, points);
			}
		}
	}

	private static List<CellSample> cells(Connection connection, long sampleId) throws SQLException {
		var cells = new ArrayList<CellSample>();
		try (var query = connection.prepareStatement("""
			SELECT cell_index,voltage_v,temperature_c,resistance_uohm,soc_pct,soc_method,soh_pct,soh_method,quality,
				availability_warning FROM bms.calibration_evidence_cell WHERE calibration_sample_id=? ORDER BY cell_index
			""")) {
			query.setLong(1, sampleId);
			try (var result = query.executeQuery()) {
				while (result.next()) cells.add(new CellSample(result.getInt(1), number(result, 2), number(result, 3),
						result.getObject(4, Integer.class), number(result, 5), result.getString(6), number(result, 7),
						result.getString(8), result.getString(9), result.getString(10)));
			}
		}
		return List.copyOf(cells);
	}

	public EventDetail start(long eventId, long expectedVersion, AuthenticatedPrincipal actor) throws SQLException {
		try (var connection = this.database.getConnection()) {
			return transaction(connection, c -> {
				if (this.database.usesR3Schema()) {
					return startR3(c, eventId, expectedVersion, actor);
				}
				var detail = loadDetail(c, eventId, true);
				CalibrationCommandValidator.requireVersion(detail, expectedVersion);
				if (detail.event().status() != EventStatus.DRAFT) {
					throw new IllegalArgumentException("Only a draft calibration event can be started");
				}
				if (detail.event().currentStageId() != null) {
					throw new IllegalArgumentException("A draft calibration event must not have a current stage");
				}
				freezeDraftStringConfiguration(c, detail);
				detail = prepareStages(c, detail);
				var first = detail.stages().get(0);
				try (var stage = c.prepareStatement("""
					UPDATE bms.calibration_stage SET state='ACTIVE',started_at=now(),started_by=?,updated_at=now() WHERE id=?
					""")) {
					stage.setObject(1, actor.id());
					stage.setLong(2, first.id());
					stage.executeUpdate();
				}
				try (var event = c.prepareStatement("""
					UPDATE bms.calibration_event SET status='ACTIVE',current_stage_id=?,started_at=now(),
						event_version=event_version+1,updated_at=now() WHERE id=?
					""")) {
					event.setLong(1, first.id());
					event.setLong(2, eventId);
					event.executeUpdate();
				}
				appendTransition(c, eventId, first.id(), "NOT_STARTED", "ACTIVE", "START_EVENT", null, actor,
						expectedVersion + 1, 0, new JsonObject());
				return loadDetail(c, eventId, false);
			});
		}
	}

	/**
	 * Permanently removes only an unstarted, unaudited draft. Older draft rows may
	 * contain unused stages and processes; remove that aggregate in foreign-key
	 * order while the event row remains locked.
	 */
	public DeletedEvent deleteDraft(DeleteDraftCommand command) throws SQLException {
		try (var connection = this.database.getConnection()) {
			return transaction(connection, c -> {
				if (this.database.usesR3Schema()) return deleteR3Draft(c, command);
				var detail = loadDetail(c, command.calibrationEventId(), true);
				CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
				if (detail.event().status() != EventStatus.DRAFT) {
					throw new IllegalArgumentException("Only a draft calibration event can be deleted");
				}
				if (detail.event().currentStageId() != null) {
					throw new IllegalArgumentException("A draft calibration event must not have a current stage");
				}
				if (hasAuditRows(c, command.calibrationEventId())) {
					throw new IllegalArgumentException("Audited calibration events cannot be deleted");
				}
				if (hasStartedRows(c, command.calibrationEventId())) {
					throw new IllegalArgumentException("Started calibration events cannot be deleted");
				}
				// Both event and legacy-stage DELETE triggers require this transaction-local
				// authorization. It is applied only after the locked aggregate has passed
				// every draft/version/audit/start validation above.
				try (var authorize = c.prepareStatement(
						"SELECT set_config('bms.calibration.delete_draft_event_id',?,true)")) {
					authorize.setString(1, Long.toString(detail.event().id()));
					authorize.execute();
				}
				deleteDraftAggregate(c, command.calibrationEventId());
				return new DeletedEvent(command.calibrationEventId());
			});
		}
	}

	private static DeletedEvent deleteR3Draft(Connection connection, DeleteDraftCommand command) throws SQLException {
		try (var lock = connection.prepareStatement("SELECT id FROM bms.calibration_event WHERE id=? FOR UPDATE")) {
			lock.setLong(1, command.calibrationEventId());
			try (var row = lock.executeQuery()) {
				if (!row.next()) throw new IllegalArgumentException("Calibration event was not found");
			}
		}
		var detail = readR3Detail(connection, command.calibrationEventId());
		CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
		if (detail.event().status() != EventStatus.DRAFT || !detail.stages().isEmpty()) {
			throw new IllegalArgumentException("Only an unstarted calibration draft can be deleted");
		}
		try (var detach = connection.prepareStatement("""
				UPDATE bms.calibration_action SET event_id=NULL
				WHERE event_id=? AND scope_kind='EVENT' AND effect_kind='LIFECYCLE'
				    AND event_state_after='DRAFT' AND resulting_event_version=1
				""")) {
			detach.setLong(1, command.calibrationEventId());
			detach.executeUpdate();
		}
		try (var delete = connection.prepareStatement("DELETE FROM bms.calibration_event WHERE id=? AND status='DRAFT'")) {
			delete.setLong(1, command.calibrationEventId());
			if (delete.executeUpdate() != 1) throw new SQLException("Unable to delete R3 calibration draft");
		}
		return new DeletedEvent(command.calibrationEventId());
	}

	private static boolean hasStartedRows(Connection connection, long eventId) throws SQLException {
		try (var query = connection.prepareStatement("""
			SELECT EXISTS (
				SELECT 1 FROM bms.calibration_stage
				WHERE calibration_event_id=? AND (state <> 'NOT_STARTED' OR started_at IS NOT NULL OR completed_at IS NOT NULL)
				UNION ALL SELECT 1 FROM bms.calibration_process
				WHERE calibration_event_id=? AND (state <> 'NOT_STARTED' OR started_at IS NOT NULL OR completed_at IS NOT NULL)
			)
			""")) {
			query.setLong(1, eventId);
			query.setLong(2, eventId);
			try (var result = query.executeQuery()) {
				result.next();
				return result.getBoolean(1);
			}
		}
	}

	private static boolean hasAuditRows(Connection connection, long eventId) throws SQLException {
		try (var query = connection.prepareStatement("""
			SELECT EXISTS (
				SELECT 1 FROM bms.calibration_transition WHERE calibration_event_id=?
				UNION ALL SELECT 1 FROM bms.calibration_transition WHERE scope='PROCESS' AND calibration_event_id=?
				UNION ALL SELECT 1 FROM bms.calibration_evidence_sample WHERE calibration_event_id=?
				UNION ALL SELECT 1 FROM bms.calibration_manual_evidence WHERE calibration_event_id=?
				UNION ALL SELECT 1 FROM bms.calibration_report WHERE calibration_event_id=?
				UNION ALL SELECT 1 FROM bms.calibration_cell_cutoff_crossing WHERE calibration_event_id=?
				UNION ALL SELECT 1 FROM bms.calibration_discharge_result WHERE calibration_event_id=?
			)
			""")) {
			for (int index = 1; index <= 7; index++) query.setLong(index, eventId);
			try (var result = query.executeQuery()) {
				result.next();
				return result.getBoolean(1);
			}
		}
	}

	private static void deleteDraftAggregate(Connection connection, long eventId) throws SQLException {
		// Delete typed children while their authorized draft parents still exist;
		// cascades run after parent removal and cannot prove that ownership safely.
		for(var table:List.of("calibration_runtime_blocker","calibration_runtime_cell","calibration_runtime_measurement","calibration_discharge_checkpoint","calibration_discharge_cell_state","calibration_discharge_safety_trigger"))
			deleteByEventId(connection,"DELETE FROM bms."+table+" WHERE runtime_id IN (SELECT runtime.id FROM bms.calibration_runtime runtime JOIN bms.calibration_stage stage ON stage.id=runtime.calibration_stage_id WHERE stage.calibration_event_id=?)",eventId);
		deleteByEventId(connection,"DELETE FROM bms.calibration_runtime WHERE calibration_stage_id IN (SELECT id FROM bms.calibration_stage WHERE calibration_event_id=?)",eventId);
		deleteByEventId(connection,"DELETE FROM bms.calibration_discharge_runtime WHERE calibration_process_id IN (SELECT id FROM bms.calibration_process WHERE calibration_event_id=?)",eventId);
		deleteByEventId(connection,"DELETE FROM bms.calibration_process_attempt WHERE calibration_event_id=?",eventId);
		deleteByEventId(connection,"DELETE FROM bms.calibration_stage_attempt WHERE calibration_event_id=?",eventId);
		deleteByEventId(connection,"DELETE FROM bms.calibration_process_policy WHERE calibration_process_id IN (SELECT id FROM bms.calibration_process WHERE calibration_event_id=?)",eventId);
		for(var table:List.of("calibration_stage_blocker","calibration_stage_settings","calibration_stage_observation","calibration_stage_accepted_evidence","calibration_stage_acknowledgement","calibration_stage_structure_presence","calibration_stage_target","calibration_stage_endpoint","calibration_stage_cell_state","calibration_stage_safety_trigger","calibration_stage_cutoff_delta","calibration_stage_safety_delta"))
			deleteByEventId(connection,"DELETE FROM bms."+table+" WHERE stage_id IN (SELECT id FROM bms.calibration_stage WHERE calibration_event_id=?)",eventId);
		deleteByEventId(connection,"DELETE FROM bms.calibration_event_configuration WHERE event_id=?",eventId);
		deleteByEventId(connection,"DELETE FROM bms.calibration_event_blocker WHERE event_id=?",eventId);
		deleteByEventId(connection,"DELETE FROM bms.calibration_event_missing_evidence WHERE event_id=?",eventId);

		deleteByEventId(connection, "DELETE FROM bms.calibration_sample_reason WHERE calibration_sample_id IN "
				+ "(SELECT id FROM bms.calibration_evidence_sample WHERE calibration_event_id=?)", eventId);
		deleteByEventId(connection, "DELETE FROM bms.calibration_sample WHERE calibration_event_id=?", eventId);
		deleteByEventId(connection, "DELETE FROM bms.calibration_transition WHERE scope='PROCESS' AND calibration_event_id=?", eventId);
		deleteByEventId(connection, "DELETE FROM bms.calibration_process WHERE calibration_event_id=?", eventId);
		deleteByEventId(connection, "DELETE FROM bms.calibration_transition WHERE calibration_event_id=?", eventId);
		deleteByEventId(connection, "DELETE FROM bms.calibration_manual_evidence WHERE calibration_event_id=?", eventId);
		deleteByEventId(connection, "DELETE FROM bms.calibration_report WHERE calibration_event_id=?", eventId);
		deleteByEventId(connection, "DELETE FROM bms.calibration_stage WHERE calibration_event_id=?", eventId);
		deleteByEventId(connection, "DELETE FROM bms.calibration_event WHERE id=?", eventId);
	}

	private static void deleteByEventId(Connection connection, String sql, long eventId) throws SQLException {
		try (var delete = connection.prepareStatement(sql)) {
			delete.setLong(1, eventId);
			delete.executeUpdate();
		}
	}

	/**
	 * Starts exactly one physical process. The enclosing stage remains active;
	 * checklist-only stages do not have a process row and therefore cannot enter
	 * the measurement worker.
	 */
	public EventDetail startProcess(StartProcessCommand command, AuthenticatedPrincipal actor) throws SQLException {
		try (var connection = this.database.getConnection()) {
			return transaction(connection, c -> {
				if (this.database.usesR3Schema()) {
					return startR3Process(c, command, actor);
				}
				var detail = loadDetail(c, command.calibrationEventId(), true);
				CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
				var stage = requireCurrentStage(detail, command.calibrationStageId());
				validateActiveProcessDefinitions(detail);
				if (detail.event().closedAt() != null || stage.state() != StageState.ACTIVE) {
					throw new IllegalArgumentException("Only the active stage of an open event can start a process");
				}
				Process process = detail.processes().stream()
						.filter(value -> value.id() == command.calibrationProcessId()
								&& value.calibrationStageId() == stage.id())
						.findFirst().orElseThrow(() -> new IllegalArgumentException("Calibration process was not found"));
				if (process.state() != ProcessState.NOT_STARTED) {
					throw new IllegalArgumentException("Calibration process has already started");
				}
				validateProcessStartPolicy(stage, process);
				boolean predecessorOpen = detail.processes().stream()
						.anyMatch(value -> value.calibrationStageId() == stage.id() && value.order() < process.order()
								&& value.state() != ProcessState.COMPLETED);
				if (predecessorOpen) throw new IllegalArgumentException("Complete the previous process first");
				long version = detail.event().eventVersion() + 1;
				try (var update = c.prepareStatement("""
					UPDATE bms.calibration_process SET state='ACTIVE',started_at=now(),started_by=?,updated_at=now()
					WHERE id=? AND state='NOT_STARTED'
					""")) {
					update.setObject(1, actor.id());
					update.setLong(2, process.id());
					if (update.executeUpdate() != 1) throw new IllegalStateException("Calibration process was changed concurrently");
				}
				try (var update = c.prepareStatement("UPDATE bms.calibration_event SET event_version=?,updated_at=now() WHERE id=?")) {
					update.setLong(1, version);
					update.setLong(2, detail.event().id());
					update.executeUpdate();
				}
				appendProcessTransition(c, detail.event().id(), stage.id(), process.id(), "NOT_STARTED", "ACTIVE",
						"START_PROCESS", null, actor, version, appliedPolicyEvidence(process));
				appendTransition(c, detail.event().id(), stage.id(), stage.state().name(), stage.state().name(),
						"START_PROCESS", null, actor, version, 0, appliedPolicyEvidence(process));
				return loadDetail(c, detail.event().id(), false);
			});
		}
	}

	private static EventDetail startR3Process(Connection connection, StartProcessCommand command,
			AuthenticatedPrincipal actor) throws SQLException {
		long parentRun;
		try (var lock = connection.prepareStatement("""
				SELECT current_stage_run_id FROM bms.calibration_event WHERE id=? FOR UPDATE
				""")) {
			lock.setLong(1, command.calibrationEventId());
			try (var row = lock.executeQuery()) {
				if (!row.next()) throw new IllegalArgumentException("Calibration event was not found");
				parentRun = row.getLong(1);
			}
		}
		var detail = readR3Detail(connection, command.calibrationEventId());
		CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
		var stage = requireCurrentStage(detail, command.calibrationStageId());
		if (detail.event().status() != EventStatus.ACTIVE || stage.state() != StageState.ACTIVE || parentRun == 0) {
			throw new IllegalArgumentException("Only the active stage of an open event can start a process");
		}
		var process = detail.processes().stream().filter(value -> value.id() == command.calibrationProcessId()
				&& value.calibrationStageId() == stage.id()).findFirst()
				.orElseThrow(() -> new IllegalArgumentException("Calibration process was not found"));
		if (process.state() != ProcessState.NOT_STARTED) {
			throw new IllegalArgumentException("Calibration process has already started");
		}
		validateProcessStartPolicy(stage, process);
		try (var statement = connection.prepareStatement("""
				WITH run AS (
				    INSERT INTO bms.calibration_run (step_id,parent_stage_run_id,attempt_number,state,
				        execution_epoch,started_at,included_in_report,policy_boost_target_v,policy_float_target_v,
				        policy_float_tolerance_string_v,policy_float_min_a,policy_float_max_a,policy_charge_limit_a,
				        policy_safety_floor_cell_v,policy_max_wrong_direction_samples)
				    SELECT ?,?,COALESCE(max(attempt_number),0)+1,'ACTIVE',1,now(),false,?,?,?,?,?,?,?,?
				    FROM bms.calibration_run WHERE step_id=? RETURNING id
				), step AS (
				    UPDATE bms.calibration_step SET current_run_id=(SELECT id FROM run) WHERE id=?
				), event AS (
				    UPDATE bms.calibration_event SET event_version=event_version+1 WHERE id=? RETURNING id,event_version
				), action AS (
				    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
				        actor_role_at_action,command_code,outcome)
				    SELECT now(),'ACCOUNT',id,display_name,bms_role,'START_PROCESS','SUCCESS'
				    FROM bms.account WHERE id=? AND enabled RETURNING id
				)
				INSERT INTO bms.calibration_action (action_id,event_id,step_id,run_id,event_action_order,
				    resulting_event_version,run_state_before,run_state_after,scope_order,scope_kind,effect_kind)
				SELECT action.id,event.id,?,run.id,(SELECT COALESCE(max(event_action_order),-1)+1
				    FROM bms.calibration_action WHERE event_id=event.id),event.event_version,
				    'NOT_STARTED','ACTIVE',0,'RUN','LIFECYCLE' FROM action CROSS JOIN event CROSS JOIN run
				""")) {
			var config = detail.configuration();
			statement.setLong(1, process.id());
			statement.setLong(2, parentRun);
			statement.setDouble(3, config.boostVoltagePerCell() * config.cellCount());
			statement.setDouble(4, config.floatVoltagePerCell() * config.cellCount());
			statement.setDouble(5, config.floatVoltageToleranceV());
			statement.setDouble(6, config.floatCurrentMinA());
			statement.setDouble(7, config.floatCurrentMaxA());
			statement.setDouble(8, config.chargeCurrentLimitA());
			var policy = process.configuration().getAsJsonObject();
			statement.setObject(9, policy.has("safetyFloorVoltagePerCell") ? policy.get("safetyFloorVoltagePerCell").getAsDouble() : null);
			var max = policy.get(DischargeStageMonitor.MAX_WRONG_CURRENT_DIRECTION_SAMPLES_PROPERTY);
			statement.setObject(10, max == null ? null : max.getAsInt());
			statement.setLong(11, process.id());
			statement.setLong(12, process.id());
			statement.setLong(13, command.calibrationEventId());
			statement.setObject(14, actor.id());
			statement.setLong(15, process.id());
			if (statement.executeUpdate() != 1) throw new SQLException("Unable to commit R3 process start");
		}
		return readR3Detail(connection, command.calibrationEventId());
	}

	/** Completes an active process and appends its final snapshot when required. */
	public EventDetail completeProcess(CompleteProcessCommand command, AuthenticatedPrincipal actor) throws SQLException {
		try (var connection = this.database.getConnection()) {
			return transaction(connection, c -> {
				if (this.database.usesR3Schema()) {
					var detail = readR3Detail(c, command.calibrationEventId());
					var stage = requireCurrentStage(detail, command.calibrationStageId());
					return stage.type() == CalibrationStageType.DISCHARGE
							? completeR3Discharge(c, command, actor) : this.confirmR3ChargeProcess(c, command, actor);
				}
				var detail = loadDetail(c, command.calibrationEventId(), true);
				CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
				var stage = requireCurrentStage(detail, command.calibrationStageId());
				validateActiveProcessDefinitions(detail);
				if (detail.event().closedAt() != null || stage.state() != StageState.ACTIVE) {
					throw new IllegalArgumentException("Only an unblocked active stage can complete a process");
				}
				var process = detail.processes().stream().filter(value -> value.id() == command.calibrationProcessId()
						&& value.calibrationStageId() == stage.id()).findFirst()
						.orElseThrow(() -> new IllegalArgumentException("Calibration process was not found"));
				if (process.state() != ProcessState.ACTIVE) {
					throw new IllegalArgumentException("Only an active calibration process can be completed");
				}
				if ("OPERATOR_CONFIRMED".equals(command.reason())) {
					return this.completeProcessWithConfirmation(c, detail, process, command, actor);
				}
				validateManualProcessCompletion(process);
				if ("CONTROLLED_DISCHARGE".equals(process.type())) {
					var runtime = process.runtime() != null && process.runtime().isJsonObject()
							? process.runtime().getAsJsonObject() : new JsonObject();
					var blockers = runtime.get("blockers");
					var checkpoint = runtime.get("checkpoint");
					boolean endpointReady = checkpoint != null && checkpoint.isJsonObject()
							&& checkpoint.getAsJsonObject().has("endpoint")
							&& !checkpoint.getAsJsonObject().get("endpoint").isJsonNull();
					boolean noBlockers = blockers != null && blockers.isJsonArray() && blockers.getAsJsonArray().isEmpty();
					if (!runtime.has("recommendation")
							|| !"READY_TO_COMPLETE".equals(runtime.get("recommendation").getAsString())
							|| !endpointReady || !noBlockers) {
						throw new IllegalArgumentException(
								"Controlled discharge can complete only after a valid cutoff endpoint is ready");
					}
				}
				long version = detail.event().eventVersion() + 1;
				try (var update = c.prepareStatement("""
					UPDATE bms.calibration_process SET state='COMPLETED',completed_at=now(),completed_by=?,
						updated_at=now() WHERE id=? AND state='ACTIVE'
					""")) {
					update.setObject(1, actor.id());
					update.setLong(2, process.id());
					if (update.executeUpdate() != 1) throw new IllegalStateException("Calibration process was changed concurrently");
				}
				try (var update = c.prepareStatement("UPDATE bms.calibration_event SET event_version=?,updated_at=now() WHERE id=?")) {
					update.setLong(1, version);
					update.setLong(2, detail.event().id());
					update.executeUpdate();
				}
				appendProcessTransition(c, detail.event().id(), stage.id(), process.id(), "ACTIVE", "COMPLETED",
						"COMPLETE_PROCESS", trimToNull(command.reason()), actor, version);
				return loadDetail(c, detail.event().id(), false);
			});
		}
	}

	private static EventDetail completeR3Discharge(Connection connection, CompleteProcessCommand command,
			AuthenticatedPrincipal actor) throws SQLException {
		try (var statement = connection.prepareStatement("""
				WITH locked AS (
				    SELECT e.id AS event_id,r.id AS run_id,p.id AS step_id,rt.endpoint_sample_id
				    FROM bms.calibration_event e JOIN bms.calibration_run sr ON sr.id=e.current_stage_run_id
				    JOIN bms.calibration_step p ON p.parent_stage_id=sr.step_id
				    JOIN bms.calibration_run r ON r.id=p.current_run_id AND r.parent_stage_run_id=sr.id
				    JOIN bms.calibration_runtime rt ON rt.run_id=r.id
				    WHERE e.id=? AND e.event_version=? AND e.status='ACTIVE'
				        AND sr.step_id=? AND sr.state='ACTIVE' AND p.id=? AND r.state='ACTIVE'
				        AND p.step_type='CONTROLLED_DISCHARGE' AND rt.recommendation='READY_TO_COMPLETE'
				        AND rt.safety_frozen_used_ah IS NULL AND rt.endpoint_sample_id IS NOT NULL
				    FOR UPDATE OF e,r
				), completed AS (
				    UPDATE bms.calibration_run r SET state='COMPLETED',finished_at=now(),result='READY_TO_COMPLETE',
				        report_selected_sample_id=l.endpoint_sample_id
				    FROM locked l WHERE r.id=l.run_id RETURNING r.id
				), event AS (
				    UPDATE bms.calibration_event e SET event_version=event_version+1
				    FROM locked l CROSS JOIN completed c WHERE e.id=l.event_id RETURNING e.id,e.event_version
				), action AS (
				    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
				        actor_role_at_action,command_code,outcome)
				    SELECT now(),'ACCOUNT',a.id,a.display_name,a.bms_role,'COMPLETE_PROCESS','SUCCESS'
				    FROM bms.account a CROSS JOIN event WHERE a.id=? AND a.enabled RETURNING id
				)
				INSERT INTO bms.calibration_action (action_id,event_id,step_id,run_id,event_action_order,
				    resulting_event_version,run_state_before,run_state_after,scope_order,scope_kind,effect_kind)
				SELECT a.id,e.id,l.step_id,l.run_id,(SELECT COALESCE(max(event_action_order),-1)+1
				    FROM bms.calibration_action WHERE event_id=e.id),e.event_version,
				    'ACTIVE','COMPLETED',0,'RUN','LIFECYCLE' FROM action a CROSS JOIN event e CROSS JOIN locked l
				""")) {
			statement.setLong(1, command.calibrationEventId());
			statement.setLong(2, command.expectedEventVersion());
			statement.setLong(3, command.calibrationStageId());
			statement.setLong(4, command.calibrationProcessId());
			statement.setObject(5, actor.id());
			if (statement.executeUpdate() != 1) {
				throw new IllegalArgumentException("Discharge requires a valid cutoff endpoint and current event version");
			}
		}
		return readR3Detail(connection, command.calibrationEventId());
	}

	public ManualCompletionPreview previewManualCompletion(StartProcessCommand command) throws SQLException {
		try (var connection = this.database.getConnection()) {
			boolean r3 = this.database.usesR3Schema();
			var detail = r3 ? readR3Detail(connection, command.calibrationEventId())
					: loadDetail(connection, command.calibrationEventId(), false);
			CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
			var stage = requireCurrentStage(detail, command.calibrationStageId());
			var process = requireManualCompletionProcess(detail, stage, command.calibrationProcessId());
			var completion = this.readManualCompletion(detail, stage, process, r3);
			var sample = completion.measurement();
			return new ManualCompletionPreview(sample.snapshotGeneration(), sample.snapshotSequence(),
					Instant.ofEpochMilli(sample.capturedAt()).toString(), completion.blockers().isEmpty() ? "VALID" : "INVALID",
					sample.stringVoltageV(), sample.domainCurrentA(), sample.ambientTemperatureC(),
					completion.criteria(), completion.blockers(), completion.blockers().isEmpty());
		}
	}

	private static Process requireManualCompletionProcess(EventDetail detail, Stage stage, long processId) {
		var process = detail.processes().stream()
				.filter(item -> item.id() == processId && item.calibrationStageId() == stage.id())
				.findFirst().orElseThrow(() -> new IllegalArgumentException("Calibration process was not found"));
		boolean boost = process.type().equals("BOOST_CHARGE_TO_VBOOST");
		if (detail.event().status() != EventStatus.ACTIVE || stage.state() != StageState.ACTIVE || process.state() != ProcessState.ACTIVE
				|| !(stage.type() == CalibrationStageType.INITIAL_CHARGE
						&& (boost || process.type().equals("FLOAT_SETTLEMENT_TO_VFLOAT"))
						|| stage.type() == CalibrationStageType.PRE_DISCHARGE_FLOAT
								&& process.type().equals("COOL_DOWN_TO_AMBIENT")
						|| stage.type() == CalibrationStageType.RECHARGE && process.type().equals("RECOVERY_CHARGE_TO_VBOOST")
						|| stage.type() == CalibrationStageType.POST_RECHARGE_FLOAT && process.type().equals("RECOVERY_FLOAT_STABILIZATION")
						|| stage.type() == CalibrationStageType.BASELINE_CAPTURE && process.type().equals("VOC_BASELINE_CAPTURE"))) {
			throw new IllegalArgumentException("Only an active charge or cooldown process can be confirmed");
		}
		return process;
	}

	private record ManualCompletion(CalibrationMeasurement measurement, CalibrationEventConfiguration configuration,
			CalibrationStageEvaluation<?> evaluation, List<ManualCompletionCriterion> criteria, List<String> blockers) {
	}

	private ManualCompletion readManualCompletion(EventDetail detail, Stage stage, Process process, boolean r3) {
		var config = detail.configuration();
		var expected = new WorkerEvent(detail.event().id(), stage.id(), detail.event().stringId(),
				config.stringKey(), config, 1, stage.type(), stage.state(), null, null, null, null,
				process.id(), process.attemptNumber(), process.type(), process.state(), process.samplingPolicy(),
				process.configuration(), null);
		io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot snapshot;
		try {
			BmsStringCalculator calculator = this.componentManager.getComponent("ctrlBmsHuasuCalc-" + expected.stringKey());
			snapshot = calculator.latestSnapshot();
		} catch (io.openems.common.exceptions.OpenemsError.OpenemsNamedException unavailable) {
			throw new IllegalArgumentException("Wait for a new valid measurement before completing this process", unavailable);
		}
		if (snapshot == null || r3 && snapshot.configVersionId() == null || process.startedAt() == null
				|| snapshot.capturedAt() < process.startedAt().toEpochMilli()) {
			throw new IllegalArgumentException("Wait for a new valid measurement before completing this process");
		}
		var measurement = CalibrationMeasurement.fromSnapshot(snapshot, expected.configuration());
		var now = System.currentTimeMillis();
		var evaluation = CalibrationEventWorker.evaluateManualCompletion(expected, measurement, now);
		var effective = CalibrationEventWorker.configurationForEvaluation(expected);
		var blockers = new ArrayList<>(evaluation.blockers().stream().map(Enum::name).toList());
		if (process.type().equals("VOC_BASELINE_CAPTURE")
				&& evaluation.recommendation() != CalibrationStageEvaluation.Recommendation.READY_TO_COMPLETE) {
			blockers.add("VOC_CURRENT_OUTSIDE_DEADBAND");
		}
		if (r3 && process.type().equals("RECOVERY_FLOAT_STABILIZATION")
				&& !validRecoveryResistances(measurement, effective)) {
			blockers.add("RECOVERY_FLOAT_CELL_RESISTANCE_INVALID");
		}
		var maximumCellTemperature = evaluation.checkpoint() instanceof CooldownStageMonitor.Checkpoint cooldown
				? cooldown.maxCellTemperatureC() : null;
		var criteria = manualCompletionCriteria(process.type(), effective, measurement.stringVoltageV(),
				measurement.domainCurrentA(), measurement.ambientTemperatureC(), maximumCellTemperature,
				target(evaluation.checkpoint(), false), target(evaluation.checkpoint(), true),
				effective.effectiveFloatVoltageToleranceV(), effective.floatCurrentMinA(), effective.floatCurrentMaxA());
		return new ManualCompletion(measurement, effective, evaluation, criteria, blockers);
	}

	private static boolean validRecoveryResistances(CalibrationMeasurement measurement,
			CalibrationEventConfiguration config) {
		for (int cell = 1; cell <= config.cellCount(); cell++) {
			var reading = measurement.cells().get(cell);
			if (reading == null || reading.availabilityWarning() != null || reading.internalResistanceUohm() == null
					|| reading.internalResistanceUohm() < 0 || !"FRESH".equals(reading.quality())
					|| reading.measuredAt() == null || reading.measuredAt() > measurement.capturedAt()
					|| measurement.capturedAt() - reading.measuredAt() > config.snapshotFreshnessSeconds() * 1000L) {
				return false;
			}
		}
		return true;
	}

	private static void requireReviewedSnapshot(CompleteProcessCommand command, CalibrationMeasurement measurement) {
		if (command.snapshotGeneration() != null
				&& (!command.snapshotGeneration().equals(measurement.snapshotGeneration())
						|| command.snapshotSequence() != measurement.snapshotSequence())) {
			throw new IllegalArgumentException("The reviewed measurement changed. Review a new measurement before completing");
		}
	}

	private static List<ManualCompletionCriterion> manualCompletionCriteria(String processType,
			CalibrationEventConfiguration config, Double voltage, Double current, Double ambient, Double maxCellTemperature,
			Double boostTarget, Double floatTarget, Double floatTolerance, Double floatMin, Double floatMax) {
		if (processType.equals("COOL_DOWN_TO_AMBIENT") && ambient != null && maxCellTemperature != null) {
			return List.of(criterion("Hottest cell above ambient", "°C", maxCellTemperature - ambient, null,
					CooldownStageMonitor.ALLOWED_TEMPERATURE_DELTA_C, 1e-6));
		}
		if ((processType.equals("BOOST_CHARGE_TO_VBOOST") || processType.equals("RECOVERY_CHARGE_TO_VBOOST"))
				&& boostTarget != null) {
			Double perCellTolerance = config.boostVoltageTolerancePerCellV();
			double tolerance = perCellTolerance == null ? 0.0005 * config.cellCount() : perCellTolerance * config.cellCount();
			Double maximum = perCellTolerance == null ? null : boostTarget + tolerance;
			return List.of(criterion("Temperature-adjusted Boost voltage", "V", voltage, boostTarget - tolerance,
					maximum, perCellTolerance == null ? 0 : 1e-9));
		}
		if ((processType.equals("FLOAT_SETTLEMENT_TO_VFLOAT") || processType.equals("RECOVERY_FLOAT_STABILIZATION"))
				&& floatTarget != null && floatTolerance != null) {
			return List.of(
					criterion("Temperature-adjusted Float voltage", "V", voltage, floatTarget - floatTolerance,
							floatTarget + floatTolerance, 1e-9),
					criterion("Float current magnitude", "A", current == null ? null : Math.abs(current), floatMin, floatMax, 0),
					criterion("Automatic stability duration", "min", null, (double) config.floatStableDurationMinutes(), null, 0));
		}
		return List.of();
	}

	static String manualCompletionAssessment(List<ManualCompletionCriterion> criteria) {
		if (criteria.isEmpty()) {
			return null;
		}
		if (criteria.stream().anyMatch(criterion -> Boolean.FALSE.equals(criterion.met()))) {
			return "CRITERIA_NOT_MET";
		}
		return criteria.stream().anyMatch(criterion -> criterion.met() == null)
				? "CRITERIA_PARTIALLY_VERIFIED" : "CRITERIA_MET";
	}

	private static ManualCompletionCriterion criterion(String label, String unit, Double actual, Double minimum,
			Double maximum, double tolerance) {
		return new ManualCompletionCriterion(label, unit, actual, minimum, maximum,
				actual == null ? null : (minimum == null || actual >= minimum - tolerance)
						&& (maximum == null || actual <= maximum + tolerance));
	}

	private EventDetail confirmR3ChargeProcess(Connection connection, CompleteProcessCommand command,
			AuthenticatedPrincipal actor) throws SQLException {
		if (!"OPERATOR_CONFIRMED".equals(command.reason())) {
			throw new IllegalArgumentException("Confirm the actual charge reading to finish");
		}
		try (var lock = connection.prepareStatement("""
				SELECT s.id FROM bms.battery_string s JOIN bms.calibration_event e ON e.string_id=s.id
				WHERE e.id=? FOR UPDATE OF s
				""")) {
			lock.setLong(1, command.calibrationEventId());
			try (var row = lock.executeQuery()) {
				if (!row.next()) throw new IllegalArgumentException("Calibration event was not found");
			}
		}
		try (var lock = connection.prepareStatement("SELECT id FROM bms.calibration_event WHERE id=? FOR UPDATE")) {
			lock.setLong(1, command.calibrationEventId());
			lock.executeQuery().close();
		}
		var detail = readR3Detail(connection, command.calibrationEventId());
		CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
		var stage = requireCurrentStage(detail, command.calibrationStageId());
		var process = requireManualCompletionProcess(detail, stage, command.calibrationProcessId());
		var completion = this.readManualCompletion(detail, stage, process, true);
		var measurement = completion.measurement();
		requireReviewedSnapshot(command, measurement);
		if (!completion.blockers().isEmpty()) {
			throw new IllegalArgumentException("Wait for a new valid measurement before completing this process: "
					+ completion.blockers().getFirst());
		}
		boolean boost = process.type().equals("BOOST_CHARGE_TO_VBOOST");
		long epoch;
		try (var query = connection.prepareStatement("""
				SELECT source_config_epoch FROM bms.battery_string_config_version WHERE id=? AND string_id=?
				""")) {
			query.setLong(1, measurement.configVersionId());
			query.setObject(2, detail.event().stringId());
			try (var row = query.executeQuery()) {
				if (!row.next()) throw new IllegalArgumentException("Measurement configuration does not belong to the string");
				epoch = row.getLong(1);
			}
		}
		var canonical = CalibrationMeasurementAdapter.from(detail.event().stringId(), measurement, "VALID", false);
		long measurementId = io.openems.edge.bms.service.measurement.implement.persistence.MeasurementSampleStore
				.findOrInsertR3(connection, canonical,
						new io.openems.edge.bms.service.measurement.implement.persistence.MeasurementSampleStore.R3Context(
								epoch, null, null));
		try (var statement = connection.prepareStatement("""
				WITH completed AS (
				    UPDATE bms.calibration_run run SET state='COMPLETED',finished_at=now()
				    FROM bms.calibration_step step WHERE step.current_run_id=run.id AND step.id=?
				        AND run.state='ACTIVE' RETURNING run.id,run.parent_stage_run_id,
				        run.policy_boost_target_v,run.policy_float_target_v,run.policy_float_tolerance_string_v,
				        run.policy_float_min_a,run.policy_float_max_a,run.policy_charge_limit_a,run.policy_epoch,run.policy_voc_deadband_a
				), evidence AS (
				    INSERT INTO bms.measurement_use (run_id,measurement_id,measurement_revision,selected_at,quality,
				        purpose,used_policy_boost_target_v,used_policy_float_target_v,used_policy_float_tolerance_string_v,
				        used_policy_float_min_a,used_policy_float_max_a,used_policy_charge_limit_a,used_policy_epoch,used_policy_voc_deadband_a)
				    SELECT c.id,?,e.measurement_revision+1,now(),'VALID','CALIBRATION',?,?,?,?,?,?,
				        COALESCE(c.policy_epoch,1),c.policy_voc_deadband_a
				    FROM completed c CROSS JOIN bms.calibration_event e
				    WHERE e.id=? RETURNING id
				), reason AS (
				    INSERT INTO bms.measurement_reason (use_id,ordinal,reason_code)
				    SELECT id,1,'FINAL_SNAPSHOT' FROM evidence
				), float_run AS (
				    INSERT INTO bms.calibration_run (step_id,parent_stage_run_id,attempt_number,state,execution_epoch,
				        started_at,included_in_report,policy_float_target_v,policy_float_tolerance_string_v,
				        policy_float_min_a,policy_float_max_a,policy_charge_limit_a)
				    SELECT p.id,c.parent_stage_run_id,(SELECT COALESCE(max(attempt_number),0)+1 FROM bms.calibration_run WHERE step_id=p.id),'ACTIVE',1,now(),false,c.policy_float_target_v,
				        c.policy_float_tolerance_string_v,c.policy_float_min_a,c.policy_float_max_a,c.policy_charge_limit_a
				    FROM completed c JOIN bms.calibration_step p ON p.parent_stage_id=?
				    WHERE ? AND p.step_type='FLOAT_SETTLEMENT_TO_VFLOAT' AND p.current_run_id IS NULL RETURNING id,step_id
				), float_step AS (
				    UPDATE bms.calibration_step p SET current_run_id=f.id FROM float_run f WHERE p.id=f.step_id
				), event AS (
				    UPDATE bms.calibration_event SET event_version=event_version+1,measurement_revision=measurement_revision+1
				    WHERE id=? AND (NOT ? OR EXISTS (SELECT 1 FROM float_run)) RETURNING id,event_version
				), action AS (
				    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
				        actor_role_at_action,command_code,outcome,reason)
				    SELECT now(),'ACCOUNT',id,display_name,bms_role,'COMPLETE_PROCESS','SUCCESS','OPERATOR_CONFIRMED'
				    FROM bms.account WHERE id=? AND enabled RETURNING id
				), scope AS (
				    INSERT INTO bms.calibration_action (action_id,event_id,step_id,run_id,event_action_order,
				        resulting_event_version,run_state_before,run_state_after,run_result_after,scope_order,scope_kind,effect_kind)
				    SELECT a.id,e.id,?,c.id,(SELECT COALESCE(max(event_action_order),-1)+1
				        FROM bms.calibration_action WHERE event_id=e.id),e.event_version,
				        'ACTIVE','COMPLETED',?,0,'RUN','LIFECYCLE' FROM action a CROSS JOIN event e CROSS JOIN completed c
				    RETURNING action_id,run_id
				)
				INSERT INTO bms.calibration_detail (kind,run_id,action_id,ordinal,measurement_use_id,measurement_purpose)
				SELECT 'ACTION_MEASUREMENT',s.run_id,s.action_id,1,e.id,'FINAL_SNAPSHOT'
				FROM scope s CROSS JOIN evidence e
				""")) {
			var config = completion.configuration();
			boolean floatProcess = completion.evaluation().checkpoint() instanceof FloatChargeStageMonitor.Checkpoint;
			statement.setLong(1, process.id());
			statement.setLong(2, measurementId);
			statement.setObject(3, target(completion.evaluation().checkpoint(), false));
			statement.setObject(4, target(completion.evaluation().checkpoint(), true));
			statement.setObject(5, floatProcess ? config.effectiveFloatVoltageToleranceV() : null);
			statement.setObject(6, floatProcess ? config.floatCurrentMinA() : null);
			statement.setObject(7, floatProcess ? config.floatCurrentMaxA() : null);
			statement.setDouble(8, config.chargeCurrentLimitA());
			statement.setLong(9, command.calibrationEventId());
			statement.setLong(10, command.calibrationStageId());
			statement.setBoolean(11, boost);
			statement.setLong(12, command.calibrationEventId());
			statement.setBoolean(13, boost);
			statement.setObject(14, actor.id());
			statement.setLong(15, process.id());
			statement.setString(16, manualCompletionAssessment(completion.criteria()));
			if (statement.executeUpdate() != 1) throw new SQLException("Unable to commit R3 charge process completion");
		}
		return readR3Detail(connection, command.calibrationEventId());
	}

	/** Blocks the aggregate after the operator verifies that safety-triggered discharge current is zero. */
	public EventDetail confirmDischargeStopped(ConfirmDischargeStoppedCommand command, AuthenticatedPrincipal actor)
			throws SQLException {
		try (var connection = this.database.getConnection()) {
			return transaction(connection, c -> {
				if (this.database.usesR3Schema()) return confirmR3DischargeStopped(c, command, actor);
				var detail = loadDetail(c, command.calibrationEventId(), true);
				CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
				var stage = requireCurrentStage(detail, command.calibrationStageId());
				if (detail.event().eventType() != CalibrationEventType.INITIAL_BASELINE
						|| stage.type() != CalibrationStageType.DISCHARGE || stage.state() != StageState.ACTIVE) {
					throw new IllegalArgumentException("Only an active Initial Baseline discharge can confirm a safety stop");
				}
				var process = detail.processes().stream()
						.filter(value -> value.id() == command.calibrationProcessId()
								&& value.calibrationStageId() == stage.id()
								&& "CONTROLLED_DISCHARGE".equals(value.type()))
						.findFirst().orElseThrow(() -> new IllegalArgumentException("Controlled discharge process was not found"));
				if (process.state() != ProcessState.ACTIVE) {
					throw new IllegalArgumentException("Only the active controlled discharge can confirm a safety stop");
				}
				String safetyState;
				Double domainCurrentA;
				boolean currentFresh;
				try (var query = c.prepareStatement("""
					SELECT discharge.safety_state,runtime.last_domain_current_a,
						runtime.last_current_measured_at IS NOT NULL
						AND runtime.last_current_measured_at > now()-(? * interval '1 second')
					FROM bms.calibration_discharge_runtime discharge
					JOIN bms.calibration_runtime runtime
						ON runtime.calibration_process_id=discharge.calibration_process_id
						AND runtime.attempt_number=discharge.attempt_number
					WHERE discharge.calibration_process_id=? AND discharge.attempt_number=?
					FOR UPDATE OF discharge,runtime
					""")) {
					query.setInt(1, detail.configuration().snapshotFreshnessSeconds());
					query.setLong(2, process.id());
					query.setInt(3, process.attemptNumber());
					try (var result = query.executeQuery()) {
						if (!result.next()) throw new IllegalArgumentException("Discharge runtime was not found");
						safetyState = result.getString(1);
						domainCurrentA = number(result, 2);
						currentFresh = result.getBoolean(3);
					}
				}
				if (!"LATCHED".equals(safetyState)) {
					throw new IllegalArgumentException("Discharge safety state is not LATCHED");
				}
				if (!currentFresh) throw new IllegalArgumentException("Latest discharge current is stale");
				if (domainCurrentA == null || !Double.isFinite(domainCurrentA)
						|| Math.abs(domainCurrentA) > detail.configuration().currentDeadbandA()) {
					throw new IllegalArgumentException("Stop the discharge load and wait for near-zero current before confirming");
				}
				try (var update = c.prepareStatement("""
					UPDATE bms.calibration_discharge_runtime SET safety_state='STOP_CONFIRMED',updated_at=now()
					WHERE calibration_process_id=? AND attempt_number=? AND safety_state='LATCHED'
					""")) {
					update.setLong(1, process.id());
					update.setInt(2, process.attemptNumber());
					if (update.executeUpdate() != 1) throw new IllegalStateException("Discharge safety state changed concurrently");
				}
				try(var update=c.prepareStatement("UPDATE bms.calibration_discharge_checkpoint checkpoint SET safety_state='STOP_CONFIRMED' FROM bms.calibration_runtime runtime WHERE checkpoint.runtime_id=runtime.id AND runtime.calibration_process_id=? AND runtime.attempt_number=?")){
					update.setLong(1,process.id());update.setInt(2,process.attemptNumber());update.executeUpdate();
				}
				var safetyProperties=new JsonObject();safetyProperties.addProperty("safetyState","STOP_CONFIRMED");
				CalibrationStageSettingsRepository.merge(c,stage.id(),safetyProperties);
				var blockers = new JsonArray();
				blockers.add("SAFETY_FLOOR_REACHED");
				try (var update = c.prepareStatement("""
					UPDATE bms.calibration_process SET state='BLOCKED',updated_at=now()
					WHERE id=? AND attempt_number=? AND state='ACTIVE'
					""")) {
					update.setLong(1, process.id());
					update.setInt(2, process.attemptNumber());
					if (update.executeUpdate() != 1) throw new IllegalStateException("Calibration process changed concurrently");
				}
				try(var update=c.prepareStatement("UPDATE bms.calibration_stage SET state='BLOCKED',blocker_code='SAFETY_FLOOR_REACHED',updated_at=now() WHERE id=? AND state='ACTIVE'")){
					update.setLong(1,stage.id());if(update.executeUpdate()!=1)throw new IllegalStateException("Calibration stage changed concurrently");
				}
				CalibrationListsRepository.writeStageBlockers(c,stage.id(),List.of("SAFETY_FLOOR_REACHED"));
				long version = detail.event().eventVersion() + 1;
				try(var update=c.prepareStatement("UPDATE bms.calibration_event SET status='BLOCKED',event_version=?,updated_at=now() WHERE id=?")){
					update.setLong(1,version);update.setLong(2,detail.event().id());update.executeUpdate();
				}
				CalibrationListsRepository.writeEventBlockers(c,detail.event().id(),List.of("SAFETY_FLOOR_REACHED"));
				appendProcessTransition(c, detail.event().id(), stage.id(), process.id(), "ACTIVE", "BLOCKED",
						"CONFIRM_DISCHARGE_STOPPED", "SAFETY_FLOOR_REACHED", actor, version);
				var evidence = new JsonObject();
				evidence.addProperty("calibrationProcessId", process.id());
				evidence.addProperty("domainCurrentA", domainCurrentA);
				appendTransition(c, detail.event().id(), stage.id(), "ACTIVE", "BLOCKED",
						"CONFIRM_DISCHARGE_STOPPED", "SAFETY_FLOOR_REACHED", actor, version, 0, evidence);
				return loadDetail(c, detail.event().id(), false);
			});
		}
	}

	private EventDetail confirmR3DischargeStopped(Connection c, ConfirmDischargeStoppedCommand command,
			AuthenticatedPrincipal actor) throws SQLException {
		try (var lock = c.prepareStatement("SELECT id FROM bms.calibration_event WHERE id=? FOR UPDATE")) {
			lock.setLong(1, command.calibrationEventId());
			try (var row = lock.executeQuery()) {
				if (!row.next()) throw new IllegalArgumentException("Calibration event was not found");
			}
		}
		var detail = readR3Detail(c, command.calibrationEventId());
		CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
		var stage = requireCurrentStage(detail, command.calibrationStageId());
		if (stage.type() != CalibrationStageType.DISCHARGE || stage.state() != StageState.ACTIVE
				|| detail.event().status() != EventStatus.ACTIVE) {
			throw new IllegalArgumentException("Only an active discharge can confirm a safety stop");
		}
		// Read the current publication as well as the persisted checkpoint. A new
		// failed acquisition can leave the last accepted checkpoint unchanged.
		var config = detail.configuration();
		io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot snapshot;
		try {
			BmsStringCalculator calculator = this.componentManager.getComponent("ctrlBmsHuasuCalc-" + config.stringKey());
			snapshot = calculator.latestSnapshot();
		} catch (io.openems.common.exceptions.OpenemsError.OpenemsNamedException unavailable) {
			throw new IllegalArgumentException("Wait for a fresh current reading", unavailable);
		}
		if (snapshot == null) throw new IllegalArgumentException("Wait for a fresh current reading");
		var measurement = CalibrationMeasurement.fromSnapshot(snapshot, config);
		if (measurement.currentQuality() != io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.CurrentQuality.FRESH
				|| measurement.currentMeasuredAt() == null
				|| measurement.currentMeasuredAt() <= System.currentTimeMillis() - config.snapshotFreshnessSeconds() * 1000L
				|| measurement.domainCurrentA() == null || !Double.isFinite(measurement.domainCurrentA())
				|| Math.abs(measurement.domainCurrentA()) > config.currentDeadbandA()) {
			throw new IllegalArgumentException("Wait for a fresh near-zero current reading after a safety stop");
		}
		try (var q = c.prepareStatement("""
				WITH candidate AS (
				    SELECT r.id,sr.id AS stage_run_id FROM bms.calibration_event e
				    JOIN bms.calibration_run sr ON sr.id=e.current_stage_run_id
				    JOIN bms.calibration_step p ON p.parent_stage_id=sr.step_id
				    JOIN bms.calibration_run r ON r.id=p.current_run_id AND r.parent_stage_run_id=sr.id
				    JOIN bms.calibration_runtime rt ON rt.run_id=r.id
				    WHERE e.id=? AND p.id=? AND p.step_type='CONTROLLED_DISCHARGE' AND r.state='ACTIVE'
				        AND rt.safety_frozen_used_ah IS NOT NULL AND rt.safety_confirmed_action_id IS NULL
				        AND rt.quality='VALID' AND rt.accepted_current_measured_at > now()-(? * interval '1 second')
				        AND abs(rt.accepted_domain_current_a)<=?
				    FOR UPDATE OF r,rt
				), event AS (
				    UPDATE bms.calibration_event SET status='BLOCKED',event_version=event_version+1
				    WHERE id=? AND EXISTS (SELECT 1 FROM candidate) RETURNING id,event_version
				), audit AS (
				    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
				        actor_role_at_action,command_code,outcome,reason)
				    SELECT now(),'ACCOUNT',a.id,a.display_name,a.bms_role,'CONFIRM_DISCHARGE_STOPPED','SUCCESS',
				        'SAFETY_FLOOR_REACHED' FROM bms.account a CROSS JOIN event WHERE a.id=? AND a.enabled RETURNING id
				), scope AS (
				    INSERT INTO bms.calibration_action (action_id,event_id,step_id,run_id,event_action_order,
				        resulting_event_version,event_state_before,event_state_after,run_state_before,run_state_after,
				        safety_state_before,safety_state_after,scope_order,scope_kind,effect_kind)
				    SELECT a.id,e.id,?,p.id,(SELECT COALESCE(max(event_action_order),-1)+1
				        FROM bms.calibration_action WHERE event_id=e.id),e.event_version,'ACTIVE','BLOCKED',
				        'ACTIVE','BLOCKED','LATCHED','STOP_CONFIRMED',0,'RUN','LIFECYCLE'
				    FROM audit a CROSS JOIN event e CROSS JOIN candidate p RETURNING action_id,run_id
				), runs AS (
				    UPDATE bms.calibration_run r SET state='BLOCKED',execution_epoch=execution_epoch+1
				    FROM candidate p CROSS JOIN scope a WHERE r.id IN (p.id,p.stage_run_id)
				)
				UPDATE bms.calibration_runtime rt SET safety_confirmed_action_id=a.action_id
				FROM scope a WHERE rt.run_id=a.run_id
				""")) {
			q.setLong(1, command.calibrationEventId());
			q.setLong(2, command.calibrationProcessId());
			q.setInt(3, detail.configuration().snapshotFreshnessSeconds());
			q.setDouble(4, detail.configuration().currentDeadbandA());
			q.setLong(5, command.calibrationEventId());
			q.setObject(6, actor.id());
			q.setLong(7, command.calibrationProcessId());
			if (q.executeUpdate() != 1) {
				throw new IllegalArgumentException("Wait for a fresh near-zero current reading after a safety stop");
			}
		}
		return readR3Detail(c, command.calibrationEventId());
	}

	/**
	 * Stores the Initial Baseline demo acceleration on the Prerequisites stage.
	 * It is intentionally not part of the immutable equipment configuration: it
	 * affects test evaluation time only and is audit-recorded before any physical
	 * process can run.
	 */
	public EventDetail configureDemoTimeScale(ConfigureDemoTimeScaleCommand command, AuthenticatedPrincipal actor)
			throws SQLException {
		CalibrationDemoTimeScale.requireSupported(command.demoTimeScaleFactor());
		try (var connection = this.database.getConnection()) {
			return transaction(connection, c -> {
				if (this.database.usesR3Schema()) return configureR3DemoTimeScale(c, command, actor);
				var detail = loadDetail(c, command.calibrationEventId(), true);
				CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
				var stage = requireCurrentStage(detail, command.calibrationStageId());
				if (detail.event().eventType() != CalibrationEventType.INITIAL_BASELINE) {
					throw new IllegalArgumentException("demoTimeScaleFactor is supported only for Initial Baseline");
				}
				if (detail.event().closedAt() != null || stage.type() != CalibrationStageType.PREREQUISITES
						|| stage.state() != StageState.ACTIVE) {
					throw new IllegalArgumentException("demoTimeScaleFactor may be configured only on active Prerequisites");
				}
				if (detail.processes().stream().anyMatch(value -> value.state() != ProcessState.NOT_STARTED)) {
					throw new IllegalArgumentException("demoTimeScaleFactor is immutable after a physical process starts");
				}
				long version = detail.event().eventVersion() + 1;
				var demoSettings=new JsonObject();demoSettings.addProperty(CalibrationDemoTimeScale.STAGE_PROPERTY,command.demoTimeScaleFactor());
				CalibrationStageSettingsRepository.merge(c,stage.id(),demoSettings);
				try (var update = c.prepareStatement("UPDATE bms.calibration_event SET event_version=?,updated_at=now() WHERE id=?")) {
					update.setLong(1, version);
					update.setLong(2, detail.event().id());
					update.executeUpdate();
				}
				var controlled=detail.processes().stream().filter(value->"CONTROLLED_DISCHARGE".equals(value.type())&&value.state()==ProcessState.NOT_STARTED&&value.startedAt()==null).findFirst().orElseThrow(()->new IllegalStateException("Controlled discharge process was changed concurrently"));
				var samplingSettings=new JsonObject();samplingSettings.addProperty(CalibrationDischargeSampling.WALL_CLOCK_SECONDS_PROPERTY,CalibrationDischargeSampling.wallClockSeconds(command.demoTimeScaleFactor()));
				CalibrationProcessPolicyRepository.mergeCurrent(c,controlled.id(),samplingSettings);
				var audit = new JsonObject();
				audit.addProperty(CalibrationDemoTimeScale.STAGE_PROPERTY, command.demoTimeScaleFactor());
				audit.addProperty(CalibrationDischargeSampling.WALL_CLOCK_SECONDS_PROPERTY,
						CalibrationDischargeSampling.wallClockSeconds(command.demoTimeScaleFactor()));
				appendTransition(c, detail.event().id(), stage.id(), stage.state().name(), stage.state().name(),
						"CONFIGURE_DEMO_TIME_SCALE", null, actor, version, 0, audit);
				return loadDetail(c, detail.event().id(), false);
			});
		}
	}

	private static EventDetail configureR3DemoTimeScale(Connection c, ConfigureDemoTimeScaleCommand command,
			AuthenticatedPrincipal actor) throws SQLException {
		try (var lock = c.prepareStatement("SELECT id FROM bms.calibration_event WHERE id=? FOR UPDATE")) {
			lock.setLong(1, command.calibrationEventId());
			try (var row = lock.executeQuery()) {
				if (!row.next()) throw new IllegalArgumentException("Calibration event was not found");
			}
		}
		var detail = readR3Detail(c, command.calibrationEventId());
		CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
		var stage = requireCurrentStage(detail, command.calibrationStageId());
		if (detail.event().eventType() != CalibrationEventType.INITIAL_BASELINE
				|| detail.event().status() != EventStatus.ACTIVE || stage.type() != CalibrationStageType.PREREQUISITES
				|| stage.state() != StageState.ACTIVE) {
			throw new IllegalArgumentException("Demo speed can change only on active Initial Baseline Prerequisites");
		}
		try (var q = c.prepareStatement("""
				WITH current AS (
				    SELECT id,current_stage_run_id FROM bms.calibration_event WHERE id=?
				), updated AS (
				    UPDATE bms.calibration_run r SET demo_time_scale_factor=?
				    FROM current e WHERE r.id=e.current_stage_run_id RETURNING r.id,r.step_id
				), event AS (
				    UPDATE bms.calibration_event e SET event_version=event_version+1
				    WHERE e.id=? AND EXISTS (SELECT 1 FROM updated) RETURNING e.id,e.event_version
				), audit AS (
				    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
				        actor_role_at_action,command_code,outcome,reason)
				    SELECT now(),'ACCOUNT',a.id,a.display_name,a.bms_role,'CONFIGURE_DEMO_TIME_SCALE','SUCCESS',?
				    FROM bms.account a CROSS JOIN event WHERE a.id=? AND a.enabled RETURNING id
				)
				INSERT INTO bms.calibration_action (action_id,event_id,step_id,run_id,event_action_order,
				    resulting_event_version,run_state_before,run_state_after,scope_order,scope_kind,effect_kind)
				SELECT a.id,e.id,u.step_id,u.id,(SELECT COALESCE(max(event_action_order),-1)+1
				    FROM bms.calibration_action WHERE event_id=e.id),e.event_version,'ACTIVE','ACTIVE',0,'RUN','LIFECYCLE'
				FROM audit a CROSS JOIN event e CROSS JOIN updated u
				""")) {
			q.setLong(1, command.calibrationEventId());
			q.setInt(2, command.demoTimeScaleFactor());
			q.setLong(3, command.calibrationEventId());
			q.setString(4, Integer.toString(command.demoTimeScaleFactor()));
			q.setObject(5, actor.id());
			if (q.executeUpdate() != 1) throw new SQLException("Unable to save R3 demo speed");
		}
		return readR3Detail(c, command.calibrationEventId());
	}

	/**
	 * Stores the operator-selected safety floor on the controlled-discharge
	 * process. The immutable event snapshot keeps its creation-time default; event
	 * detail overlays this audited process policy until the process starts.
	 */
	public EventDetail configureDischargeSafetyFloor(ConfigureDischargeSafetyFloorCommand command,
			AuthenticatedPrincipal actor) throws SQLException {
		try (var connection = this.database.getConnection()) {
			return transaction(connection, c -> {
				if (this.database.usesR3Schema()) {
					return configureR3Discharge(c, command.calibrationEventId(), command.calibrationStageId(),
							command.expectedEventVersion(), command.safetyFloorVoltagePerCell(), null, actor);
				}
				var detail = loadDetail(c, command.calibrationEventId(), true);
				CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
				var stage = requireCurrentStage(detail, command.calibrationStageId());
				if (detail.event().eventType() != CalibrationEventType.INITIAL_BASELINE
						|| detail.event().closedAt() != null || stage.type() != CalibrationStageType.WAITING_FOR_LOAD
						|| stage.state() != StageState.ACTIVE) {
					throw new IllegalArgumentException(
							"Discharge safety floor may be configured only on active Waiting for Load");
				}
				var effective = detail.configuration()
						.withSafetyFloorVoltagePerCell(command.safetyFloorVoltagePerCell());
				var discharge = detail.processes().stream()
						.filter(value -> "CONTROLLED_DISCHARGE".equals(value.type()))
						.findFirst().orElseThrow(() -> new IllegalArgumentException("Controlled discharge process was not found"));
				if (discharge.state() != ProcessState.NOT_STARTED || discharge.startedAt() != null) {
					throw new IllegalArgumentException("Discharge safety floor is immutable after controlled discharge starts");
				}
				var safetySettings=new JsonObject();safetySettings.addProperty("safetyFloorVoltagePerCell",effective.safetyFloorVoltagePerCell());
				CalibrationProcessPolicyRepository.mergeCurrent(c,discharge.id(),safetySettings);
				long version = detail.event().eventVersion() + 1;
				try (var update = c.prepareStatement(
						"UPDATE bms.calibration_event SET event_version=?,updated_at=now() WHERE id=?")) {
					update.setLong(1, version);
					update.setLong(2, detail.event().id());
					if (update.executeUpdate() != 1) {
						throw new IllegalStateException("Calibration event was changed concurrently");
					}
				}
				var audit = new JsonObject();
				audit.addProperty("safetyFloorVoltagePerCell", effective.safetyFloorVoltagePerCell());
				audit.addProperty("cutoffVoltagePerCell", effective.cutoffVoltagePerCell());
				appendTransition(c, detail.event().id(), stage.id(), stage.state().name(), stage.state().name(),
						"CONFIGURE_DISCHARGE_SAFETY_FLOOR", null, actor, version, 0, audit);
				return loadDetail(c, detail.event().id(), false);
			});
		}
	}

	/**
	 * Stores the complete operator-selected controlled-discharge monitor policy.
	 * Both values remain mutable only while Waiting for Load is active and the
	 * controlled-discharge process has never started.
	 */
	public EventDetail configureDischargeMonitor(ConfigureDischargeMonitorCommand command,
			AuthenticatedPrincipal actor) throws SQLException {
		if (command.maxWrongCurrentDirectionSamples() <= 0) {
			throw new IllegalArgumentException(
					DischargeStageMonitor.MAX_WRONG_CURRENT_DIRECTION_SAMPLES_PROPERTY + " must be positive");
		}
		try (var connection = this.database.getConnection()) {
			return transaction(connection, c -> {
				if (this.database.usesR3Schema()) {
					return configureR3Discharge(c, command.calibrationEventId(), command.calibrationStageId(),
							command.expectedEventVersion(), command.safetyFloorVoltagePerCell(), command.maxWrongCurrentDirectionSamples(), actor);
				}
				var detail = loadDetail(c, command.calibrationEventId(), true);
				CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
				var stage = requireCurrentStage(detail, command.calibrationStageId());
				if (detail.event().eventType() != CalibrationEventType.INITIAL_BASELINE
						|| detail.event().closedAt() != null || stage.type() != CalibrationStageType.WAITING_FOR_LOAD
						|| stage.state() != StageState.ACTIVE) {
					throw new IllegalArgumentException(
							"Discharge monitor may be configured only on active Waiting for Load");
				}
				var effective = detail.configuration()
						.withSafetyFloorVoltagePerCell(command.safetyFloorVoltagePerCell());
				var discharge = detail.processes().stream()
						.filter(value -> "CONTROLLED_DISCHARGE".equals(value.type()))
						.findFirst().orElseThrow(
								() -> new IllegalArgumentException("Controlled discharge process was not found"));
				if (discharge.state() != ProcessState.NOT_STARTED || discharge.startedAt() != null) {
					throw new IllegalArgumentException("Discharge monitor is immutable after controlled discharge starts");
				}
				var monitorSettings=new JsonObject();monitorSettings.addProperty("safetyFloorVoltagePerCell",effective.safetyFloorVoltagePerCell());
				monitorSettings.addProperty(DischargeStageMonitor.MAX_WRONG_CURRENT_DIRECTION_SAMPLES_PROPERTY,command.maxWrongCurrentDirectionSamples());
				CalibrationProcessPolicyRepository.mergeCurrent(c,discharge.id(),monitorSettings);
				long version = detail.event().eventVersion() + 1;
				try (var update = c.prepareStatement(
						"UPDATE bms.calibration_event SET event_version=?,updated_at=now() WHERE id=?")) {
					update.setLong(1, version);
					update.setLong(2, detail.event().id());
					if (update.executeUpdate() != 1) {
						throw new IllegalStateException("Calibration event was changed concurrently");
					}
				}
				var audit = new JsonObject();
				audit.addProperty("safetyFloorVoltagePerCell", effective.safetyFloorVoltagePerCell());
				audit.addProperty("cutoffVoltagePerCell", effective.cutoffVoltagePerCell());
				audit.addProperty(DischargeStageMonitor.MAX_WRONG_CURRENT_DIRECTION_SAMPLES_PROPERTY,
						command.maxWrongCurrentDirectionSamples());
				appendTransition(c, detail.event().id(), stage.id(), stage.state().name(), stage.state().name(),
						"CONFIGURE_DISCHARGE_MONITOR", null, actor, version, 0, audit);
				return loadDetail(c, detail.event().id(), false);
			});
		}
	}

	private static EventDetail configureR3Discharge(Connection c, long eventId, long stageId, long version,
			double floor, Integer maxWrongSamples, AuthenticatedPrincipal actor) throws SQLException {
		try (var lock = c.prepareStatement("SELECT id FROM bms.calibration_event WHERE id=? FOR UPDATE")) {
			lock.setLong(1, eventId);
			try (var row = lock.executeQuery()) {
				if (!row.next()) throw new IllegalArgumentException("Calibration event was not found");
			}
		}
		var detail = readR3Detail(c, eventId);
		CalibrationCommandValidator.requireVersion(detail, version);
		var stage = requireCurrentStage(detail, stageId);
		if (stage.type() != CalibrationStageType.WAITING_FOR_LOAD || stage.state() != StageState.ACTIVE
				|| detail.event().status() != EventStatus.ACTIVE) {
			throw new IllegalArgumentException("Discharge monitor may be configured only on active Waiting for Load");
		}
		detail.configuration().withSafetyFloorVoltagePerCell(floor);
		try (var q = c.prepareStatement("""
				WITH prior AS (
				    SELECT p.id,p.policy_safety_floor_cell_v,p.policy_max_wrong_direction_samples,p.policy_epoch
				    FROM bms.calibration_step p JOIN bms.calibration_step s ON s.id=p.parent_stage_id
				    WHERE s.event_id=? AND p.step_type='CONTROLLED_DISCHARGE' AND p.current_run_id IS NULL
				    FOR UPDATE OF p
				), updated AS (
				    UPDATE bms.calibration_step p SET policy_safety_floor_cell_v=?,
				        policy_max_wrong_direction_samples=COALESCE(?,old.policy_max_wrong_direction_samples),
				        policy_epoch=COALESCE(old.policy_epoch,1)+1
				    FROM prior old WHERE old.id=p.id RETURNING p.*
				), event AS (
				    UPDATE bms.calibration_event SET event_version=event_version+1
				    WHERE id=? AND EXISTS (SELECT 1 FROM updated)
				    RETURNING id,event_version,safety_floor_cell_v
				), audit AS (
				    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
				        actor_role_at_action,command_code,outcome)
				    SELECT now(),'ACCOUNT',a.id,a.display_name,a.bms_role,?,'SUCCESS'
				    FROM bms.account a CROSS JOIN event WHERE a.id=? AND a.enabled RETURNING id
				)
				INSERT INTO bms.calibration_action (action_id,event_id,step_id,event_action_order,
				    resulting_event_version,scope_order,scope_kind,effect_kind,epoch_before,epoch_after,
				    before_policy_safety_floor_cell_v,after_policy_safety_floor_cell_v,
				    before_policy_max_wrong_direction_samples,after_policy_max_wrong_direction_samples)
				SELECT a.id,e.id,u.id,(SELECT COALESCE(max(event_action_order),-1)+1 FROM bms.calibration_action
				    WHERE event_id=e.id),e.event_version,0,'STEP','POLICY',COALESCE(p.policy_epoch,1),u.policy_epoch,
				    COALESCE(p.policy_safety_floor_cell_v,e.safety_floor_cell_v),u.policy_safety_floor_cell_v,
				    COALESCE(p.policy_max_wrong_direction_samples,?),COALESCE(u.policy_max_wrong_direction_samples,?)
				FROM audit a CROSS JOIN event e CROSS JOIN updated u JOIN prior p ON p.id=u.id
				""")) {
			q.setLong(1, eventId);
			q.setDouble(2, floor);
			q.setObject(3, maxWrongSamples);
			q.setLong(4, eventId);
			q.setString(5, maxWrongSamples == null ? "CONFIGURE_DISCHARGE_SAFETY_FLOOR" : "CONFIGURE_DISCHARGE_MONITOR");
			q.setObject(6, actor.id());
			q.setInt(7, DischargeStageMonitor.DEFAULT_MAX_WRONG_CURRENT_DIRECTION_SAMPLES);
			q.setInt(8, DischargeStageMonitor.DEFAULT_MAX_WRONG_CURRENT_DIRECTION_SAMPLES);
			if (q.executeUpdate() != 1) throw new IllegalArgumentException("Discharge monitor is locked after discharge starts");
		}
		return readR3Detail(c, eventId);
	}

	/**
	 * Persists the operator-selected Float observation policy before Stage 2 begins.
	 * The immutable equipment snapshot is intentionally not rewritten: the exact
	 * policy lives with each affected process and is recorded in the transition audit.
	 */
	public EventDetail configureFloatStablePolicy(ConfigureFloatStablePolicyCommand command,
			AuthenticatedPrincipal actor) throws SQLException {
		try (var connection = this.database.getConnection()) {
			return transaction(connection, c -> {
				if (this.database.usesR3Schema()) return configureR3Float(c, command, actor);
				var detail = loadDetail(c, command.calibrationEventId(), true);
				CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
				var stage = requireCurrentStage(detail, command.calibrationStageId());
				if (detail.event().eventType() != CalibrationEventType.INITIAL_BASELINE
						|| detail.event().closedAt() != null || stage.type() != CalibrationStageType.INITIAL_CHARGE
						|| stage.state() != StageState.ACTIVE) {
					throw new IllegalArgumentException(
							"Float stable policy may be configured only on active Initial Charge");
				}
				var stageProcesses = detail.processes().stream()
						.filter(process -> process.calibrationStageId() == stage.id()).toList();
				if (stageProcesses.isEmpty() || stageProcesses.stream()
						.anyMatch(process -> process.state() != ProcessState.NOT_STARTED)) {
					throw new IllegalArgumentException("Float stable policy is immutable after Initial Charge starts");
				}
				var effectiveConfiguration = detail.configuration().withFloatStablePolicy(
						command.floatStableDurationMinutes(), command.floatVoltageToleranceV(), command.floatCurrentMinA(),
						command.floatCurrentMaxA());
				var affected = detail.processes().stream().filter(CalibrationEventStore::hasFloatStablePolicy).toList();
				if (affected.isEmpty() || affected.stream().anyMatch(process -> process.state() != ProcessState.NOT_STARTED)) {
					throw new IllegalArgumentException("Float stable policy is immutable after a charge process starts");
				}
				for(var process:affected){var properties=process.configuration().getAsJsonObject().deepCopy();applyFloatStablePolicy(properties,effectiveConfiguration);CalibrationProcessPolicyRepository.replaceCurrent(c,process.id(),properties);}
				long version = detail.event().eventVersion() + 1;
				try (var update = c.prepareStatement("UPDATE bms.calibration_event SET event_version=?,updated_at=now() WHERE id=?")) {
					update.setLong(1, version);
					update.setLong(2, detail.event().id());
					if (update.executeUpdate() != 1) throw new IllegalStateException("Calibration event was changed concurrently");
				}
				var audit = new JsonObject();
				audit.addProperty("floatStableDurationMinutes", command.floatStableDurationMinutes());
				audit.addProperty("floatVoltageToleranceV", command.floatVoltageToleranceV());
				audit.addProperty("floatCurrentMinA", command.floatCurrentMinA());
				audit.addProperty("floatCurrentMaxA", command.floatCurrentMaxA());
				appendTransition(c, detail.event().id(), stage.id(), stage.state().name(), stage.state().name(),
						"CONFIGURE_FLOAT_STABLE_POLICY", null, actor, version, 0, audit);
				return loadDetail(c, detail.event().id(), false);
			});
		}
	}

	private static EventDetail configureR3Float(Connection c, ConfigureFloatStablePolicyCommand command,
			AuthenticatedPrincipal actor) throws SQLException {
		try (var lock = c.prepareStatement("SELECT id FROM bms.calibration_event WHERE id=? FOR UPDATE")) {
			lock.setLong(1, command.calibrationEventId());
			try (var row = lock.executeQuery()) {
				if (!row.next()) throw new IllegalArgumentException("Calibration event was not found");
			}
		}
		var detail = readR3Detail(c, command.calibrationEventId());
		CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
		var stage = requireCurrentStage(detail, command.calibrationStageId());
		if (stage.type() != CalibrationStageType.INITIAL_CHARGE || stage.state() != StageState.ACTIVE
				|| detail.event().eventType() != CalibrationEventType.INITIAL_BASELINE
				|| detail.event().status() != EventStatus.ACTIVE
				|| detail.processes().stream().filter(CalibrationEventStore::hasFloatStablePolicy)
						.anyMatch(process -> process.state() != ProcessState.NOT_STARTED)) {
			throw new IllegalArgumentException("Float policy can change only before Initial Charge starts");
		}
		var next = detail.configuration().withFloatStablePolicy(command.floatStableDurationMinutes(),
				command.floatVoltageToleranceV(), command.floatCurrentMinA(), command.floatCurrentMaxA());
		try (var q = c.prepareStatement("""
				WITH prior AS (
				    SELECT id,event_version,float_stable_minutes,float_tolerance_string_v,float_current_min_a,float_current_max_a
				    FROM bms.calibration_event WHERE id=?
				), event AS (
				    UPDATE bms.calibration_event e SET event_version=e.event_version+1,float_stable_minutes=?,
				        float_tolerance_string_v=?,float_current_min_a=?,float_current_max_a=?
				    FROM prior p WHERE e.id=p.id RETURNING e.*
				), audit AS (
				    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
				        actor_role_at_action,command_code,outcome)
				    SELECT now(),'ACCOUNT',a.id,a.display_name,a.bms_role,'CONFIGURE_FLOAT_STABLE_POLICY','SUCCESS'
				    FROM bms.account a CROSS JOIN event WHERE a.id=? AND a.enabled RETURNING id
				)
				INSERT INTO bms.calibration_action (action_id,event_id,step_id,event_action_order,
				    resulting_event_version,scope_order,scope_kind,effect_kind,
				    before_policy_float_stable_minutes,after_policy_float_stable_minutes,
				    before_policy_float_tolerance_string_v,after_policy_float_tolerance_string_v,
				    before_policy_float_min_a,after_policy_float_min_a,before_policy_float_max_a,after_policy_float_max_a)
				SELECT a.id,e.id,?,(SELECT COALESCE(max(event_action_order),-1)+1 FROM bms.calibration_action
				    WHERE event_id=e.id),e.event_version,0,'STEP','POLICY',p.float_stable_minutes,e.float_stable_minutes,
				    p.float_tolerance_string_v,e.float_tolerance_string_v,p.float_current_min_a,e.float_current_min_a,
				    p.float_current_max_a,e.float_current_max_a
				FROM audit a CROSS JOIN event e JOIN prior p ON p.id=e.id
				""")) {
			q.setLong(1, command.calibrationEventId());
			q.setInt(2, next.floatStableDurationMinutes());
			q.setDouble(3, next.floatVoltageToleranceV());
			q.setDouble(4, next.floatCurrentMinA());
			q.setDouble(5, next.floatCurrentMaxA());
			q.setObject(6, actor.id());
			q.setLong(7, stage.id());
			if (q.executeUpdate() != 1) throw new SQLException("Unable to save R3 Float policy");
		}
		return readR3Detail(c, command.calibrationEventId());
	}

	/** Changes only the current active Float process and restarts its stable window. */
	public EventDetail configureActiveFloatCurrentRange(ConfigureActiveFloatCurrentRangeCommand command,
			AuthenticatedPrincipal actor) throws SQLException {
		try (var connection = this.database.getConnection()) {
			return transaction(connection, c -> {
				if (this.database.usesR3Schema()) {
					return updateR3ActivePolicy(c, command.calibrationEventId(), command.calibrationStageId(),
							command.calibrationProcessId(), command.processAttemptNumber(), command.expectedEventVersion(),
							command.floatCurrentMinA(), command.floatCurrentMaxA(), null, requirePolicyReason(command.reason()), actor);
				}
				var detail = loadDetail(c, command.calibrationEventId(), true);
				CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
				var stage = requireCurrentStage(detail, command.calibrationStageId());
				var reason = requirePolicyReason(command.reason());
				detail.configuration().withFloatStablePolicy(detail.configuration().floatStableDurationMinutes(),
						detail.configuration().floatVoltageToleranceV(), command.floatCurrentMinA(),
						command.floatCurrentMaxA());
				var process = requireActivePolicyProcess(detail, stage, command.calibrationProcessId(),
						command.processAttemptNumber(), Set.of("FLOAT_SETTLEMENT_TO_VFLOAT",
								"RECOVERY_FLOAT_STABILIZATION"));
				var applied = process.configuration().getAsJsonObject().deepCopy();
				int revision = policyRevision(applied) + 1;
				applied.addProperty("floatCurrentMinA", command.floatCurrentMinA());
				applied.addProperty("floatCurrentMaxA", command.floatCurrentMaxA());
				applied.addProperty("policyRevision", revision);
				updateActiveProcessPolicy(c, process, applied);
				try (var reset = c.prepareStatement("""
					UPDATE bms.calibration_runtime SET float_stable_since_millis=NULL,
						float_stable_duration_millis=0,float_sample_count=0,float_max_float_current_a=0,float_invalid_window=false,float_result='DATA_INVALID'
					WHERE monitor_kind='FLOAT' AND calibration_process_id=? AND attempt_number=?
					""")) {
					reset.setLong(1,process.id());reset.setInt(2,process.attemptNumber());reset.executeUpdate();
				}
				return finishPolicyUpdate(c, detail, stage, process, actor, reason, revision, applied,
						"UPDATE_ACTIVE_FLOAT_POLICY", true);
			});
		}
	}

	/** Changes only the current active Voc process; the unchanged runtime identity forces a new snapshot. */
	public EventDetail configureActiveVocDeadband(ConfigureActiveVocDeadbandCommand command,
			AuthenticatedPrincipal actor) throws SQLException {
		if (!Double.isFinite(command.vocCurrentDeadbandA()) || command.vocCurrentDeadbandA() < 0) {
			throw new IllegalArgumentException("vocCurrentDeadbandA must be finite and non-negative");
		}
		try (var connection = this.database.getConnection()) {
			return transaction(connection, c -> {
				if (this.database.usesR3Schema()) {
					return updateR3ActivePolicy(c, command.calibrationEventId(), command.calibrationStageId(),
							command.calibrationProcessId(), command.processAttemptNumber(), command.expectedEventVersion(),
							null, null, command.vocCurrentDeadbandA(), requirePolicyReason(command.reason()), actor);
				}
				var detail = loadDetail(c, command.calibrationEventId(), true);
				CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
				var stage = requireCurrentStage(detail, command.calibrationStageId());
				var reason = requirePolicyReason(command.reason());
				var process = requireActivePolicyProcess(detail, stage, command.calibrationProcessId(),
						command.processAttemptNumber(), Set.of("VOC_BASELINE_CAPTURE"));
				var applied = process.configuration().getAsJsonObject().deepCopy();
				int revision = policyRevision(applied) + 1;
				applied.addProperty("vocCurrentDeadbandA", command.vocCurrentDeadbandA());
				applied.addProperty("policyRevision", revision);
				updateActiveProcessPolicy(c, process, applied);
				return finishPolicyUpdate(c, detail, stage, process, actor, reason, revision, applied,
						"UPDATE_ACTIVE_VOC_POLICY", false);
			});
		}
	}

	private static EventDetail updateR3ActivePolicy(Connection c, long eventId, long stageId, long processId,
			int attempt, long version, Double floatMin, Double floatMax, Double vocDeadband, String reason,
			AuthenticatedPrincipal actor) throws SQLException {
		boolean floatPolicy = vocDeadband == null;
		try (var lock = c.prepareStatement("SELECT id FROM bms.calibration_event WHERE id=? FOR UPDATE")) {
			lock.setLong(1, eventId);
			try (var row = lock.executeQuery()) {
				if (!row.next()) throw new IllegalArgumentException("Calibration event was not found");
			}
		}
		var detail = readR3Detail(c, eventId);
		CalibrationCommandValidator.requireVersion(detail, version);
		var stage = requireCurrentStage(detail, stageId);
		requireActivePolicyProcess(detail, stage, processId, attempt, floatPolicy
				? Set.of("FLOAT_SETTLEMENT_TO_VFLOAT", "RECOVERY_FLOAT_STABILIZATION") : Set.of("VOC_BASELINE_CAPTURE"));
		var config = detail.configuration();
		if (floatPolicy) config.withFloatStablePolicy(config.floatStableDurationMinutes(),
				config.floatVoltageToleranceV(), floatMin, floatMax);
		try (var q = c.prepareStatement("""
				WITH prior AS (
				    SELECT r.* FROM bms.calibration_step p JOIN bms.calibration_run r ON r.id=p.current_run_id
				    WHERE p.id=? AND r.state='ACTIVE' AND r.attempt_number=? FOR UPDATE OF r
				), updated AS (
				    UPDATE bms.calibration_run r SET policy_epoch=COALESCE(p.policy_epoch,1)+1,
				        execution_epoch=r.execution_epoch+1,
				        policy_float_min_a=COALESCE(?,p.policy_float_min_a),
				        policy_float_max_a=COALESCE(?,p.policy_float_max_a),
				        policy_voc_deadband_a=COALESCE(?,p.policy_voc_deadband_a)
				    FROM prior p WHERE r.id=p.id RETURNING r.*
				), reset AS (
				    UPDATE bms.calibration_runtime rt SET float_stable_since=NULL,float_stable_duration_ms=0,
				        float_sample_count=0,float_max_float_current_a=0,float_invalid_window=false,
				        float_result='DATA_INVALID',recommendation='CONTINUE',execution_epoch=u.execution_epoch
				    FROM updated u WHERE rt.run_id=u.id AND ?
				), event AS (
				    UPDATE bms.calibration_event SET event_version=event_version+1
				    WHERE id=? AND EXISTS (SELECT 1 FROM updated) RETURNING id,event_version
				), audit AS (
				    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
				        actor_role_at_action,command_code,outcome,reason)
				    SELECT now(),'ACCOUNT',a.id,a.display_name,a.bms_role,?,'SUCCESS',?
				    FROM bms.account a CROSS JOIN event WHERE a.id=? AND a.enabled RETURNING id
				)
				INSERT INTO bms.calibration_action (action_id,event_id,step_id,run_id,event_action_order,
				    resulting_event_version,scope_order,scope_kind,effect_kind,epoch_before,epoch_after,reset_window,
				    before_policy_float_min_a,after_policy_float_min_a,before_policy_float_max_a,after_policy_float_max_a,
				    before_policy_voc_deadband_a,after_policy_voc_deadband_a)
				SELECT a.id,e.id,u.step_id,u.id,(SELECT COALESCE(max(event_action_order),-1)+1
				    FROM bms.calibration_action WHERE event_id=e.id),e.event_version,0,'RUN','POLICY',
				    COALESCE(p.policy_epoch,1),u.policy_epoch,?,
				    p.policy_float_min_a,u.policy_float_min_a,p.policy_float_max_a,u.policy_float_max_a,
				    p.policy_voc_deadband_a,u.policy_voc_deadband_a
				FROM audit a CROSS JOIN event e CROSS JOIN updated u JOIN prior p ON p.id=u.id
				""")) {
			q.setLong(1, processId);
			q.setInt(2, attempt);
			q.setObject(3, floatMin);
			q.setObject(4, floatMax);
			q.setObject(5, vocDeadband);
			q.setBoolean(6, floatPolicy);
			q.setLong(7, eventId);
			q.setString(8, floatPolicy ? "UPDATE_ACTIVE_FLOAT_POLICY" : "UPDATE_ACTIVE_VOC_POLICY");
			q.setString(9, reason);
			q.setObject(10, actor.id());
			q.setBoolean(11, floatPolicy);
			if (q.executeUpdate() != 1) throw new SQLException("Unable to save the active R3 policy");
		}
		return readR3Detail(c, eventId);
	}

	private static Process requireActivePolicyProcess(EventDetail detail, Stage stage, long processId,
			int attemptNumber, Set<String> allowedTypes) {
		if (detail.event().closedAt() != null || stage.state() != StageState.ACTIVE) {
			throw new IllegalArgumentException("Policy can be changed only on the current active stage");
		}
		var process = detail.processes().stream().filter(value -> value.id() == processId
				&& value.calibrationStageId() == stage.id()).findFirst()
				.orElseThrow(() -> new IllegalArgumentException("Calibration process was not found"));
		if (process.state() != ProcessState.ACTIVE || process.attemptNumber() != attemptNumber
				|| !allowedTypes.contains(process.type())) {
			throw new IllegalArgumentException("Policy can be changed only on the exact active process attempt");
		}
		return process;
	}

	private static String requirePolicyReason(String value) {
		var result = trimToNull(value);
		if (result == null) throw new IllegalArgumentException("A reason is required to change an active process policy");
		if (result.length() > 512) throw new IllegalArgumentException("Policy-change reason must not exceed 512 characters");
		return result;
	}

	private static int policyRevision(JsonObject properties) {
		var value = properties.get("policyRevision");
		return value == null || value.isJsonNull() ? 1 : Math.max(1, value.getAsInt());
	}

	private static void updateActiveProcessPolicy(Connection connection, Process process, JsonObject applied)
			throws SQLException {
		try(var guard=connection.prepareStatement("SELECT 1 FROM bms.calibration_process WHERE id=? AND attempt_number=? AND state='ACTIVE' FOR UPDATE")){
			guard.setLong(1,process.id());guard.setInt(2,process.attemptNumber());try(var row=guard.executeQuery()){if(!row.next())throw new IllegalStateException("Calibration process was changed concurrently");}
		}
		CalibrationProcessPolicyRepository.replaceCurrent(connection,process.id(),applied);
	}

	private static EventDetail finishPolicyUpdate(Connection connection, EventDetail detail, Stage stage,
			Process process, AuthenticatedPrincipal actor, String reason, int revision, JsonObject applied,
			String action, boolean stableWindowReset) throws SQLException {
		long version = detail.event().eventVersion() + 1;
		try (var update = connection.prepareStatement(
				"UPDATE bms.calibration_event SET event_version=?,updated_at=now() WHERE id=?")) {
			update.setLong(1, version); update.setLong(2, detail.event().id());
			if (update.executeUpdate() != 1) throw new IllegalStateException("Calibration event was changed concurrently");
		}
		var evidence = new JsonObject();
		evidence.addProperty("processType", process.type());
		evidence.addProperty("attemptNumber", process.attemptNumber());
		evidence.addProperty("policyRevision", revision);
		evidence.add("appliedPolicy", applied.deepCopy());
		evidence.addProperty("stableWindowReset", stableWindowReset);
		appendProcessTransition(connection, detail.event().id(), stage.id(), process.id(), "ACTIVE", "ACTIVE",
				action, reason, actor, version, evidence);
		appendTransition(connection, detail.event().id(), stage.id(), "ACTIVE", "ACTIVE", action, reason, actor,
				version, 0, evidence);
		return loadDetail(connection, detail.event().id(), false);
	}

	private record DraftStringVersion(long id, int cells, double ratedCapacityAh, double cutoffVoltage,
			double floatVoltage, double boostVoltage, Double floatTolerance, Double boostTolerance) {
	}

	private static DraftStringVersion currentStringVersion(Connection connection, UUID stringId) throws SQLException {
		return currentStringVersion(connection, stringId, false);
	}

	private static DraftStringVersion currentStringVersion(Connection connection, UUID stringId, boolean r3)
			throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT v.id,v.cell_count,v.capacity_ah,v.cutoff_voltage,v.float_voltage,v.boost_voltage,
					v.float_voltage_tolerance_v,v.boost_voltage_tolerance_v
				FROM %s s JOIN bms.battery_string_config_version v
					ON v.string_id=s.id AND v.id=s.current_config_version_id
				WHERE s.id=? AND s.config_present
				""".formatted(r3 ? "bms.battery_string" : "bms.bms_string"))) {
			query.setObject(1, stringId);
			try (var row = query.executeQuery()) {
				if (!row.next()) return null;
				return new DraftStringVersion(row.getLong(1), row.getInt(2), row.getDouble(3), row.getDouble(4),
						row.getDouble(5), row.getDouble(6), number(row, 7), number(row, 8));
			}
		}
	}

	private static CalibrationEventConfiguration applyStringVersion(CalibrationEventConfiguration draft,
			DraftStringVersion version) {
		var values = GSON.toJsonTree(draft).getAsJsonObject();
		values.addProperty("cellCount", version.cells());
		values.addProperty("ratedCapacityAh", version.ratedCapacityAh());
		if (draft.referenceBaselineAh() == null) {
			values.addProperty("capacityReferenceAh", version.ratedCapacityAh());
		}
		if (draft.eventType() != CalibrationEventType.INITIAL_BASELINE) {
			values.addProperty("cutoffVoltagePerCell", version.cutoffVoltage());
		}
		values.addProperty("floatVoltagePerCell", version.floatVoltage());
		values.addProperty("boostVoltagePerCell", version.boostVoltage());
		values.addProperty("floatVoltageTolerancePerCellV", version.floatTolerance());
		values.addProperty("boostVoltageTolerancePerCellV", version.boostTolerance());
		try {
			return GSON.fromJson(values, CalibrationEventConfiguration.class);
		} catch (RuntimeException error) {
			if (!(error.getCause() instanceof IllegalArgumentException invalid)) throw error;
			throw new IllegalArgumentException("Current string configuration cannot start calibration: "
					+ invalid.getMessage(), invalid);
		}
	}

	private static void freezeDraftStringConfiguration(Connection connection, EventDetail detail) throws SQLException {
		var version = currentStringVersion(connection, detail.event().stringId());
		if (version == null) {
			try (var query = connection.prepareStatement("SELECT config_present FROM bms.bms_string WHERE id=?")) {
				query.setObject(1, detail.event().stringId());
				try (var row = query.executeQuery()) {
					if (!row.next() || !row.getBoolean(1)) {
						throw new IllegalArgumentException("The draft string is no longer configured.");
					}
				}
			}
			// Older persisted configurations may not have passed through string reconciliation yet.
			return;
		}
		var configuration = applyStringVersion(detail.configuration(), version);
		try (var setting = connection.prepareStatement("SELECT set_config('bms.calibration.start_draft_event_id', ?, true)")) {
			setting.setString(1, Long.toString(detail.event().id()));
			setting.execute();
		}
		try (var update = connection.prepareStatement("""
				UPDATE bms.calibration_event_configuration SET string_config_version_id=?,cell_count=?,
					rated_capacity_ah=?,capacity_basis_ah=?,cutoff_cell_voltage_v=?,float_cell_voltage_v=?,
					boost_cell_voltage_v=?,float_voltage_tolerance_per_cell_v=?,boost_voltage_tolerance_per_cell_v=?
				WHERE event_id=?
				""")) {
			update.setLong(1, version.id());
			update.setInt(2, configuration.cellCount());
			update.setDouble(3, configuration.ratedCapacityAh());
			update.setDouble(4, configuration.capacityReferenceAh());
			update.setDouble(5, configuration.cutoffVoltagePerCell());
			update.setDouble(6, configuration.floatVoltagePerCell());
			update.setDouble(7, configuration.boostVoltagePerCell());
			update.setObject(8, configuration.floatVoltageTolerancePerCellV());
			update.setObject(9, configuration.boostVoltageTolerancePerCellV());
			update.setLong(10, detail.event().id());
			update.executeUpdate();
		}
	}

	private static EventDetail prepareStages(Connection connection, EventDetail detail) throws SQLException {
		var eventType = detail.event().eventType();
		var expected = CalibrationProcessDefinition.stages(eventType);
		if (detail.stages().isEmpty()) {
			insertStages(connection, detail.event().id(), eventType, expected, detail.configuration());
			return loadDetail(connection, detail.event().id(), false);
		}
		if (detail.stages().size() != expected.size()) {
			throw new IllegalArgumentException("Calibration draft has an invalid stage definition");
		}
		for (int index = 0; index < expected.size(); index++) {
			var stage = detail.stages().get(index);
			if (stage.order() != index || stage.type() != expected.get(index)
					|| stage.state() != StageState.NOT_STARTED) {
				throw new IllegalArgumentException("Calibration draft has an invalid stage definition");
			}
		}
		return detail;
	}

	private static void insertStages(Connection connection, long eventId, CalibrationEventType eventType,
			List<CalibrationStageType> stages, CalibrationEventConfiguration configuration)
			throws SQLException {
		try (var insert = connection.prepareStatement("""
			INSERT INTO bms.calibration_stage(calibration_event_id,stage_order,stage_type)
			VALUES (?,?,?)
			""")) {
			for (int index = 0; index < stages.size(); index++) {
				insert.setLong(1, eventId);
				insert.setInt(2, index);
				insert.setString(3, stages.get(index).name());
				insert.addBatch();
			}
			insert.executeBatch();
		}
		try (var stageQuery = connection.prepareStatement("""
			SELECT id,stage_type FROM bms.calibration_stage
			WHERE calibration_event_id=? ORDER BY stage_order
			""")) {
			stageQuery.setLong(1, eventId);
			try (var rows = stageQuery.executeQuery()) {
				while (rows.next()) {
					insertProcesses(connection, eventId, rows.getLong(1), eventType,
							CalibrationStageType.valueOf(rows.getString(2)), configuration);
				}
			}
		}
	}

	private static void insertProcesses(Connection connection, long eventId, long stageId,
			CalibrationEventType eventType, CalibrationStageType stageType,
			CalibrationEventConfiguration configuration) throws SQLException {
		var definitions=CalibrationProcessDefinition.processes(eventType,stageType);
		try(var insert=connection.prepareStatement("INSERT INTO bms.calibration_process(calibration_event_id,calibration_stage_id,process_order,process_type,sampling_policy) VALUES(?,?,?,?,?) RETURNING id")){
			for(int order=0;order<definitions.size();order++){
				var process=definitions.get(order);insert.setLong(1,eventId);insert.setLong(2,stageId);insert.setInt(3,order);
				insert.setString(4,process.type());insert.setString(5,process.samplingPolicy().name());
				try(var row=insert.executeQuery()){row.next();CalibrationProcessPolicyRepository.replaceCurrent(connection,row.getLong(1),initialProcessProperties(process.type(),configuration));}
			}
		}
	}

	private static JsonObject initialProcessProperties(String processType, CalibrationEventConfiguration configuration) {
		var properties = new JsonObject();
		if (processType.contains("VBOOST")) {
			properties.addProperty("boostTargetVoltageV", configuration.boostVoltagePerCell() * configuration.cellCount());
		}
		if (processType.contains("VBOOST") || processType.contains("FLOAT")) {
			// Persist the effective Float policy on both parts of a charge pair. This
			// makes a Boost-to-Float transition self-contained and auditably tied to
			// the immutable event snapshot; it does not issue a hardware command.
			applyFloatStablePolicy(properties, configuration);
			properties.addProperty("chargeCurrentLimitA", configuration.chargeCurrentLimitA());
		}
		if (processType.contains("FLOAT")) {
			properties.addProperty("floatTargetVoltageV", configuration.floatVoltagePerCell() * configuration.cellCount());
		}
		if ("CONTROLLED_DISCHARGE".equals(processType)) {
			properties.addProperty(CalibrationDischargeSampling.WALL_CLOCK_SECONDS_PROPERTY,
					CalibrationDischargeSampling.PERIODIC_WALL_CLOCK_SECONDS);
			properties.addProperty("safetyFloorVoltagePerCell", configuration.safetyFloorVoltagePerCell());
			properties.addProperty(DischargeStageMonitor.MAX_WRONG_CURRENT_DIRECTION_SAMPLES_PROPERTY,
					DischargeStageMonitor.DEFAULT_MAX_WRONG_CURRENT_DIRECTION_SAMPLES);
		}
		if ("VOC_BASELINE_CAPTURE".equals(processType)) {
			properties.addProperty("vocCurrentDeadbandA", configuration.currentDeadbandA());
			properties.addProperty("policyRevision", 1);
		}
		if ("FLOAT_SETTLEMENT_TO_VFLOAT".equals(processType)
				|| "RECOVERY_FLOAT_STABILIZATION".equals(processType)) {
			properties.addProperty("policyRevision", 1);
		}
		return properties;
	}

	private static boolean hasFloatStablePolicy(Process process) {
		return process.type().contains("VBOOST") || process.type().contains("FLOAT");
	}

	private static void applyFloatStablePolicy(JsonObject properties, CalibrationEventConfiguration configuration) {
		properties.addProperty("floatVoltageToleranceV", configuration.floatVoltageToleranceV());
		properties.addProperty("floatCurrentMinA", configuration.floatCurrentMinA());
		properties.addProperty("floatCurrentMaxA", configuration.floatCurrentMaxA());
		properties.addProperty("floatStableDurationMinutes", configuration.floatStableDurationMinutes());
	}

	static void validateActiveProcessDefinitions(EventDetail detail) {
		if (detail.event().eventType() != CalibrationEventType.INITIAL_BASELINE
				&& detail.event().eventType() != CalibrationEventType.SIX_MONTH_INSPECTION) return;
		if (detail.event().status() == EventStatus.DRAFT) return;
		int expectedCount = 0;
		for (var stage : detail.stages()) {
			var definitions = CalibrationProcessDefinition.processes(detail.event().eventType(), stage.type());
			expectedCount += definitions.size();
			var actual = detail.processes().stream().filter(process -> process.calibrationStageId() == stage.id())
					.sorted(java.util.Comparator.comparingInt(Process::order)).toList();
			if (actual.size() != definitions.size()) throw incompatibleProcessRuntime();
			for (int index = 0; index < definitions.size(); index++) {
				var definition = definitions.get(index);
				var process = actual.get(index);
				if (process.order() != index || !definition.type().equals(process.type())
						|| !definition.samplingPolicy().name().equals(process.samplingPolicy())) {
					throw incompatibleProcessRuntime();
				}
				validateRequiredProcessProperties(detail.configuration(), process);
			}
		}
		if (detail.processes().size() != expectedCount) throw incompatibleProcessRuntime();
	}

	static void validateProcessStartPolicy(Stage stage, Process process) {
		boolean supported = switch (stage.type()) {
		case INITIAL_CHARGE -> process.order() == 0 && "BOOST_CHARGE_TO_VBOOST".equals(process.type())
				&& hasManualEvidence(stage.properties(), "CHARGE_SETPOINTS_REVIEWED");
		case PRE_DISCHARGE_FLOAT -> process.order() == 0 && "COOL_DOWN_TO_AMBIENT".equals(process.type())
				&& hasManualEvidence(stage.properties(), "CHARGER_MCB_OPEN_FOR_COOLDOWN");
		case RECHARGE -> process.order() == 0 && "RECOVERY_CHARGE_TO_VBOOST".equals(process.type())
				&& hasManualEvidence(stage.properties(), "RECOVERY_CHARGE_SETPOINTS_REVIEWED")
				&& hasManualEvidence(stage.properties(), "RECOVERY_CHARGER_MCB_CLOSED_CONFIRMED");
		case DISCHARGE -> process.order() == 0 && "CONTROLLED_DISCHARGE".equals(process.type());
		default -> false;
		};
		if (supported) return;
		if (stage.type() == CalibrationStageType.INITIAL_CHARGE
				|| stage.type() == CalibrationStageType.PRE_DISCHARGE_FLOAT
				|| stage.type() == CalibrationStageType.RECHARGE) {
			throw new IllegalArgumentException(
					"Record the required charge setup evidence on the current stage before starting its first Boost process");
		}
		throw new IllegalArgumentException("This process is started only by the authoritative calibration flow");
	}

	private static final Set<String> CONFIRMABLE_PROCESS_TYPES = Set.of(
			"BOOST_CHARGE_TO_VBOOST", "FLOAT_SETTLEMENT_TO_VFLOAT", "COOL_DOWN_TO_AMBIENT",
			"RECOVERY_CHARGE_TO_VBOOST", "RECOVERY_FLOAT_STABILIZATION");

	private EventDetail completeProcessWithConfirmation(Connection connection, EventDetail detail, Process process,
			CompleteProcessCommand command, AuthenticatedPrincipal actor) throws SQLException {
		if (!CONFIRMABLE_PROCESS_TYPES.contains(process.type())) {
			throw new IllegalArgumentException("This process does not support manual completion");
		}
		var expected = activeWorkerEvents(connection, Set.of()).stream()
				.filter(event -> event.eventId() == detail.event().id() && event.processId() != null && event.processId() == process.id())
				.findFirst().orElseThrow(() -> new IllegalArgumentException("The active process changed"));
		io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot snapshot;
		try {
			BmsStringCalculator calculator = this.componentManager.getComponent("ctrlBmsHuasuCalc-" + expected.stringKey());
			snapshot = calculator.latestSnapshot();
		} catch (io.openems.common.exceptions.OpenemsError.OpenemsNamedException unavailable) {
			throw new IllegalArgumentException("Wait for a new valid measurement before completing this process", unavailable);
		}
		if (snapshot == null || process.startedAt() == null || snapshot.capturedAt() < process.startedAt().toEpochMilli()) {
			throw new IllegalArgumentException("Wait for a new valid measurement before completing this process");
		}

		var measurement = CalibrationMeasurement.fromSnapshot(snapshot, expected.configuration());
		requireReviewedSnapshot(command, measurement);
		long now = System.currentTimeMillis();
		var evaluation = CalibrationEventWorker.evaluateManualCompletion(expected, measurement, now);
		if (!evaluation.blockers().isEmpty()) {
			throw new IllegalArgumentException("Wait for a new valid measurement before completing this process: "
					+ evaluation.blockers().getFirst());
		}

		var write = new SampleWrite(measurement, evaluation, "VALID", null, now);
		CalibrationRuntimeRepository.save(connection, expected, write, null);
		var reasons = List.of(CalibrationStageEvaluation.PersistenceReason.FINAL_SNAPSHOT);
		long sample = Math.abs(insertSample(connection, expected, write, reasons));
		insertSampleReasons(connection, sample, reasons, List.of());
		var evidence = automaticPolicyEvidence(connection, expected, sample, write);

		long version = detail.event().eventVersion() + 1;
		try (var update = connection.prepareStatement("""
				UPDATE bms.calibration_event SET event_version=?, measurement_revision=measurement_revision+1,
					updated_at=now() WHERE id=?
				""")) {
			update.setLong(1, version);
			update.setLong(2, detail.event().id());
			update.executeUpdate();
		}

		if (process.type().equals("COOL_DOWN_TO_AMBIENT")) {
			completeAutomaticProcess(connection, expected, "MANUAL_FINAL_SNAPSHOT", evidence, actor);
		} else {
			autoAdvanceBoostToFloat(connection, expected, evidence, actor);
		}
		try (var query = connection.prepareStatement(
				"SELECT 1 FROM bms.calibration_process WHERE id=? AND state='COMPLETED' AND completed_by=?")) {
			query.setLong(1, process.id());
			query.setObject(2, actor.id());
			try (var result = query.executeQuery()) {
				if (!result.next()) throw new IllegalStateException("The process could not advance after operator confirmation");
			}
		}
		return loadDetail(connection, detail.event().id(), false);
	}

	static void validateManualProcessCompletion(Process process) {
		if (CalibrationProcessDefinition.SamplingPolicy.FINAL_SNAPSHOT.name().equals(process.samplingPolicy())) {
			throw new IllegalArgumentException(
					"This automatic process is completed only by authoritative worker evaluation");
		}
	}

	static void validateRequiredProcessProperties(CalibrationEventConfiguration configuration, Process process) {
		CalibrationEventConfiguration processPolicy = configuration;
		if (hasFloatStablePolicy(process)) {
			if (process.configuration() == null || !process.configuration().isJsonObject()) throw incompatibleProcessRuntime();
			var properties = process.configuration().getAsJsonObject();
			try {
				processPolicy = configuration.withFloatStablePolicy(
						integerProcessProperty(properties, "floatStableDurationMinutes"),
						numberProcessProperty(properties, "floatVoltageToleranceV"),
						numberProcessProperty(properties, "floatCurrentMinA"),
						numberProcessProperty(properties, "floatCurrentMaxA"));
			} catch (IllegalArgumentException e) {
				throw incompatibleProcessRuntime();
			}
		}
		validateRequiredProcessProperties(configuration, process, processPolicy);
	}

	private static void validateRequiredProcessProperties(CalibrationEventConfiguration configuration, Process process,
			CalibrationEventConfiguration floatPolicy) {
		if (process.configuration() == null || !process.configuration().isJsonObject()) throw incompatibleProcessRuntime();
		var properties = process.configuration().getAsJsonObject();
		if (process.type().contains("VBOOST")) {
			requireProcessProperty(properties, "boostTargetVoltageV",
					configuration.boostVoltagePerCell() * configuration.cellCount());
		}
		if (process.type().contains("FLOAT")) {
			requireProcessProperty(properties, "floatTargetVoltageV",
					configuration.floatVoltagePerCell() * configuration.cellCount());
		}
		if (hasFloatStablePolicy(process)) {
			requireProcessProperty(properties, "floatVoltageToleranceV", floatPolicy.floatVoltageToleranceV());
			requireProcessProperty(properties, "floatCurrentMinA", floatPolicy.floatCurrentMinA());
			requireProcessProperty(properties, "floatCurrentMaxA", floatPolicy.floatCurrentMaxA());
			requireProcessProperty(properties, "floatStableDurationMinutes", floatPolicy.floatStableDurationMinutes());
			requireProcessProperty(properties, "chargeCurrentLimitA", configuration.chargeCurrentLimitA());
		}
	}

	private static int integerProcessProperty(JsonObject properties, String name) {
		var value = numberProcessProperty(properties, name);
		if (value > Integer.MAX_VALUE || Math.rint(value) != value) throw incompatibleProcessRuntime();
		return (int) value;
	}

	private static double numberProcessProperty(JsonObject properties, String name) {
		var value = properties.get(name);
		if (value == null || value.isJsonNull() || !value.isJsonPrimitive()
				|| !value.getAsJsonPrimitive().isNumber()) throw incompatibleProcessRuntime();
		var number = value.getAsDouble();
		if (!Double.isFinite(number)) throw incompatibleProcessRuntime();
		return number;
	}

	private static void requireProcessProperty(JsonObject properties, String name, double expected) {
		var value = properties.get(name);
		if (value == null || value.isJsonNull() || !value.isJsonPrimitive()
				|| !value.getAsJsonPrimitive().isNumber()) throw incompatibleProcessRuntime();
		double actual = value.getAsDouble();
		if (!Double.isFinite(actual) || Math.abs(actual - expected) > 0.000_001) throw incompatibleProcessRuntime();
	}

	private static boolean hasManualEvidence(JsonElement properties, String evidenceType) {
		return manualEvidenceTypes(properties).contains(evidenceType);
	}

	private static IncompatibleLegacyProcessRuntimeException incompatibleProcessRuntime() {
		return new IncompatibleLegacyProcessRuntimeException(
				"This active calibration event uses an incompatible legacy process definition; "
				+ "abort it and create a new Initial Baseline event");
	}

	private static final class IncompatibleLegacyProcessRuntimeException extends IllegalArgumentException {
		private static final long serialVersionUID = 1L;

		private IncompatibleLegacyProcessRuntimeException(String message) {
			super(message);
		}
	}

	public EventDetail appendEvidence(ManualEvidenceCommand command, AuthenticatedPrincipal actor) throws SQLException {
		try (var connection = this.database.getConnection()) {
			return transaction(connection, c -> {
				if (this.database.usesR3Schema()) {
					return appendR3ManualEvidence(c, command, actor);
				}
				var detail = loadDetail(c, command.calibrationEventId(), true);
				var current = requireCurrentStage(detail, command.calibrationStageId());
				CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
				if (detail.event().closedAt() != null) {
					throw new IllegalArgumentException("Closed calibration events cannot accept evidence");
				}
					CalibrationManualEvidencePolicy.validate(current.type(), command);
					validateInitialBaselineReviewEvidence(detail, current, command);
					validateDischargeCutoffReviewSample(c, detail, current, command);
					validateRecoveryFloatReviewSample(c, detail, current, command);
					var evidenceStatus = requireText(command.status(), "status");
					if (current.type() == CalibrationStageType.BASELINE_CAPTURE) {
						validateBaselineEvidence(c, detail, current, command, evidenceStatus);
					}
					try (var insert = c.prepareStatement("""
					INSERT INTO bms.calibration_manual_evidence
						(calibration_event_id,calibration_stage_id,evidence_type,status,numeric_value,text_value,unit,
						 instrument_id,instrument_resolution,instrument_accuracy,calibration_reference,actor_id,
							 actor_name,note,external_reference,calibration_sample_id)
						VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
					""")) {
					insert.setLong(1, command.calibrationEventId());
					insert.setLong(2, command.calibrationStageId());
					insert.setString(3, requireText(command.evidenceType(), "evidenceType"));
					insert.setString(4, evidenceStatus);
					setNullableDouble(insert, 5, command.numericValue());
					insert.setString(6, trimToNull(command.textValue()));
					insert.setString(7, trimToNull(command.unit()));
					insert.setString(8, trimToNull(command.instrumentId()));
					setNullableDouble(insert, 9, command.instrumentResolution());
					setNullableDouble(insert, 10, command.instrumentAccuracy());
					insert.setString(11, trimToNull(command.calibrationReference()));
					insert.setObject(12, actor.id());
					insert.setString(13, actor.name());
					insert.setString(14, trimToNull(command.note()));
						insert.setString(15, trimToNull(command.externalReference()));
						setNullableLong(insert, 16, command.calibrationSampleId());
					insert.executeUpdate();
				}
				var acceptedTypes=manualEvidenceTypes(current.properties());
				if(Set.of("PASS","RECORDED").contains(evidenceStatus))acceptedTypes.add(command.evidenceType().trim());
				var manualSettings=new JsonObject();manualSettings.addProperty("manualEvidenceRecorded",true);manualSettings.add("manualEvidenceTypes",GSON.toJsonTree(acceptedTypes.stream().sorted().toList()));
				CalibrationStageSettingsRepository.merge(c,current.id(),manualSettings);
				JsonObject startedProcessPolicy = null;
				if (current.type() == CalibrationStageType.BASELINE_CAPTURE
						&& "CHARGER_MCB_OPEN_CONFIRMATION".equals(command.evidenceType().trim())
						&& ("PASS".equals(evidenceStatus) || "RECORDED".equals(evidenceStatus))) {
					startedProcessPolicy = startBaselineVocProcess(c, command.calibrationEventId(), command.calibrationStageId(), actor,
							command.expectedEventVersion() + 1);
				}
				updateEventAfterEvidence(c, command.calibrationEventId(), command.evidenceType().trim(), evidenceStatus);
				var audit = new JsonObject();
				audit.addProperty("evidenceType", command.evidenceType().trim());
				audit.addProperty("status", evidenceStatus);
				if (startedProcessPolicy != null) audit.add("startedProcessPolicy", startedProcessPolicy);
				appendTransition(c, command.calibrationEventId(), command.calibrationStageId(),
						requireCurrentStage(detail, command.calibrationStageId()).state().name(),
						requireCurrentStage(detail, command.calibrationStageId()).state().name(),
						"RECORD_MANUAL_EVIDENCE", command.note(), actor,
						command.expectedEventVersion() + 1, 0, audit);
				return loadDetail(c, command.calibrationEventId(), false);
			});
		}
	}

	private static EventDetail appendR3ManualEvidence(Connection connection, ManualEvidenceCommand command,
			AuthenticatedPrincipal actor) throws SQLException {
		long run;
		try (var lock = connection.prepareStatement("""
				SELECT current_stage_run_id FROM bms.calibration_event WHERE id=? FOR UPDATE
				""")) {
			lock.setLong(1, command.calibrationEventId());
			try (var row = lock.executeQuery()) {
				if (!row.next()) throw new IllegalArgumentException("Calibration event was not found");
				run = row.getLong(1);
			}
		}
		var detail = readR3Detail(connection, command.calibrationEventId());
		var stage = requireCurrentStage(detail, command.calibrationStageId());
		CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
		if (detail.event().status() != EventStatus.ACTIVE || stage.state() != StageState.ACTIVE || run == 0
				|| !(stage.type() == CalibrationStageType.PREREQUISITES
						|| stage.type() == CalibrationStageType.INITIAL_CHARGE
								&& Set.of("CHARGE_SETPOINTS_REVIEWED", "BOOST_TARGET_REVIEWED", "FLOAT_MODE_REVIEWED")
										.contains(command.evidenceType())
						|| stage.type() == CalibrationStageType.PRE_DISCHARGE_FLOAT
								&& Set.of("CHARGER_MCB_OPEN_FOR_COOLDOWN", "AMBIENT_TEMPERATURE_REVIEWED",
										"COOLDOWN_SAFETY_VALVES_REVIEWED").contains(command.evidenceType())
						|| stage.type() == CalibrationStageType.WAITING_FOR_LOAD
								&& "TEST_LOAD_CONNECTED".equals(command.evidenceType())
						|| stage.type() == CalibrationStageType.DISCHARGE
								&& "DISCHARGE_CUTOFF_REVIEWED".equals(command.evidenceType())
						|| stage.type() == CalibrationStageType.LOAD_DISCONNECT
								&& "TEST_LOAD_DISCONNECTED".equals(command.evidenceType())
						|| stage.type() == CalibrationStageType.RECHARGE
								&& Set.of("RECOVERY_CHARGE_SETPOINTS_REVIEWED","RECOVERY_CHARGER_MCB_CLOSED_CONFIRMED")
										.contains(command.evidenceType())
						|| stage.type() == CalibrationStageType.POST_RECHARGE_FLOAT
								&& Set.of("RECOVERY_FLOAT_STABILITY_REVIEWED","CELL_RESISTANCE_SAMPLE_REVIEWED",
										"CHARGER_OUTPUT_CURRENT","MIDPOINT_VOLTAGE","RIPPLE_BEFORE_LOAD")
										.contains(command.evidenceType())
						|| stage.type() == CalibrationStageType.BASELINE_CAPTURE
								&& Set.of("LOAD_CONNECTED_CONFIRMATION","RIPPLE_AFTER_LOAD",
										"CHARGER_MCB_OPEN_CONFIRMATION","VOC_BASELINE_CONFIRMATION")
										.contains(command.evidenceType())
						|| stage.type() == CalibrationStageType.MONTHLY_INSPECTION
							&& Set.of("HVAC_INSPECTION", "CONNECTOR_INSPECTION", "CORROSION_INSPECTION",
									"CASE_INSPECTION", "GROUND_IMBALANCE_INSPECTION").contains(command.evidenceType())
						|| stage.type() == CalibrationStageType.COMPLETION
								&& Set.of("BASELINE_SUMMARY_REVIEWED","RETURN_TO_SERVICE_CONFIRMATION")
										.contains(command.evidenceType()))) {
			throw new IllegalArgumentException("R3 evidence is unavailable for this stage and evidence type");
		}
		CalibrationManualEvidencePolicy.validate(stage.type(), command);
		validateInitialBaselineReviewEvidence(detail, stage, command);
		if (stage.type() == CalibrationStageType.BASELINE_CAPTURE) {
			var accepted = manualEvidenceTypes(stage.properties());
			var sequence = List.of("LOAD_CONNECTED_CONFIRMATION", "RIPPLE_AFTER_LOAD",
					"CHARGER_MCB_OPEN_CONFIRMATION", "VOC_BASELINE_CONFIRMATION");
			int index = sequence.indexOf(command.evidenceType());
			if (!Set.of("PASS", "RECORDED").contains(command.status()) || accepted.contains(command.evidenceType())
					|| !accepted.containsAll(sequence.subList(0, index))) {
				throw new IllegalArgumentException("VOC evidence is duplicated or out of order");
			}
		}
		var reviewedUse = command.calibrationSampleId();
		if ("DISCHARGE_CUTOFF_REVIEWED".equals(command.evidenceType())) {
			try (var q = connection.prepareStatement("""
					SELECT r.report_selected_sample_id FROM bms.calibration_step p
					JOIN bms.calibration_run r ON r.id=p.current_run_id
					WHERE p.parent_stage_id=? AND r.parent_stage_run_id=? AND p.step_type='CONTROLLED_DISCHARGE'
					    AND r.state='COMPLETED' AND r.report_selected_sample_id=?
					    AND (NOT ? OR EXISTS (
					        SELECT 1 FROM bms.calibration_runtime rt
					        JOIN bms.measurement_use u ON u.id=rt.endpoint_sample_id AND u.run_id=rt.run_id
					        JOIN bms.measurement_reason reason ON reason.use_id=u.id AND reason.reason_code='TARGET_DOD'
					        WHERE rt.run_id=r.id AND u.id=r.report_selected_sample_id AND u.purpose='CALIBRATION'
					            AND u.quality='VALID' AND rt.endpoint_endpoint_type='TARGET_DOD'
					            AND rt.endpoint_result_method='PARTIAL_DOD_COMPARISON'
					    ))
					""")) {
				q.setLong(1, stage.id());
				q.setLong(2, run);
				q.setObject(3, reviewedUse);
				boolean partial = detail.event().eventType() == CalibrationEventType.SIX_MONTH_INSPECTION;
				q.setBoolean(4, partial);
				try (var row = q.executeQuery()) {
					if (!row.next()) throw new IllegalArgumentException(partial
							? "Select the saved target DoD sample for this discharge run"
							: "Select the saved cutoff sample for this discharge run");
				}
			}
		} else if ("CELL_RESISTANCE_SAMPLE_REVIEWED".equals(command.evidenceType())
				|| stage.type() == CalibrationStageType.POST_RECHARGE_FLOAT && reviewedUse != null
						&& Set.of("RECOVERY_FLOAT_STABILITY_REVIEWED", "CHARGER_OUTPUT_CURRENT", "MIDPOINT_VOLTAGE")
								.contains(command.evidenceType())) {
			requireR3RecoveryFloatSample(connection, stage.id(), run, command,
					detail.configuration().cellCount(), detail.configuration().snapshotFreshnessSeconds());
		} else if ("VOC_BASELINE_CONFIRMATION".equals(command.evidenceType())) {
			try (var q = connection.prepareStatement("""
					SELECT 1 FROM bms.measurement_use u JOIN bms.calibration_run r ON r.id=u.run_id
					JOIN bms.calibration_step p ON p.current_run_id=r.id
					WHERE u.id=? AND u.quality='VALID' AND r.parent_stage_run_id=?
					    AND p.step_type='VOC_BASELINE_CAPTURE' AND r.state='COMPLETED'
					    AND EXISTS (SELECT 1 FROM bms.measurement_reason reason
					        WHERE reason.use_id=u.id AND reason.reason_code='FINAL_SNAPSHOT')
					""")) {
				q.setObject(1, reviewedUse);
				q.setLong(2, run);
				try (var row = q.executeQuery()) {
					if (!row.next()) throw new IllegalArgumentException("Select the valid VOC sample for this run");
				}
			}
		} else if (reviewedUse != null) {
			throw new IllegalArgumentException("This confirmation does not accept a stored sample");
		}
		try (var insert = connection.prepareStatement("""
				WITH action AS (
				    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
				        actor_role_at_action,command_code,outcome)
				    SELECT now(),'ACCOUNT',id,display_name,bms_role,'RECORD_MANUAL_EVIDENCE','SUCCESS'
				    FROM bms.account WHERE id=? AND enabled RETURNING id
				), scope AS (
				    INSERT INTO bms.calibration_action (action_id,event_id,step_id,run_id,event_action_order,
				        resulting_event_version,scope_order,scope_kind,effect_kind)
				    SELECT id,?,?,?,(SELECT COALESCE(max(event_action_order),-1)+1 FROM bms.calibration_action
				        WHERE event_id=?),?,0,'RUN','ROOT' FROM action RETURNING action_id
				)
				INSERT INTO bms.calibration_detail (kind,run_id,action_id,ordinal,manual_evidence_type,manual_status,
				    manual_numeric_value,manual_text_value,manual_unit,manual_note,manual_external_reference,
				    manual_instrument_id,manual_instrument_resolution,manual_instrument_accuracy,manual_calibration_reference,measurement_use_id)
				SELECT 'MANUAL',?,action_id,(SELECT COALESCE(max(ordinal),0)+1 FROM bms.calibration_detail
				    WHERE kind='MANUAL' AND run_id=?),?,?,?,?,?,?,?,?,?,?,?,? FROM scope
				""")) {
			Object[] values = { actor.id(), command.calibrationEventId(), stage.id(), run, command.calibrationEventId(),
					command.expectedEventVersion()+1, run, run, command.evidenceType().trim(), command.status().trim(),
					command.numericValue(), trimToNull(command.textValue()), trimToNull(command.unit()),
					trimToNull(command.note()), trimToNull(command.externalReference()), trimToNull(command.instrumentId()),
					command.instrumentResolution(), command.instrumentAccuracy(), trimToNull(command.calibrationReference()), reviewedUse };
			for (int i=0; i<values.length; i++) insert.setObject(i+1, values[i]);
			if (insert.executeUpdate() != 1) throw new SQLException("Unable to record R3 evidence actor");
		}
		if ("CHARGER_MCB_OPEN_CONFIRMATION".equals(command.evidenceType())) {
			try (var start = connection.prepareStatement("""
					WITH created AS (
					    INSERT INTO bms.calibration_run (step_id,parent_stage_run_id,attempt_number,state,
					        execution_epoch,started_at,included_in_report,policy_voc_deadband_a)
					    SELECT id,?,(SELECT COALESCE(max(attempt_number),0)+1 FROM bms.calibration_run WHERE step_id=calibration_step.id),'ACTIVE',1,now(),false,? FROM bms.calibration_step
					    WHERE parent_stage_id=? AND step_type='VOC_BASELINE_CAPTURE' AND current_run_id IS NULL
					    RETURNING id,step_id
					)
					UPDATE bms.calibration_step p SET current_run_id=created.id FROM created WHERE p.id=created.step_id
					""")) {
				start.setLong(1, run);
				start.setDouble(2, detail.configuration().currentDeadbandA());
				start.setLong(3, stage.id());
				if (start.executeUpdate() != 1) throw new SQLException("Unable to start R3 VOC capture");
			}
		}

		try (var update = connection.prepareStatement("UPDATE bms.calibration_event SET event_version=event_version+1 WHERE id=?")) {
			update.setLong(1, command.calibrationEventId());
			update.executeUpdate();
		}
		return readR3Detail(connection, command.calibrationEventId());
	}

	/**
	 * Review evidence attests that an operator reviewed a worker-owned result. It
	 * never changes process state, so the corresponding process must already have
	 * completed before the acknowledgement can be recorded.
	 */
	static void validateInitialBaselineReviewEvidence(EventDetail detail, Stage stage, ManualEvidenceCommand command) {
		if (detail.event().eventType() != CalibrationEventType.INITIAL_BASELINE) return;
		var type = command.evidenceType().trim();
		var requiredProcess = switch (type) {
		case "BOOST_TARGET_REVIEWED" -> "BOOST_CHARGE_TO_VBOOST";
		case "FLOAT_MODE_REVIEWED" -> "FLOAT_SETTLEMENT_TO_VFLOAT";
		case "AMBIENT_TEMPERATURE_REVIEWED" -> "COOL_DOWN_TO_AMBIENT";
		case "DISCHARGE_CUTOFF_REVIEWED" -> "CONTROLLED_DISCHARGE";
		case "RECOVERY_BOOST_TARGET_REVIEWED" -> "RECOVERY_CHARGE_TO_VBOOST";
		case "RECOVERY_FLOAT_STABILITY_REVIEWED" -> "RECOVERY_FLOAT_STABILIZATION";
		default -> null;
		};
		if (requiredProcess != null && detail.processes().stream().noneMatch(process ->
				process.calibrationStageId() == stage.id() && requiredProcess.equals(process.type())
						&& process.state() == CalibrationEventModels.ProcessState.COMPLETED)) {
			throw new IllegalArgumentException(
					"The corresponding automatic process must be completed before recording " + type);
		}
		if ("BASELINE_SUMMARY_REVIEWED".equals(type) && detail.processes().stream()
				.anyMatch(process -> process.state() != CalibrationEventModels.ProcessState.COMPLETED)) {
			throw new IllegalArgumentException(
					"All Initial Baseline processes must be completed before recording BASELINE_SUMMARY_REVIEWED");
		}
	}

	private static void validateDischargeCutoffReviewSample(Connection connection, EventDetail detail, Stage stage,
			ManualEvidenceCommand command) throws SQLException {
		if (detail.event().eventType() != CalibrationEventType.INITIAL_BASELINE
				|| stage.type() != CalibrationStageType.DISCHARGE
				|| !"DISCHARGE_CUTOFF_REVIEWED".equals(command.evidenceType().trim())) return;
		if (command.calibrationSampleId() == null) {
			throw new IllegalArgumentException("DISCHARGE_CUTOFF_REVIEWED requires calibrationSampleId");
		}
		try (var query = connection.prepareStatement("""
			SELECT count(*),
				(SELECT count(*) FROM bms.calibration_evidence_cell cell WHERE cell.calibration_sample_id=s.id
					AND cell.cell_index BETWEEN 1 AND ? AND cell.voltage_v IS NOT NULL AND cell.quality IN ('VALID','FRESH'))
			FROM bms.calibration_evidence_sample s JOIN bms.calibration_process p ON p.id=s.calibration_process_id
			WHERE s.id=? AND s.calibration_event_id=? AND s.calibration_stage_id=?
				AND p.process_type='CONTROLLED_DISCHARGE' AND p.state='COMPLETED'
				AND s.process_attempt_number=p.attempt_number AND p.started_at IS NOT NULL
				AND s.created_at>=p.started_at AND EXISTS(SELECT 1 FROM bms.calibration_sample_reason reason WHERE reason.calibration_sample_id=s.id AND reason.persistence_reason='CUTOFF') AND s.quality='VALID'
			GROUP BY s.id
			""")) {
			query.setInt(1, detail.configuration().cellCount());
			query.setLong(2, command.calibrationSampleId());
			query.setLong(3, detail.event().id());
			query.setLong(4, stage.id());
			try (var result = query.executeQuery()) {
				if (!result.next() || result.getInt(1) != 1
						|| result.getInt(2) != detail.configuration().cellCount()) {
					throw new IllegalArgumentException(
							"DISCHARGE_CUTOFF_REVIEWED requires the current attempt's complete valid CUTOFF sample");
				}
			}
		}
	}

	static void requireR3RecoveryFloatSample(Connection connection, long stageId, long stageRunId,
			ManualEvidenceCommand command, int cellCount, int freshnessSeconds) throws SQLException {
		var sampleId = command.calibrationSampleId();
		if (sampleId == null) {
			throw new IllegalArgumentException("CELL_RESISTANCE_SAMPLE_REVIEWED requires the saved Recovery Float sample");
		}
		try (var query = connection.prepareStatement("""
				SELECT m.domain_current_a,m.midpoint_voltage_v FROM bms.calibration_step p
				JOIN bms.calibration_run r ON r.id=p.current_run_id
				JOIN LATERAL (
				    SELECT u.id,u.measurement_id FROM bms.measurement_use u
				    WHERE u.run_id=r.id AND u.purpose='CALIBRATION' AND u.quality='VALID'
				        AND EXISTS (SELECT 1 FROM bms.measurement_reason reason
				            WHERE reason.use_id=u.id AND reason.reason_code='FINAL_SNAPSHOT')
				    ORDER BY u.measurement_revision DESC,u.id DESC LIMIT 1
				) final_sample ON true
				JOIN bms.measurement m ON m.id=final_sample.measurement_id
				JOIN bms.battery_string_config_version cfg ON cfg.id=m.config_version_id AND cfg.string_id=m.string_id
				WHERE p.parent_stage_id=? AND r.parent_stage_run_id=? AND final_sample.id=?
				    AND p.step_type='RECOVERY_FLOAT_STABILIZATION' AND r.state='COMPLETED'
				    AND cfg.cell_count=? AND NOT m.stale
				    AND m.measured_at BETWEEN r.started_at AND r.finished_at
				    AND (SELECT count(*) FROM bms.measurement_cell cell WHERE cell.measurement_id=m.id)=?
				    AND (SELECT count(*) FROM bms.measurement_cell cell WHERE cell.measurement_id=m.id
				        AND cell.cell_index BETWEEN 1 AND cfg.cell_count
				        AND cell.quality_code IN ('VALID','FRESH') AND cell.availability_warning IS NULL
				        AND cell.resistance_uohm >= 0 AND cell.measured_at_epoch_ms BETWEEN
				            EXTRACT(EPOCH FROM m.measured_at) * 1000 - ? * 1000
				            AND EXTRACT(EPOCH FROM m.measured_at) * 1000)=?
				""")) {
			query.setLong(1, stageId);
			query.setLong(2, stageRunId);
			query.setLong(3, sampleId);
			query.setInt(4, cellCount);
			query.setInt(5, cellCount);
			query.setInt(6, freshnessSeconds);
			query.setInt(7, cellCount);
			try (var result = query.executeQuery()) {
				if (!result.next()) {
					throw new IllegalArgumentException(
							"Select the current Recovery Float FINAL_SNAPSHOT with valid resistance for every cell");
				}
				if ("CHARGER_OUTPUT_CURRENT".equals(command.evidenceType())) {
					var current = number(result, 1);
					if (current == null || command.numericValue() == null
							|| !sameMeasurement(Math.abs(current), command.numericValue())) {
						throw new IllegalArgumentException("CHARGER_OUTPUT_CURRENT must match the saved Recovery Float sample");
					}
				}
				if ("MIDPOINT_VOLTAGE".equals(command.evidenceType())) {
					var midpoint = number(result, 2);
					if (midpoint == null || command.numericValue() == null || !sameMeasurement(midpoint, command.numericValue())) {
						throw new IllegalArgumentException("MIDPOINT_VOLTAGE must match the saved Recovery Float sample");
					}
				}
			}
		}
	}

	private static void validateRecoveryFloatReviewSample(Connection connection, EventDetail detail, Stage stage,
			ManualEvidenceCommand command) throws SQLException {
		if (detail.event().eventType() != CalibrationEventType.INITIAL_BASELINE
				|| stage.type() != CalibrationStageType.POST_RECHARGE_FLOAT) return;
		var type = command.evidenceType().trim();
		if (!Set.of("RECOVERY_FLOAT_STABILITY_REVIEWED", "CELL_RESISTANCE_SAMPLE_REVIEWED",
				"CHARGER_OUTPUT_CURRENT", "MIDPOINT_VOLTAGE")
				.contains(type)) return;
		if (command.calibrationSampleId() == null) {
			throw new IllegalArgumentException(type + " requires calibrationSampleId");
		}
		try (var query = connection.prepareStatement("""
			SELECT s.domain_current_a,s.midpoint_voltage_v,
				(SELECT count(*) FROM bms.calibration_evidence_cell cell WHERE cell.calibration_sample_id=s.id),
				(SELECT count(*) FROM bms.calibration_evidence_cell cell WHERE cell.calibration_sample_id=s.id
					AND cell.cell_index BETWEEN 1 AND ? AND cell.resistance_uohm IS NOT NULL
					AND cell.resistance_uohm>=0 AND cell.quality IN ('VALID','FRESH') AND cell.availability_warning IS NULL)
			FROM bms.calibration_evidence_sample s JOIN bms.calibration_process p ON p.id=s.calibration_process_id
			WHERE s.id=? AND s.calibration_event_id=? AND s.calibration_stage_id=?
				AND p.calibration_event_id=s.calibration_event_id AND p.calibration_stage_id=s.calibration_stage_id
				AND p.process_type='RECOVERY_FLOAT_STABILIZATION' AND p.state='COMPLETED'
				AND s.process_attempt_number=p.attempt_number AND p.started_at IS NOT NULL
				AND s.created_at>=p.started_at AND s.persistence_reason='FINAL_SNAPSHOT' AND s.quality='VALID'
				AND s.id=(SELECT canonical.id FROM bms.calibration_evidence_sample canonical
					WHERE canonical.calibration_process_id=p.id
						AND canonical.process_attempt_number=p.attempt_number
						AND canonical.persistence_reason='FINAL_SNAPSHOT' AND canonical.quality='VALID'
					ORDER BY canonical.measurement_time DESC,canonical.id DESC LIMIT 1)
			""")) {
			query.setInt(1, detail.configuration().cellCount());
			query.setLong(2, command.calibrationSampleId());
			query.setLong(3, detail.event().id());
			query.setLong(4, stage.id());
			try (var result = query.executeQuery()) {
				if (!result.next()) throw new IllegalArgumentException(
						type + " must link the current completed Recovery Float FINAL_SNAPSHOT");
				var current = result.getDouble(1);
				var currentMissing = result.wasNull();
				var midpoint = result.getDouble(2);
				var midpointMissing = result.wasNull();
				if ("CELL_RESISTANCE_SAMPLE_REVIEWED".equals(type)
						&& (result.getLong(3) != detail.configuration().cellCount()
								|| result.getLong(4) != detail.configuration().cellCount())) {
					throw new IllegalArgumentException(
							"Recovery Float snapshot must contain valid resistance for every configured cell");
				}
				if ("CHARGER_OUTPUT_CURRENT".equals(type)) {
					if (currentMissing || command.numericValue() == null
							|| !sameMeasurement(Math.abs(current), command.numericValue())) {
						throw new IllegalArgumentException(
								"CHARGER_OUTPUT_CURRENT must match the linked Recovery Float snapshot");
					}
				}
				if ("MIDPOINT_VOLTAGE".equals(type)) {
					if (midpointMissing || command.numericValue() == null
							|| !sameMeasurement(midpoint, command.numericValue())) {
						throw new IllegalArgumentException(
								"MIDPOINT_VOLTAGE must match the linked Recovery Float snapshot");
					}
				}
			}
		}
	}

	private static boolean sameMeasurement(double persisted, double submitted) {
		return Double.isFinite(persisted) && Double.isFinite(submitted)
				&& Math.abs(persisted - submitted) <= Math.max(1e-9, Math.abs(persisted) * 1e-9);
	}

	private static JsonObject startBaselineVocProcess(Connection connection, long eventId, long stageId,
			AuthenticatedPrincipal actor, long version) throws SQLException {
		try (var process = connection.prepareStatement("""
			UPDATE bms.calibration_process SET state='ACTIVE',started_at=now(),started_by=?,updated_at=now()
			WHERE calibration_event_id=? AND calibration_stage_id=? AND process_order=0 AND state='NOT_STARTED'
			RETURNING id
		""")) {
			process.setObject(1, actor.id());
			process.setLong(2, eventId);
			process.setLong(3, stageId);
			try (var result = process.executeQuery()) {
				if (!result.next()) throw new IllegalStateException("VOC baseline process was changed concurrently");
				var processId = result.getLong(1);
				var evidence = appliedPolicyEvidence(connection, processId);
				appendProcessTransition(connection, eventId, stageId, processId,
						"NOT_STARTED", "ACTIVE", "START_VOC_AFTER_MCB_OPEN", null, actor, version, evidence);
				return evidence;
			}
		}
	}

	private static void validateBaselineEvidence(Connection connection, EventDetail detail, Stage stage,
			ManualEvidenceCommand command, String status) throws SQLException {
		if (!("PASS".equals(status) || "RECORDED".equals(status))) {
			throw new IllegalArgumentException("Baseline capture sequence accepts only PASS or RECORDED evidence");
		}
		var type = command.evidenceType().trim();
		var accepted = manualEvidenceTypes(stage.properties());
		if (accepted.contains(type)) {
			throw new IllegalArgumentException("Baseline capture evidence was already accepted: " + type);
		}
		var requiredPredecessors = switch (type) {
		case "LOAD_CONNECTED_CONFIRMATION" -> List.<String>of();
		case "RIPPLE_AFTER_LOAD" -> List.of("LOAD_CONNECTED_CONFIRMATION");
		case "CHARGER_MCB_OPEN_CONFIRMATION" -> List.of("LOAD_CONNECTED_CONFIRMATION", "RIPPLE_AFTER_LOAD");
		case "VOC_BASELINE_CONFIRMATION" -> List.of("LOAD_CONNECTED_CONFIRMATION", "RIPPLE_AFTER_LOAD",
				"CHARGER_MCB_OPEN_CONFIRMATION");
		default -> throw new IllegalArgumentException("Unsupported Baseline capture evidence: " + type);
		};
		if (!accepted.containsAll(requiredPredecessors)) {
			throw new IllegalArgumentException("Baseline capture evidence is out of order: " + type);
		}
		if ("RIPPLE_AFTER_LOAD".equals(type)) {
			if (command.numericValue() == null || !Double.isFinite(command.numericValue()) || command.numericValue() < 0) {
				throw new IllegalArgumentException("RIPPLE_AFTER_LOAD requires a finite non-negative numericValue");
			}
			if (!"V".equals(trimToNull(command.unit()))) {
				throw new IllegalArgumentException("RIPPLE_AFTER_LOAD unit must be V");
			}
		}
		if ("CHARGER_MCB_OPEN_CONFIRMATION".equals(type)) {
			requireBaselineVocProcessNotStarted(connection, detail.event().id(), stage.id());
		}
		if ("VOC_BASELINE_CONFIRMATION".equals(type)) {
			validateVocSampleLink(connection, detail, stage, command.calibrationSampleId());
		} else if (command.calibrationSampleId() != null) {
			throw new IllegalArgumentException("calibrationSampleId is valid only for VOC_BASELINE_CONFIRMATION");
		}
	}

	private static void requireBaselineVocProcessNotStarted(Connection connection, long eventId, long stageId)
			throws SQLException {
		try (var query = connection.prepareStatement("""
			SELECT count(*) FILTER (WHERE process_type='VOC_BASELINE_CAPTURE' AND state='NOT_STARTED'),count(*)
			FROM bms.calibration_process WHERE calibration_event_id=? AND calibration_stage_id=?
			""")) {
			query.setLong(1, eventId);
			query.setLong(2, stageId);
			try (var result = query.executeQuery()) {
				result.next();
				if (result.getLong(1) != 1 || result.getLong(2) != 1) {
					throw new IllegalArgumentException("VOC baseline process is unavailable or already started");
				}
			}
		}
	}

	private static Set<String> manualEvidenceTypes(JsonElement properties) {
		var result = new java.util.HashSet<String>();
		if (properties == null || !properties.isJsonObject()) return result;
		var values = properties.getAsJsonObject().get("manualEvidenceTypes");
		if (values != null && values.isJsonArray()) for (var value : values.getAsJsonArray()) {
			if (value.isJsonPrimitive()) result.add(value.getAsString());
		}
		return result;
	}

	private static void validateVocSampleLink(Connection connection, EventDetail detail, Stage stage, Long sampleId)
			throws SQLException {
		if (sampleId == null) throw new IllegalArgumentException("VOC_BASELINE_CONFIRMATION requires calibrationSampleId");
		try (var query = connection.prepareStatement("""
			SELECT s.id,
				(SELECT count(*) FROM bms.calibration_evidence_sample current_sample
				 WHERE current_sample.calibration_process_id=p.id AND current_sample.persistence_reason='FINAL_SNAPSHOT'
					AND current_sample.process_attempt_number=p.attempt_number
					AND current_sample.quality='VALID' AND current_sample.created_at>=p.started_at),
				(SELECT count(*) FROM bms.calibration_evidence_cell cell WHERE cell.calibration_sample_id=s.id),
				(SELECT count(*) FROM bms.calibration_evidence_cell cell WHERE cell.calibration_sample_id=s.id
					AND cell.cell_index BETWEEN 1 AND ? AND cell.voltage_v IS NOT NULL
					AND cell.quality IN ('VALID','FRESH') AND cell.availability_warning IS NULL)
			FROM bms.calibration_evidence_sample s JOIN bms.calibration_process p ON p.id=s.calibration_process_id
			WHERE s.id=? AND s.calibration_event_id=? AND s.calibration_stage_id=?
				AND p.calibration_event_id=s.calibration_event_id AND p.calibration_stage_id=s.calibration_stage_id
				AND p.process_type='VOC_BASELINE_CAPTURE' AND p.state='COMPLETED'
				AND s.process_attempt_number=p.attempt_number
				AND p.started_at IS NOT NULL AND s.created_at>=p.started_at
				AND s.persistence_reason='FINAL_SNAPSHOT' AND s.quality='VALID'
				AND s.raw_current_a IS NOT NULL AND s.domain_current_a IS NOT NULL
				AND s.current_measured_at IS NOT NULL AND s.current_quality='FRESH'
				AND s.string_voltage_v IS NOT NULL
			""")) {
			query.setInt(1, detail.configuration().cellCount());
			query.setLong(2, sampleId);
			query.setLong(3, detail.event().id());
			query.setLong(4, stage.id());
			try (var result = query.executeQuery()) {
				if (!result.next()) throw new IllegalArgumentException(
						"calibrationSampleId is not the current completed VOC baseline snapshot");
				if (result.getLong(2) != 1) throw new IllegalArgumentException(
						"VOC baseline process must contain exactly one valid FINAL_SNAPSHOT");
				if (result.getLong(3) != detail.configuration().cellCount()
						|| result.getLong(4) != detail.configuration().cellCount()) {
					throw new IllegalArgumentException("VOC baseline snapshot must contain valid data for every configured cell");
				}
			}
		}
	}

	public EventDetail executeAction(ExecuteActionCommand command, AuthenticatedPrincipal actor,
			Function<EventDetail, List<AllowedAction>> actionResolver) throws SQLException {
		try (var connection = this.database.getConnection()) {
			return transaction(connection, c -> {
				if (this.database.usesR3Schema()) {
					return completeR3InitialStage(c, command, actor, actionResolver);
				}
				var detail = loadDetail(c, command.calibrationEventId(), true);
				CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
				var current = requireCurrentStage(detail, command.calibrationStageId());
				var option = actionResolver.apply(detail).stream().filter(a -> a.code() == command.actionCode()).findFirst()
						.orElseThrow(() -> new IllegalArgumentException("Action is not available for the current stage"));
				if (!option.enabled()) {
					throw new IllegalArgumentException(option.disabledReason());
				}
				CalibrationCommandValidator.validatePayload(option, command);
				long newVersion = detail.event().eventVersion() + 1;
				applyAction(c, detail, current, command, actor, newVersion);
				return loadDetail(c, command.calibrationEventId(), false);
			});
		}
	}

	private static EventDetail completeR3InitialStage(Connection connection, ExecuteActionCommand command,
			AuthenticatedPrincipal actor, Function<EventDetail, List<AllowedAction>> resolver) throws SQLException {
		try (var owner = connection.prepareStatement("""
				SELECT s.id FROM bms.battery_string s JOIN bms.calibration_event e ON e.string_id=s.id
				WHERE e.id=? FOR UPDATE OF s
				""")) {
			owner.setLong(1, command.calibrationEventId());
			try (var row = owner.executeQuery()) {
				if (!row.next()) throw new IllegalArgumentException("Calibration event was not found");
			}
		}
		try (var lock = connection.prepareStatement("SELECT id FROM bms.calibration_event WHERE id=? FOR UPDATE")) {
			lock.setLong(1, command.calibrationEventId());
			try (var row = lock.executeQuery()) {
				if (!row.next()) throw new IllegalArgumentException("Calibration event was not found");
			}
		}
		var detail = readR3Detail(connection, command.calibrationEventId());
		CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
		var current = requireCurrentStage(detail, command.calibrationStageId());
		if (command.actionCode() == ActionCode.REVALIDATE_STAGE) {
			var option = resolver.apply(detail).stream()
					.filter(action -> action.code() == ActionCode.REVALIDATE_STAGE && action.enabled()).findFirst()
					.orElseThrow(() -> new IllegalArgumentException("Stage does not require revalidation"));
			CalibrationCommandValidator.validatePayload(option, command);
			if (transitionR3Revalidation(connection, detail.event().id(), actor.id()) != 1) {
				throw new SQLException("Unable to record stage revalidation");
			}
			return readR3Detail(connection, detail.event().id());
		}
		if (command.actionCode() == ActionCode.ABORT_EVENT || command.actionCode() == ActionCode.FAIL_STAGE) {
			var option = resolver.apply(detail).stream()
					.filter(action -> action.code() == command.actionCode() && action.enabled()).findFirst()
					.orElseThrow(() -> new IllegalArgumentException("Action is unavailable for this stage"));
			CalibrationCommandValidator.validatePayload(option, command);
			return stopR3Stage(connection, detail, current, command, actor);
		}
		if (detail.event().status() != EventStatus.ACTIVE || !Set.of(CalibrationStageType.PREREQUISITES, CalibrationStageType.INITIAL_CHARGE,
						CalibrationStageType.PRE_DISCHARGE_FLOAT, CalibrationStageType.WAITING_FOR_LOAD,
						CalibrationStageType.DISCHARGE, CalibrationStageType.LOAD_DISCONNECT, CalibrationStageType.RECHARGE,
						CalibrationStageType.POST_RECHARGE_FLOAT, CalibrationStageType.BASELINE_CAPTURE,
						CalibrationStageType.MONTHLY_INSPECTION, CalibrationStageType.COMPLETION).contains(current.type())
				|| command.actionCode() != ActionCode.COMPLETE_STAGE) {
			throw new IllegalArgumentException("R3 action is unavailable for this stage");
		}
		var option = resolver.apply(detail).stream().filter(action -> action.code() == command.actionCode())
				.findFirst().orElseThrow(() -> new IllegalArgumentException("Stage cannot be completed"));
		if (!option.enabled()) throw new IllegalArgumentException(option.disabledReason());
		CalibrationCommandValidator.validatePayload(option, command);
		if (current.type() == CalibrationStageType.COMPLETION) {
			return detail.event().eventType() == CalibrationEventType.MONTHLY_INSPECTION
					? closeR3Monthly(connection, detail.event().id(), actor) : approveR3Baseline(connection, detail, actor);
		}
		var next = detail.stages().get(current.order() + 1);
		try (var statement = connection.prepareStatement("""
				WITH completed AS (
				    UPDATE bms.calibration_run SET state='COMPLETED',finished_at=now()
				    WHERE id=(SELECT current_stage_run_id FROM bms.calibration_event WHERE id=?)
				        AND step_id=? AND state='ACTIVE' RETURNING id
				), started AS (
				    INSERT INTO bms.calibration_run
				        (step_id,attempt_number,state,execution_epoch,started_at,included_in_report)
				    SELECT n.id,(SELECT COALESCE(max(attempt_number),0)+1 FROM bms.calibration_run WHERE step_id=n.id),'ACTIVE',1,now(),false
				    FROM completed CROSS JOIN bms.calibration_step n WHERE n.id=? RETURNING id
				), updated_step AS (
				    UPDATE bms.calibration_step s SET current_run_id=started.id FROM started WHERE s.id=?
				), started_float AS (
				    INSERT INTO bms.calibration_run (step_id,parent_stage_run_id,attempt_number,state,execution_epoch,
				        started_at,included_in_report,policy_float_target_v,policy_float_tolerance_string_v,
				        policy_float_min_a,policy_float_max_a)
				    SELECT p.id,started.id,(SELECT COALESCE(max(attempt_number),0)+1 FROM bms.calibration_run WHERE step_id=p.id),'ACTIVE',1,now(),false,e.float_cell_v*e.cell_count,
				        e.float_tolerance_string_v,e.float_current_min_a,e.float_current_max_a
				    FROM started CROSS JOIN bms.calibration_step p JOIN bms.calibration_event e ON e.id=?
				    WHERE p.parent_stage_id=? AND p.step_type='RECOVERY_FLOAT_STABILIZATION' RETURNING id,step_id
				), updated_float AS (
				    UPDATE bms.calibration_step s SET current_run_id=f.id FROM started_float f WHERE s.id=f.step_id
				), updated_event AS (
				    UPDATE bms.calibration_event e SET current_stage_run_id=started.id,event_version=event_version+1
				    FROM started WHERE e.id=? RETURNING e.id,e.event_version
				), action AS (
				    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
				        actor_role_at_action,command_code,outcome)
				    SELECT now(),'ACCOUNT',id,display_name,bms_role,'COMPLETE_STAGE','SUCCESS'
				    FROM bms.account WHERE id=? AND enabled RETURNING id
				)
				INSERT INTO bms.calibration_action (action_id,event_id,step_id,run_id,event_action_order,
				    resulting_event_version,run_state_before,run_state_after,scope_order,scope_kind,effect_kind)
				SELECT a.id,e.id,?,c.id,(SELECT COALESCE(max(event_action_order),-1)+1 FROM bms.calibration_action
				    WHERE event_id=e.id),e.event_version,'ACTIVE','COMPLETED',0,'RUN','LIFECYCLE'
				FROM updated_event e CROSS JOIN action a CROSS JOIN completed c
				""")) {
			statement.setLong(1, command.calibrationEventId());
			statement.setLong(2, current.id());
			statement.setLong(3, next.id());
			statement.setLong(4, next.id());
			statement.setLong(5, command.calibrationEventId());
			statement.setLong(6, next.id());
			statement.setLong(7, command.calibrationEventId());
			statement.setObject(8, actor.id());
			statement.setLong(9, current.id());
			if (statement.executeUpdate() != 1) throw new SQLException("Unable to commit R3 stage completion");
		}
		return readR3Detail(connection, command.calibrationEventId());
	}

	private static EventDetail stopR3Stage(Connection connection, EventDetail detail, Stage stage,
			ExecuteActionCommand command, AuthenticatedPrincipal actor) throws SQLException {
		boolean abort = command.actionCode() == ActionCode.ABORT_EVENT;
		var eventState = abort ? EventStatus.ABORTED : EventStatus.BLOCKED;
		try (var q = connection.prepareStatement("""
				WITH previous AS (
				    SELECT e.id,e.current_stage_run_id,e.status,r.state,r.result,
				        EXISTS (
				            SELECT 1 FROM bms.calibration_run child
				            JOIN bms.calibration_step p ON p.id=child.step_id
				            LEFT JOIN bms.calibration_runtime rt ON rt.run_id=child.id
				            WHERE child.parent_stage_run_id=r.id AND p.step_type='CONTROLLED_DISCHARGE'
				                AND child.state IN ('ACTIVE','BLOCKED','FAILED') AND rt.safety_confirmed_action_id IS NULL
				        ) AS discharge_stop_unverified
				    FROM bms.calibration_event e JOIN bms.calibration_run r ON r.id=e.current_stage_run_id
				    WHERE e.id=? AND e.closed_at IS NULL AND r.step_id=?
				), stopped AS (
				    UPDATE bms.calibration_run r SET state='FAILED',result='FAIL',finished_at=now(),
				        execution_epoch=execution_epoch+1
				    FROM previous p WHERE (r.id=p.current_stage_run_id OR r.parent_stage_run_id=p.current_stage_run_id)
				        AND r.state IN ('ACTIVE','BLOCKED','READY','REVALIDATION_REQUIRED')
				), event AS (
				    UPDATE bms.calibration_event e SET status=?,event_version=event_version+1,
				        closed_at=CASE WHEN ? THEN now() ELSE NULL END,
				        current_stage_run_id=CASE WHEN ? THEN NULL ELSE p.current_stage_run_id END
				    FROM previous p WHERE e.id=p.id RETURNING e.id,e.event_version,e.status
				), action AS (
				    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
				        actor_role_at_action,command_code,outcome,reason)
				    SELECT now(),'ACCOUNT',a.id,a.display_name,a.bms_role,?,'SUCCESS',?
				    FROM bms.account a CROSS JOIN event WHERE a.id=? AND a.enabled RETURNING id
				)
				INSERT INTO bms.calibration_action (action_id,event_id,step_id,run_id,event_action_order,
				    resulting_event_version,event_state_before,event_state_after,run_state_before,run_state_after,
				    run_result_before,run_result_after,safety_state_after,scope_order,scope_kind,effect_kind)
				SELECT a.id,e.id,?,p.current_stage_run_id,(SELECT COALESCE(max(event_action_order),-1)+1
				    FROM bms.calibration_action WHERE event_id=e.id),e.event_version,p.status,e.status,p.state,
				    CASE WHEN p.state IN ('ACTIVE','BLOCKED','READY','REVALIDATION_REQUIRED') THEN 'FAILED' ELSE p.state END,
				    p.result,CASE WHEN p.state IN ('ACTIVE','BLOCKED','READY','REVALIDATION_REQUIRED') THEN 'FAIL' ELSE p.result END,
				    CASE WHEN p.discharge_stop_unverified THEN 'STOP_UNVERIFIED' END,0,'RUN','LIFECYCLE'
				FROM action a CROSS JOIN event e CROSS JOIN previous p
				""")) {
			q.setLong(1, detail.event().id());
			q.setLong(2, stage.id());
			q.setString(3, eventState.name());
			q.setBoolean(4, abort);
			q.setBoolean(5, abort);
			q.setString(6, command.actionCode().name());
			q.setString(7, command.reason().trim());
			q.setObject(8, actor.id());
			q.setLong(9, stage.id());
			if (q.executeUpdate() != 1) throw new SQLException("Unable to record R3 stage stop");
		}
		return readR3Detail(connection, detail.event().id());
	}

	private static EventDetail closeR3Monthly(Connection connection, long eventId, AuthenticatedPrincipal actor)
			throws SQLException {
		try (var q = connection.prepareStatement("""
				WITH finished AS (
				    UPDATE bms.calibration_run r SET state='COMPLETED',result='PASS',finished_at=now(),included_in_report=true
				    FROM bms.calibration_event e WHERE e.id=? AND r.id=e.current_stage_run_id AND r.state='ACTIVE'
				    RETURNING r.id,r.step_id
				), closed AS (
				    UPDATE bms.calibration_event e SET status='COMPLETED',closed_at=now(),current_stage_run_id=NULL,
				        event_version=event_version+1,report_final_event_version=event_version+1,
				        report_report_schema_version=2,report_final_status='COMPLETED'
				    FROM finished WHERE e.id=? RETURNING e.id,e.event_version
				), audit AS (
				    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
				        actor_role_at_action,command_code,outcome)
				    SELECT now(),'ACCOUNT',a.id,a.display_name,a.bms_role,'CLOSE_EVENT','SUCCESS'
				    FROM bms.account a CROSS JOIN closed WHERE a.id=? AND a.enabled RETURNING id
				)
				INSERT INTO bms.calibration_action (action_id,event_id,step_id,run_id,event_action_order,
				    resulting_event_version,event_state_before,event_state_after,scope_order,scope_kind,effect_kind)
				SELECT a.id,e.id,f.step_id,f.id,(SELECT COALESCE(max(event_action_order),-1)+1
				    FROM bms.calibration_action WHERE event_id=e.id),e.event_version,
				    'ACTIVE','COMPLETED',0,'EVENT','LIFECYCLE' FROM audit a CROSS JOIN closed e CROSS JOIN finished f
				""")) {
			q.setLong(1, eventId);
			q.setLong(2, eventId);
			q.setObject(3, actor.id());
			if (q.executeUpdate() != 1) throw new SQLException("Unable to close R3 Monthly Inspection");
		}
		return readR3Detail(connection, eventId);
	}

	private static EventDetail approveR3Baseline(Connection connection, EventDetail detail, AuthenticatedPrincipal actor)
			throws SQLException {
		if (detail.processes().stream().anyMatch(process -> process.state() != ProcessState.COMPLETED)
				|| detail.stages().stream().anyMatch(stage -> stage.type() != CalibrationStageType.COMPLETION
						&& stage.state() != StageState.COMPLETED)) {
			throw new IllegalArgumentException("All required calibration stages and processes must be completed");
		}
		try (var q = connection.prepareStatement("""
				WITH result AS (
				    SELECT r.id FROM bms.calibration_step s
				    JOIN bms.calibration_step p ON p.parent_stage_id=s.id AND p.step_type='CONTROLLED_DISCHARGE'
				    JOIN bms.calibration_run r ON r.id=p.current_run_id AND r.parent_stage_run_id=s.current_run_id
				    JOIN bms.calibration_runtime rt ON rt.run_id=r.id AND rt.endpoint_sample_id=r.report_selected_sample_id
				    WHERE s.event_id=? AND s.step_type='DISCHARGE' AND r.state='COMPLETED'
				        AND (CASE WHEN ? THEN rt.endpoint_endpoint_type='CUTOFF' AND rt.endpoint_corrected_ah>0
				                  ELSE rt.endpoint_endpoint_type='TARGET_DOD' AND rt.endpoint_result_method='PARTIAL_DOD_COMPARISON'
				             END)
				        AND rt.safety_frozen_used_ah IS NULL
				), finish AS (
				    UPDATE bms.calibration_run r SET state='COMPLETED',finished_at=now(),result='PASS',
				        report_result_run_id=result.id,included_in_report=true
				    FROM result WHERE r.id=(SELECT current_stage_run_id FROM bms.calibration_event WHERE id=?)
				    RETURNING r.id,r.step_id
				), event AS (
				    UPDATE bms.calibration_event e SET status='COMPLETED',closed_at=now(),
				        current_stage_run_id=NULL,event_version=event_version+1,
				        report_final_event_version=event_version+1,report_report_schema_version=2,report_final_status='COMPLETED'
				    FROM finish WHERE e.id=? RETURNING e.id,e.event_version
				), approve AS (
				    UPDATE bms.calibration_run r SET approved_at=now(),approval_completed_event_version=e.event_version,
				        included_in_report=true FROM event e CROSS JOIN result WHERE r.id=result.id
				), action AS (
				    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
				        actor_role_at_action,command_code,outcome)
				    SELECT now(),'ACCOUNT',a.id,a.display_name,a.bms_role,'CLOSE_EVENT','SUCCESS'
				    FROM bms.account a CROSS JOIN event WHERE a.id=? AND a.enabled RETURNING id
				)
				INSERT INTO bms.calibration_action (action_id,event_id,step_id,run_id,event_action_order,
				    resulting_event_version,event_state_before,event_state_after,scope_order,scope_kind,effect_kind)
				SELECT a.id,e.id,f.step_id,result.id,(SELECT COALESCE(max(event_action_order),-1)+1
				    FROM bms.calibration_action WHERE event_id=e.id),e.event_version,
				    'ACTIVE','COMPLETED',0,'EVENT','BASELINE_APPROVAL'
				FROM action a CROSS JOIN event e CROSS JOIN finish f CROSS JOIN result
				RETURNING run_id,action_id
				""")) {
			q.setLong(1, detail.event().id());
			boolean initialBaseline = detail.event().eventType() == CalibrationEventType.INITIAL_BASELINE;
			q.setBoolean(2, initialBaseline);
			q.setLong(3, detail.event().id());
			q.setLong(4, detail.event().id());
			q.setObject(5, actor.id());
			try (var result = q.executeQuery()) {
				if (!result.next()) throw new IllegalArgumentException("A valid discharge result is required for approval");
				if (initialBaseline) {
					publishR3Baseline(connection, detail.event().stringId(), result.getLong("run_id"),
							result.getLong("action_id"));
				}
			}
		}
		try (var publishSoh = connection.prepareStatement("SELECT bms.publish_asset_event_soh(?)")) {
			publishSoh.setLong(1, detail.event().id());
			publishSoh.execute();
		}
		return readR3Detail(connection, detail.event().id());
	}

	private static void publishR3Baseline(Connection connection, UUID stringId, long runId, long actionId)
			throws SQLException {
		try (var publish = connection.prepareStatement("SELECT bms.publish_initial_baseline_curve(?)")) {
			publish.setLong(1, runId);
			publish.execute();
		}
		try (var select = connection.prepareStatement("""
				WITH selected AS (
				    UPDATE bms.battery_string SET active_baseline_run_id=?,baseline_selection_epoch=baseline_selection_epoch+1
				    WHERE id=? AND active_baseline_run_id IS NULL RETURNING id,baseline_selection_epoch
				)
				INSERT INTO bms.string_change (action_id,string_id,change_kind,observation_state,
				    after_baseline_run_id,before_selection_epoch,after_selection_epoch)
				SELECT ?,id,'BASELINE','KNOWN',?,baseline_selection_epoch-1,baseline_selection_epoch FROM selected
				""")) {
			select.setLong(1, runId);
			select.setObject(2, stringId);
			select.setLong(3, actionId);
			select.setLong(4, runId);
			if (select.executeUpdate() == 1) {
				R3SocEstimatorCheckpointRepository.clearLocked(connection, stringId);
			}
		}
	}

	public EventDetail selectR3Baseline(UUID stringId, long eventId, AuthenticatedPrincipal actor) throws SQLException {
		if (!this.database.usesR3Schema()) throw new UnsupportedOperationException("Baseline selection requires R3");
		try (var connection = this.database.getConnection()) {
			return transaction(connection, c -> {
				lockR3ConfiguredString(c, stringId);
				var detail = readR3Detail(c, eventId);
				var curve = detail.referenceCurve();
				if (!stringId.equals(detail.event().stringId()) || curve == null) {
					throw new IllegalArgumentException("Select an approved Initial Baseline for this battery string");
				}
				if (curve.activeBaseline()) return detail;
				try (var open = c.prepareStatement("""
						SELECT 1 FROM bms.calibration_event WHERE string_id=? AND closed_at IS NULL
						    AND event_type IN ('SIX_MONTH_INSPECTION','PERIODIC_DISCHARGE') LIMIT 1
						""")) {
					open.setObject(1, stringId);
					try (var row = open.executeQuery()) {
						if (row.next()) throw new CalibrationConflictException("A six-month inspection is still open");
					}
				}
				try (var update = c.prepareStatement("""
						WITH previous AS (
						    SELECT id,active_baseline_run_id,baseline_selection_epoch
						    FROM bms.battery_string WHERE id=?
						), changed AS (
						    UPDATE bms.battery_string b SET active_baseline_run_id=r.id,
						        baseline_selection_epoch=b.baseline_selection_epoch+1
						    FROM previous p CROSS JOIN bms.calibration_run r
						    WHERE b.id=p.id AND r.step_id=? AND r.attempt_number=? AND r.result_published_at IS NOT NULL
						    RETURNING b.id,b.active_baseline_run_id,b.baseline_selection_epoch
						), audit AS (
						    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
						        actor_role_at_action,command_code,outcome)
						    SELECT now(),'ACCOUNT',a.id,a.display_name,a.bms_role,'SELECT_BASELINE','SUCCESS'
						    FROM bms.account a CROSS JOIN changed WHERE a.id=? AND a.enabled AND a.bms_role='PLATFORM_ADMIN'
						    RETURNING id
						)
						INSERT INTO bms.string_change (action_id,string_id,change_kind,observation_state,
						    before_baseline_run_id,after_baseline_run_id,before_selection_epoch,after_selection_epoch)
						SELECT a.id,p.id,'BASELINE','KNOWN',p.active_baseline_run_id,ch.active_baseline_run_id,
						    p.baseline_selection_epoch,ch.baseline_selection_epoch
						FROM audit a CROSS JOIN previous p CROSS JOIN changed ch
						""")) {
					update.setObject(1, stringId);
					update.setLong(2, curve.calibrationProcessId());
					update.setInt(3, curve.processAttemptNumber());
					update.setObject(4, actor.id());
					if (update.executeUpdate() != 1) throw new SQLException("Unable to record baseline selection");
				}
				R3SocEstimatorCheckpointRepository.clearLocked(c, stringId);
				return readR3Detail(c, eventId);
			});
		}
	}

	private static EventDetail redoR3Stage(Connection connection, RedoStageCommand command, AuthenticatedPrincipal actor)
			throws SQLException {
		try (var lock = connection.prepareStatement("SELECT id FROM bms.calibration_event WHERE id=? FOR UPDATE")) {
			lock.setLong(1, command.calibrationEventId());
			try (var row = lock.executeQuery()) {
				if (!row.next()) throw new IllegalArgumentException("Calibration event was not found");
			}
		}
		var detail = readR3Detail(connection, command.calibrationEventId());
		CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
		if (detail.event().closedAt() != null || !isOpenForRedo(detail.event().status())
				|| detail.event().currentStageId() == null) {
			throw new CalibrationConflictException("Only open calibration events can redo a stage");
		}
		var current = requireCurrentStage(detail, detail.event().currentStageId());
		var target = detail.stages().stream().filter(stage -> stage.id() == command.calibrationStageId())
				.findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown calibration stage"));
		if (!isSafetyStoppedDischarge(detail, current, target)
				&& (target.state() != StageState.COMPLETED || target.order() >= current.order())) {
			throw new IllegalArgumentException("Only an earlier completed stage or safety-stopped current discharge can be redone");
		}
		boolean dischargeInProgress = detail.processes().stream().anyMatch(process ->
				process.calibrationStageId() == current.id() && "CONTROLLED_DISCHARGE".equals(process.type())
						&& (process.state() == ProcessState.ACTIVE || process.state() == ProcessState.BLOCKED)
						&& (process.dischargeRuntime() == null || !process.dischargeRuntime().isJsonObject()
								|| !"STOP_CONFIRMED".equals(string(process.dischargeRuntime().getAsJsonObject(), "safetyState"))));
		if (dischargeInProgress) throw new IllegalArgumentException("Confirm discharge has stopped before redoing a stage");
		var reason = requireText(command.reason(), "reason");
		try (var redo = connection.prepareStatement("""
				WITH affected AS (
				    SELECT step.id,step.current_run_id FROM bms.calibration_step step
				    LEFT JOIN bms.calibration_step parent ON parent.id=step.parent_stage_id
				    WHERE COALESCE(parent.event_id,step.event_id)=? AND COALESCE(parent.step_order,step.step_order)>=?
				), stopped AS (
				    UPDATE bms.calibration_run run SET state='FAILED',finished_at=now(),execution_epoch=execution_epoch+1
				    FROM affected a WHERE run.id=a.current_run_id AND run.state IN ('ACTIVE','BLOCKED','READY','REVALIDATION_REQUIRED')
				), new_run AS (
				    INSERT INTO bms.calibration_run (step_id,attempt_number,state,execution_epoch,started_at,included_in_report)
				    SELECT ?,COALESCE(max(attempt_number),0)+1,'ACTIVE',1,now(),false
				    FROM bms.calibration_run WHERE step_id=? RETURNING id,step_id
				), reset AS (
				    UPDATE bms.calibration_step s SET current_run_id=CASE WHEN s.id=r.step_id THEN r.id END
				    FROM affected a CROSS JOIN new_run r WHERE s.id=a.id
				), event AS (
				    UPDATE bms.calibration_event e SET status='ACTIVE',current_stage_run_id=r.id,event_version=event_version+1
				    FROM new_run r WHERE e.id=? RETURNING e.id,e.event_version
				), action AS (
				    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
				        actor_role_at_action,command_code,outcome,reason)
				    SELECT now(),'ACCOUNT',id,display_name,bms_role,'REDO_STAGE','SUCCESS',?
				    FROM bms.account WHERE id=? AND enabled RETURNING id
				)
				INSERT INTO bms.calibration_action (action_id,event_id,step_id,run_id,event_action_order,resulting_event_version,
				    event_state_before,event_state_after,run_state_before,run_state_after,scope_order,scope_kind,effect_kind)
				SELECT a.id,e.id,r.step_id,r.id,(SELECT COALESCE(max(event_action_order),-1)+1
				    FROM bms.calibration_action WHERE event_id=e.id),e.event_version,?,'ACTIVE',
				    ?,'ACTIVE',0,'RUN','LIFECYCLE' FROM action a CROSS JOIN event e CROSS JOIN new_run r
				""")) {
			redo.setLong(1, detail.event().id());
			redo.setInt(2, target.order());
			redo.setLong(3, target.id());
			redo.setLong(4, target.id());
			redo.setLong(5, detail.event().id());
			redo.setString(6, reason);
			redo.setObject(7, actor.id());
			redo.setString(8, detail.event().status().name());
			redo.setString(9, target.state().name());
			if (redo.executeUpdate() != 1) throw new SQLException("Unable to record R3 stage redo");
		}
		return readR3Detail(connection, detail.event().id());
	}

	private static boolean isSafetyStoppedDischarge(EventDetail detail, Stage current, Stage target) {
		return target.id() == current.id() && target.type() == CalibrationStageType.DISCHARGE
				&& target.state() == StageState.BLOCKED && detail.processes().stream()
						.anyMatch(process -> process.calibrationStageId() == target.id()
								&& "CONTROLLED_DISCHARGE".equals(process.type()) && process.dischargeRuntime() != null
								&& process.dischargeRuntime().isJsonObject()
								&& "STOP_CONFIRMED".equals(string(process.dischargeRuntime().getAsJsonObject(), "safetyState")));
	}

	public EventDetail redoStage(RedoStageCommand command, AuthenticatedPrincipal actor) throws SQLException {
		try (var connection = this.database.getConnection()) {
			return transaction(connection, c -> {
				if (this.database.usesR3Schema()) return redoR3Stage(c, command, actor);
				var detail = loadDetail(c, command.calibrationEventId(), true);
				CalibrationCommandValidator.requireVersion(detail, command.expectedEventVersion());
				if (detail.event().closedAt() != null || !isOpenForRedo(detail.event().status())) {
					throw new CalibrationConflictException("Only open calibration events can redo a stage");
				}
				var reason = requireText(command.reason(), "reason");
				var current = detail.stages().stream()
						.filter(stage -> detail.event().currentStageId() != null
								&& stage.id() == detail.event().currentStageId()).findFirst()
						.orElseThrow(() -> new CalibrationConflictException("Current calibration stage is unavailable"));
				var target = detail.stages().stream().filter(stage -> stage.id() == command.calibrationStageId()).findFirst()
						.orElseThrow(() -> new IllegalArgumentException("Unknown calibration stage"));
				if (!isSafetyStoppedDischarge(detail, current, target)
						&& (target.state() != StageState.COMPLETED || target.order() >= current.order())) {
					throw new IllegalArgumentException("Only an earlier completed stage or safety-stopped current discharge can be redone");
				}
				int attempt = integer(target.properties(), "attemptNumber", 0) + 1;
				// The schema normally makes terminal stages immutable. Authorize only this
				// locked event and the target/later stage range for this transaction; the
				// trigger still rejects every mutation once the event is closed.
				try (var authorize = c.prepareStatement("""
					SELECT set_config('bms.calibration.redo_event_id',?,true),
						set_config('bms.calibration.redo_stage_order',?,true)
					""")) {
					authorize.setString(1, Long.toString(detail.event().id()));
					authorize.setString(2, Integer.toString(target.order()));
					authorize.execute();
				}
				// Clear the old current stage before activating the target. PostgreSQL checks
				// the partial one-ACTIVE-stage index row by row, so a single CASE update can
				// transiently create two ACTIVE rows depending on its physical row order.
				for(var resetStage:detail.stages())if(resetStage.order()>=target.order()){
					CalibrationStageSettingsRepository.reset(c,resetStage.id(),integer(resetStage.properties(),"attemptNumber",0)+1);
					CalibrationListsRepository.writeStageBlockers(c,resetStage.id(),null);
				}
				try (var reset = c.prepareStatement("""
					UPDATE bms.calibration_stage SET state='NOT_STARTED',
						result=NULL,blocker_code=NULL,started_at=NULL,
						completed_at=NULL,completed_by=NULL,updated_at=now()
					WHERE calibration_event_id=? AND stage_order>=?
					""")) {
					reset.setLong(1, detail.event().id());
					reset.setInt(2, target.order());
					reset.executeUpdate();
				}
				try (var resetProcesses = c.prepareStatement("""
					UPDATE bms.calibration_process process SET state='NOT_STARTED',started_at=NULL,completed_at=NULL,
						started_by=NULL,completed_by=NULL,
						attempt_number=attempt_number+1,updated_at=now()
					FROM bms.calibration_stage stage
					WHERE process.calibration_stage_id=stage.id AND stage.calibration_event_id=? AND stage.stage_order>=?
					""")) {
					resetProcesses.setLong(1, detail.event().id());
					resetProcesses.setInt(2, target.order());
					resetProcesses.executeUpdate();
				}
				try (var activate = c.prepareStatement("""
					UPDATE bms.calibration_stage SET state='ACTIVE',
						started_at=now(),updated_at=now()
					WHERE id=?
					""")) {
					activate.setLong(1, target.id());
					activate.executeUpdate();
				}
				long newVersion = detail.event().eventVersion() + 1;
				try(var update=c.prepareStatement("UPDATE bms.calibration_event SET status='ACTIVE',current_stage_id=?,event_version=?,updated_at=now() WHERE id=?")){
					update.setLong(1,target.id());update.setLong(2,newVersion);update.setLong(3,detail.event().id());update.executeUpdate();
				}
				CalibrationListsRepository.writeEventBlockers(c,detail.event().id(),List.of());
				CalibrationListsRepository.writeEventMissingEvidence(c,detail.event().id(),initialMissingEvidence(detail.event().eventType()));
				var evidence = new JsonObject();
				evidence.addProperty("attemptNumber", attempt);
				evidence.addProperty("previousCurrentStageId", current.id());
				appendTransition(c, detail.event().id(), target.id(), target.state().name(), "ACTIVE", "REDO_STAGE",
						reason, actor, newVersion, 0, evidence);
				return loadDetail(c, detail.event().id(), false);
			});
		}
	}

	public List<WorkerEvent> activeWorkerEvents() throws SQLException {
		if (this.database.usesR3Schema()) {
			try (var connection = this.database.getConnection()) {
				connection.setReadOnly(true);
				connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
				connection.setAutoCommit(false);
				var events = new ArrayList<>(activeR3BoostRuns(connection));
				events.addAll(activeR3DischargeRuns(connection));
				events.addAll(activeR3MonthlyRuns(connection));
				connection.commit();
				return events;
			}
		}
		var incompatibleEventIds = incompatibleActiveWorkerEventIds();
		try (var connection = this.database.getConnection()) {
			return activeWorkerEvents(connection, incompatibleEventIds);
		}
	}

	private static List<WorkerEvent> activeR3MonthlyRuns(Connection connection) throws SQLException {
		var result = new ArrayList<WorkerEvent>();
		try (var q = connection.prepareStatement("""
				SELECT e.id,s.id,previous.event_id,previous.current_a,previous.measured_at
				FROM bms.calibration_event e JOIN bms.calibration_run r ON r.id=e.current_stage_run_id
				JOIN bms.calibration_step s ON s.id=r.step_id
				LEFT JOIN LATERAL (
				    SELECT old.id AS event_id,rt.inspection_float_current_a AS current_a,
				        rt.evaluated_captured_at AS measured_at
				    FROM bms.calibration_event old JOIN bms.calibration_step step ON step.event_id=old.id
				    JOIN bms.calibration_runtime rt ON rt.run_id=step.current_run_id
				    WHERE old.string_id=e.string_id AND old.status='COMPLETED' AND old.event_type='MONTHLY_INSPECTION'
				        AND step.step_type='MONTHLY_INSPECTION' AND rt.quality='VALID'
				    ORDER BY old.closed_at DESC,old.id DESC LIMIT 1
				) previous ON true
				WHERE e.status='ACTIVE' AND r.state='ACTIVE' AND s.step_type='MONTHLY_INSPECTION'
				"""); var rows = q.executeQuery()) {
			while (rows.next()) {
				var detail = readR3Detail(connection, rows.getLong(1));
				var at = rows.getTimestamp(5);
				result.add(new WorkerEvent(detail.event().id(), rows.getLong(2), detail.event().stringId(),
						detail.configuration().stringKey(), detail.configuration(), 1, CalibrationStageType.MONTHLY_INSPECTION,
						StageState.ACTIVE, null, rows.getObject(3, Long.class), number(rows, 4),
						at == null ? null : at.getTime(), null, null, null, null, null));
			}
		}
		return result;
	}

	private static boolean persistR3Monthly(Connection connection, WorkerEvent expected, SampleWrite write)
			throws SQLException {
		var measurement = write.measurement();
		if (measurement == null) return false;
		var assessment = write.evaluation().checkpoint() instanceof InspectionStageMonitor.Checkpoint value ? value : null;
		try (var q = connection.prepareStatement("""
				WITH active AS (
				    SELECT r.id,r.execution_epoch FROM bms.calibration_event e
				    JOIN bms.calibration_run r ON r.id=e.current_stage_run_id
				    WHERE e.id=? AND e.status='ACTIVE' AND r.state='ACTIVE' AND r.step_id=?
				        AND r.started_at<=? FOR UPDATE OF e
				)
				INSERT INTO bms.calibration_runtime AS rt (run_id,monitor_kind,execution_epoch,checkpoint_revision,
				    evaluated_generation,evaluated_sequence,evaluated_captured_at,quality,recommendation,
				    targets_initialized,comparison_initialized,frame_initialized,
				    inspection_string_voltage_v,inspection_midpoint_voltage_v,inspection_float_current_a,
				    inspection_float_current_pass,inspection_ambient_temp_c,inspection_ambient_temp_pass,
				    comparison_previous_float_current_a,comparison_previous_measured_at,
				    comparison_relative_deviation_pct,comparison_comparison_result)
				SELECT id,'INSPECTION',execution_epoch,1,?,?,?,?,?,false,true,false,?,?,?,?,?,?,?,?,?,? FROM active
				ON CONFLICT (run_id) DO UPDATE SET checkpoint_revision=rt.checkpoint_revision+1,
				    evaluated_generation=excluded.evaluated_generation,evaluated_sequence=excluded.evaluated_sequence,
				    evaluated_captured_at=excluded.evaluated_captured_at,quality=excluded.quality,
				    recommendation=excluded.recommendation,inspection_string_voltage_v=excluded.inspection_string_voltage_v,
				    inspection_midpoint_voltage_v=excluded.inspection_midpoint_voltage_v,
				    inspection_float_current_a=excluded.inspection_float_current_a,
				    inspection_float_current_pass=excluded.inspection_float_current_pass,
				    inspection_ambient_temp_c=excluded.inspection_ambient_temp_c,
				    inspection_ambient_temp_pass=excluded.inspection_ambient_temp_pass,
				    comparison_previous_float_current_a=excluded.comparison_previous_float_current_a,
				    comparison_previous_measured_at=excluded.comparison_previous_measured_at,
				    comparison_relative_deviation_pct=excluded.comparison_relative_deviation_pct,
				    comparison_comparison_result=excluded.comparison_comparison_result
				WHERE rt.evaluated_captured_at<excluded.evaluated_captured_at
				    OR (rt.evaluated_captured_at=excluded.evaluated_captured_at AND rt.quality<>excluded.quality)
				""")) {
			var captured = new Timestamp(measurement.capturedAt());
			var previousAt = expected.previousMonthlyMeasuredAt();
			Object[] args = { expected.eventId(), expected.stageId(), captured, measurement.snapshotGeneration(),
					measurement.snapshotSequence(), captured, write.quality(), write.evaluation().recommendation().name(),
					assessment == null ? null : assessment.stringVoltageV(), assessment == null ? null : assessment.midpointVoltageV(),
					assessment == null ? null : assessment.floatCurrentA(), assessment == null ? null : assessment.floatCurrentPass(),
					assessment == null ? null : assessment.ambientTemperatureC(), assessment == null ? null : assessment.ambientTemperaturePass(),
					expected.previousMonthlyFloatCurrentA(), previousAt == null ? null : new Timestamp(previousAt),
					assessment == null ? null : assessment.relativeDeviationPercent(),
					assessment == null ? "UNAVAILABLE" : assessment.comparisonResult().name() };
			for (int j = 0; j < args.length; j++) q.setObject(j + 1, args[j]);
			return q.executeUpdate() == 1;
		}
	}

	private static List<WorkerEvent> activeR3DischargeRuns(Connection connection) throws SQLException {
		var result = new ArrayList<WorkerEvent>();
		try (var q = connection.prepareStatement("""
				SELECT e.id,sr.step_id,p.id,r.id,r.attempt_number,
				    COALESCE((SELECT x.demo_time_scale_factor FROM bms.calibration_step prerequisite
				        JOIN bms.calibration_run x ON x.id=prerequisite.current_run_id
				        WHERE prerequisite.event_id=e.id AND prerequisite.step_type='PREREQUISITES'),1)
				FROM bms.calibration_event e JOIN bms.calibration_run sr ON sr.id=e.current_stage_run_id
				JOIN bms.calibration_step p ON p.parent_stage_id=sr.step_id AND p.step_type='CONTROLLED_DISCHARGE'
				JOIN bms.calibration_run r ON r.id=p.current_run_id AND r.parent_stage_run_id=sr.id
				WHERE e.status='ACTIVE' AND sr.state='ACTIVE' AND r.state='ACTIVE'
				"""); var rows = q.executeQuery()) {
			while (rows.next()) {
				var detail = readR3Detail(connection, rows.getLong(1));
				long processId = rows.getLong(3);
				var process = detail.processes().stream().filter(p -> p.id() == processId).findFirst().orElseThrow();
				var settings = process.configuration().getAsJsonObject();
				var config = detail.configuration().withSafetyFloorVoltagePerCell(settings.get("safetyFloorVoltagePerCell").getAsDouble());
				var checkpoint = R3DischargeCheckpoint.load(connection, rows.getLong(4), config.capacityReferenceAh());
				result.add(new WorkerEvent(detail.event().id(), rows.getLong(2), detail.event().stringId(),
						config.stringKey(), config, rows.getInt(6), CalibrationStageType.DISCHARGE, StageState.ACTIVE,
						null, null, null, null, rows.getLong(3), rows.getInt(5), "CONTROLLED_DISCHARGE",
						ProcessState.ACTIVE, "PERIODIC", settings, GSON.toJsonTree(checkpoint)));
			}
		}
		return result;
	}

	private static List<WorkerEvent> activeR3BoostRuns(Connection connection) throws SQLException {
		var result = new ArrayList<WorkerEvent>();
		try (var query = connection.prepareStatement("""
				SELECT e.id,s.id,p.id,r.attempt_number,r.state,rt.evaluated_generation,rt.evaluated_sequence,
				    rt.evaluated_captured_at,rt.targets_average_cell_temp_c,rt.targets_float_cell_v,
				    rt.targets_float_string_v,rt.targets_boost_cell_v,rt.targets_boost_string_v,
				    rt.charge_max_charge_current_a,rt.charge_started_at,rt.charge_duration_ms
				FROM bms.calibration_event e JOIN bms.calibration_run sr ON sr.id=e.current_stage_run_id
				JOIN bms.calibration_step s ON s.id=sr.step_id
				JOIN bms.calibration_step p ON p.parent_stage_id=s.id AND p.step_type='BOOST_CHARGE_TO_VBOOST'
				JOIN bms.calibration_run r ON r.id=p.current_run_id AND r.parent_stage_run_id=sr.id
				LEFT JOIN bms.calibration_runtime rt ON rt.run_id=r.id AND rt.targets_initialized
				WHERE e.status='ACTIVE' AND e.event_type='INITIAL_BASELINE' AND s.step_type='INITIAL_CHARGE'
				    AND sr.state='ACTIVE' AND r.state='ACTIVE'
				"""); var rows = query.executeQuery()) {
			while (rows.next()) {
				var detail = readR3Detail(connection, rows.getLong(1));
				var config = detail.configuration();
				var generation = rows.getObject(6, UUID.class);
				JsonElement checkpoint = null;
				if (generation != null) {
					var targets = new io.openems.edge.bms.service.calibration.implement.CalibrationCalculations.TemperatureTargets(
							rows.getDouble(9), rows.getDouble(10), rows.getDouble(11), rows.getDouble(12), rows.getDouble(13));
					checkpoint = GSON.toJsonTree(new ChargeStageMonitor.Checkpoint(targets, rows.getDouble(14),
							rows.getTimestamp(15).getTime(), rows.getLong(16), generation, rows.getLong(7),
							rows.getTimestamp(8).getTime()));
				}
				result.add(new WorkerEvent(detail.event().id(), rows.getLong(2), detail.event().stringId(),
						config.stringKey(), config, 1, CalibrationStageType.INITIAL_CHARGE, StageState.ACTIVE,
						null, null, null, null, rows.getLong(3), rows.getInt(4), "BOOST_CHARGE_TO_VBOOST",
						ProcessState.valueOf(rows.getString(5)), "FINAL_SNAPSHOT",
						initialProcessProperties("BOOST_CHARGE_TO_VBOOST", config), checkpoint));
			}
		}
		return List.copyOf(result);
	}

	private static List<WorkerEvent> activeWorkerEvents(Connection connection, Set<Long> incompatibleEventIds)
			throws SQLException {
		var events = new ArrayList<WorkerEvent>();
		try (var query = connection.prepareStatement("""
			SELECT e.id,st.id,e.string_id,s.string_key,bms.calibration_configuration_json(e.id),
				COALESCE((SELECT CASE WHEN bms.calibration_stage_properties(prerequisite.id)->>'demoTimeScaleFactor' IN ('1','60')
					THEN (bms.calibration_stage_properties(prerequisite.id)->>'demoTimeScaleFactor')::integer ELSE 1 END
					FROM bms.calibration_stage prerequisite
					WHERE prerequisite.calibration_event_id=e.id AND prerequisite.stage_type='PREREQUISITES'),1),
				st.stage_type,st.state,bms.calibration_stage_properties(st.id),
				pm.event_id,pm.float_current_a,pm.measurement_time,cp.id,cp.attempt_number,cp.process_type,
				cp.state,cp.sampling_policy,bms.calibration_process_properties(cp.id)
				,bms.calibration_checkpoint_json(rt.id),bms.calibration_checkpoint_json(rt.id)->'perCellState',cutoff.per_cell_state,
				dr.safety_state,dr.frozen_used_ah,bms.calibration_checkpoint_json(rt.id)->'safetyTriggers'
			FROM bms.calibration_event e JOIN bms.calibration_stage st ON st.id=e.current_stage_id
			LEFT JOIN bms.calibration_process cp ON cp.calibration_stage_id=st.id AND cp.state IN ('ACTIVE','BLOCKED')
			JOIN bms.bms_string s ON s.id=e.string_id
			LEFT JOIN LATERAL (
				SELECT pe.id AS event_id,abs(cs.domain_current_a) AS float_current_a,cs.measurement_time
				FROM bms.calibration_event pe
				JOIN bms.calibration_stage ps ON ps.calibration_event_id=pe.id
				JOIN bms.calibration_evidence_sample cs ON cs.calibration_stage_id=ps.id
				WHERE pe.string_id=e.string_id AND pe.id<>e.id AND pe.event_type='MONTHLY_INSPECTION'
					AND pe.status='COMPLETED' AND ps.stage_type='MONTHLY_INSPECTION'
					AND cs.quality='VALID' AND cs.domain_current_a IS NOT NULL
				ORDER BY pe.closed_at DESC NULLS LAST,pe.id DESC,cs.measurement_time DESC,cs.id DESC LIMIT 1
			) pm ON true
			LEFT JOIN bms.calibration_runtime rt
				ON rt.calibration_stage_id=st.id
				AND rt.stage_attempt_number=COALESCE((bms.calibration_stage_properties(st.id)->>'attemptNumber')::integer,0)
				AND rt.calibration_process_id IS NOT DISTINCT FROM cp.id AND rt.attempt_number IS NOT DISTINCT FROM cp.attempt_number
			LEFT JOIN bms.calibration_discharge_runtime dr
				ON dr.calibration_process_id=cp.id AND dr.attempt_number=cp.attempt_number
			LEFT JOIN LATERAL (
				SELECT jsonb_object_agg(crossing.cell_index::text,jsonb_build_object(
					'lastVoltageV',crossing.cutoff_voltage_v,
					'lastRawUsedAh',crossing.cell_usable_capacity_ah,
					'cutoffReached',true,
					'cutoffVoltageV',crossing.cutoff_voltage_v,
					'cellUsableCapacityAh',crossing.cell_usable_capacity_ah)) AS per_cell_state
				FROM bms.calibration_cell_cutoff_crossing crossing
				WHERE crossing.calibration_process_id=cp.id
					AND crossing.process_attempt_number=cp.attempt_number
			) cutoff ON true
			WHERE e.status IN ('ACTIVE','BLOCKED') AND st.state IN ('ACTIVE','BLOCKED')
				AND (e.event_type NOT IN ('INITIAL_BASELINE','SIX_MONTH_INSPECTION') OR cp.id IS NOT NULL)
				AND (dr.safety_state IS NULL OR dr.safety_state<>'STOP_CONFIRMED')
			"""); var result = query.executeQuery()) {
			while (result.next()) {
				long eventId = result.getLong(1);
				if (incompatibleEventIds.contains(eventId)) continue;
				events.add(new WorkerEvent(eventId, result.getLong(2), result.getObject(3, UUID.class),
						result.getString(4), configuration(result.getString(5)), result.getInt(6),
						CalibrationStageType.valueOf(result.getString(7)), StageState.valueOf(result.getString(8)),
						parse(result.getString(9)), result.getObject(10, Long.class), number(result, 11),
						timestampMillis(result.getTimestamp(12)), result.getObject(13, Long.class),
						result.getObject(14, Integer.class),
						result.getString(15),
						result.getString(16) == null ? null : ProcessState.valueOf(result.getString(16)), result.getString(17),
						parse(result.getString(18)), dischargeCheckpoint(parse(result.getString(19)), result.getString(20),
								result.getString(21), result.getString(22), number(result, 23), result.getString(24))));
			}
		}
		return List.copyOf(events);
	}

	private static JsonElement dischargeCheckpoint(JsonElement checkpoint, String perCellState, String cutoffState,
			String safetyState, Double frozenUsedAh, String safetyTriggerCells) {
		if (checkpoint == null || !checkpoint.isJsonObject()) return checkpoint;
		var result = checkpoint.getAsJsonObject().deepCopy();
		var merged = perCellState == null || !parse(perCellState).isJsonObject()
				? new JsonObject() : parse(perCellState).getAsJsonObject().deepCopy();
		var cutoffs = cutoffState == null ? null : parse(cutoffState);
		if (cutoffs != null && cutoffs.isJsonObject()) {
			for (var entry : cutoffs.getAsJsonObject().entrySet()) merged.add(entry.getKey(), entry.getValue().deepCopy());
		}
		result.add("perCellState", merged);
		if (safetyState != null) result.addProperty("safetyState", safetyState);
		if (frozenUsedAh != null) result.addProperty("frozenUsedAh", frozenUsedAh);
		result.add("safetyTriggers", safetyTriggerCells == null ? new JsonArray() : parse(safetyTriggerCells));
		return result;
	}

	/**
	 * An incompatible legacy aggregate remains command-readable so an operator can
	 * abort it, but must not stop polling for other active aggregates.
	 */
	private Set<Long> incompatibleActiveWorkerEventIds() throws SQLException {
		var incompatibleEventIds = new java.util.HashSet<Long>();
		try (var connection = this.database.getConnection()) {
			var eventIds = new ArrayList<Long>();
			try (var query = connection.prepareStatement("""
				SELECT id FROM bms.calibration_event
				WHERE event_type IN ('INITIAL_BASELINE','SIX_MONTH_INSPECTION')
					AND status IN ('ACTIVE','BLOCKED')
				"""); var result = query.executeQuery()) {
				while (result.next()) eventIds.add(result.getLong(1));
			}
			for (var eventId : eventIds) {
				try {
					validateActiveProcessDefinitions(loadDetail(connection, eventId, false));
				} catch (IncompatibleLegacyProcessRuntimeException e) {
					incompatibleEventIds.add(eventId);
					if (this.warnedIncompatibleWorkerEvents.add(eventId)) {
						LOG.warn("Skipping incompatible legacy calibration event {} during worker polling: {}", eventId,
								e.getMessage());
					}
				}
			}
		}
		this.warnedIncompatibleWorkerEvents.retainAll(incompatibleEventIds);
		return incompatibleEventIds;
	}

	/** Atomically deduplicates and stores one worker evaluation without changing eventVersion. */
	private static boolean persistR3BoostEvaluation(Connection connection, WorkerEvent expected, SampleWrite write)
			throws SQLException {
		var measurement = write.measurement();
		var checkpoint = write.evaluation().checkpoint() instanceof ChargeStageMonitor.Checkpoint charge ? charge : null;
		var targets = checkpoint == null ? null : checkpoint.targets();
		try (var statement = connection.prepareStatement("""
				WITH locked AS (
				    SELECT run.id,run.execution_epoch FROM bms.calibration_event e
				    JOIN bms.calibration_run stage_run ON stage_run.id=e.current_stage_run_id
				    JOIN bms.calibration_step process ON process.parent_stage_id=stage_run.step_id
				    JOIN bms.calibration_run run ON run.id=process.current_run_id AND run.parent_stage_run_id=stage_run.id
				    WHERE e.id=? AND e.status='ACTIVE' AND stage_run.step_id=? AND stage_run.state='ACTIVE'
				        AND process.id=? AND process.step_type='BOOST_CHARGE_TO_VBOOST' AND run.attempt_number=?
				        AND run.state='ACTIVE' FOR UPDATE OF e,run
				)
				INSERT INTO bms.calibration_runtime AS prior (run_id,monitor_kind,execution_epoch,checkpoint_revision,
				    evaluated_generation,evaluated_sequence,evaluated_captured_at,evaluated_current_at,quality,recommendation,
				    targets_initialized,comparison_initialized,frame_initialized,targets_average_cell_temp_c,
				    targets_float_cell_v,targets_float_string_v,targets_boost_cell_v,targets_boost_string_v,
				    charge_max_charge_current_a,charge_started_at,charge_duration_ms)
				SELECT id,'CHARGE',execution_epoch,1,?,?,?,?,?,?,?,false,false,?,?,?,?,?,?,?,? FROM locked
				ON CONFLICT (run_id) DO UPDATE SET checkpoint_revision=prior.checkpoint_revision+1,
				    evaluated_generation=excluded.evaluated_generation,evaluated_sequence=excluded.evaluated_sequence,
				    evaluated_captured_at=excluded.evaluated_captured_at,evaluated_current_at=excluded.evaluated_current_at,
				    quality=excluded.quality,recommendation=excluded.recommendation,targets_initialized=excluded.targets_initialized,
				    targets_average_cell_temp_c=excluded.targets_average_cell_temp_c,targets_float_cell_v=excluded.targets_float_cell_v,
				    targets_float_string_v=excluded.targets_float_string_v,targets_boost_cell_v=excluded.targets_boost_cell_v,
				    targets_boost_string_v=excluded.targets_boost_string_v,charge_max_charge_current_a=excluded.charge_max_charge_current_a,
				    charge_started_at=excluded.charge_started_at,charge_duration_ms=excluded.charge_duration_ms
				WHERE excluded.evaluated_captured_at>prior.evaluated_captured_at AND
				    (excluded.evaluated_generation IS DISTINCT FROM prior.evaluated_generation
				        OR excluded.evaluated_sequence>prior.evaluated_sequence)
				""")) {
			Object[] values = { expected.eventId(), expected.stageId(), expected.processId(), expected.processAttemptNumber(),
					measurement.snapshotGeneration(), measurement.snapshotSequence(), new Timestamp(measurement.capturedAt()),
					measurement.currentMeasuredAt() == null ? null : new Timestamp(measurement.currentMeasuredAt()),
					write.quality(), write.evaluation().recommendation().name(), targets != null,
					targets == null ? null : targets.averageCellTemperatureC(),
					targets == null ? null : targets.floatCellVoltageV(), targets == null ? null : targets.floatStringVoltageV(),
					targets == null ? null : targets.boostCellVoltageV(), targets == null ? null : targets.boostStringVoltageV(),
					checkpoint == null ? null : checkpoint.maxChargeCurrentA(),
					checkpoint == null ? null : new Timestamp(checkpoint.startedAt()),
					checkpoint == null ? null : checkpoint.durationMillis() };
			for (int i=0; i<values.length; i++) statement.setObject(i+1, values[i]);
			return statement.executeUpdate() == 1;
		}
	}

	public boolean persistWorkerEvaluation(WorkerEvent expected, SampleWrite write) throws SQLException {
		try (var connection = this.database.getConnection()) {
			return transaction(connection, c -> {
				if (this.database.usesR3Schema()) {
					return switch (expected.stageType()) {
					case DISCHARGE -> R3DischargeCheckpoint.save(c, expected, write);
					case MONTHLY_INSPECTION -> persistR3Monthly(c, expected, write);
					default -> persistR3BoostEvaluation(c, expected, write);
					};
				}
				lockString(c, expected.stringId());
				try (var lock = c.prepareStatement("SELECT current_stage_id,status FROM bms.calibration_event WHERE id=? FOR UPDATE")) {
					lock.setLong(1, expected.eventId());
					try (var result = lock.executeQuery()) {
						if (!result.next() || result.getLong(1) != expected.stageId()
								|| !("ACTIVE".equals(result.getString(2)) || "BLOCKED".equals(result.getString(2)))) {
							return false;
						}
					}
				}
				if (expected.processId() != null && !isActiveProcess(c, expected)) return false;
				Long lastCurrentMeasuredAt = null;
				Long lastPersistedAt = null;
				boolean currentStaleAlreadyPersisted = false;
				boolean stageWasBlocked = false;
				List<String> persistedBlockers = List.of();
				boolean runtimeExists = false;
				String persistedQualitySignature = null;
				UUID runtimeSnapshotGeneration = null;
				Long runtimeSnapshotSequence = null;
				try (var latest = c.prepareStatement("""
					SELECT bms.calibration_process_properties(process.id) #>> '{checkpoint,lastCurrentMeasuredAt}',
						latest.current_measured_at,periodic.created_at,
						COALESCE(jsonb_exists(bms.calibration_stage_blockers(stage.id),'CURRENT_STALE'),false),
						stage.blocker_code IS NOT NULL,bms.calibration_stage_blockers(stage.id),
						runtime.id IS NOT NULL,runtime.last_current_measured_at,
						runtime.last_periodic_persisted_at,jsonb_build_object('quality',runtime.quality_code,'blockers',bms.calibration_runtime_blockers(runtime.id),'currentDirection',runtime.current_direction)::text,
						runtime.snapshot_generation,runtime.snapshot_sequence
					FROM bms.calibration_stage stage
					LEFT JOIN bms.calibration_process process ON process.id=?
					LEFT JOIN bms.calibration_runtime runtime
						ON runtime.calibration_stage_id=stage.id
						AND runtime.stage_attempt_number=COALESCE((bms.calibration_stage_properties(stage.id)->>'attemptNumber')::integer,0)
						AND runtime.calibration_process_id IS NOT DISTINCT FROM process.id
						AND runtime.attempt_number IS NOT DISTINCT FROM process.attempt_number
					LEFT JOIN LATERAL
						(SELECT current_measured_at FROM bms.calibration_evidence_sample
							 WHERE calibration_event_id=? AND calibration_stage_id=?
								AND calibration_process_id IS NOT DISTINCT FROM ?
							 ORDER BY id DESC LIMIT 1) latest ON true
					LEFT JOIN LATERAL
						(SELECT sample.created_at FROM bms.calibration_evidence_sample sample
							 WHERE sample.calibration_event_id=? AND sample.calibration_stage_id=?
								AND sample.calibration_process_id IS NOT DISTINCT FROM ?
								AND (sample.persistence_reason='PERIODIC_SAMPLE'
								OR EXISTS (SELECT 1 FROM bms.calibration_sample_reason reason
									WHERE reason.calibration_sample_id=sample.id
									AND reason.persistence_reason='PERIODIC_SAMPLE'))
							 ORDER BY sample.id DESC LIMIT 1) periodic ON true
					WHERE stage.id=?
					""")) {
					setNullableLong(latest, 1, expected.processId());
					latest.setLong(2, expected.eventId());
					latest.setLong(3, expected.stageId());
					setNullableLong(latest, 4, expected.processId());
					latest.setLong(5, expected.eventId());
					latest.setLong(6, expected.stageId());
					setNullableLong(latest, 7, expected.processId());
					latest.setLong(8, expected.stageId());
					try (var result = latest.executeQuery()) {
						if (result.next()) {
							var persistedMeasuredAt = result.getTimestamp(2);
							lastCurrentMeasuredAt = latestEvaluatedCurrentMeasuredAt(result.getString(1),
									persistedMeasuredAt == null ? null : persistedMeasuredAt.toInstant().toEpochMilli());
							var persistedAt = result.getTimestamp(3);
							lastPersistedAt = persistedAt == null ? null : persistedAt.toInstant().toEpochMilli();
							currentStaleAlreadyPersisted = result.getBoolean(4);
							stageWasBlocked = result.getBoolean(5);
							persistedBlockers = strings(parse(result.getString(6)));
							runtimeExists = result.getBoolean(7);
							if (runtimeExists) {
								var runtimeMeasuredAt = result.getTimestamp(8);
								lastCurrentMeasuredAt = runtimeMeasuredAt == null ? null
										: runtimeMeasuredAt.toInstant().toEpochMilli();
								var runtimePeriodicAt = result.getTimestamp(9);
								lastPersistedAt = runtimePeriodicAt == null ? null
										: runtimePeriodicAt.toInstant().toEpochMilli();
								persistedQualitySignature = result.getString(10);
								runtimeSnapshotGeneration = result.getObject(11, UUID.class);
								runtimeSnapshotSequence = result.getObject(12, Long.class);
							}
						}
					}
				}
				// The worker can poll faster than the calculator publishes snapshots. An
				// immutable snapshot that is already represented by runtime is not a new
				// measurement and must not be re-evaluated as a quality transition. In
				// particular, persisting MEASUREMENT_SEQUENCE_REPEATED here would make a
				// healthy discharge alternate INVALID/VALID on every calculator cycle.
				if (runtimeExists
						&& java.util.Objects.equals(runtimeSnapshotGeneration,
								write.measurement().snapshotGeneration())
						&& java.util.Objects.equals(runtimeSnapshotSequence,
								write.measurement().snapshotSequence())) {
					return false;
				}
				if (CalibrationRetainedCurrentPolicy.shouldSkip(expected.configuration(), write.measurement(),
						write.evaluatedAtMillis(), lastCurrentMeasuredAt, currentStaleAlreadyPersisted)) {
					return false;
				}
				var samplingPolicy = expected.samplingPolicy() == null ? CalibrationProcessDefinition.SamplingPolicy.PERIODIC
						: CalibrationProcessDefinition.SamplingPolicy.valueOf(expected.samplingPolicy());
				int persistenceIntervalSeconds = expected.stageType() == CalibrationStageType.DISCHARGE
						? CalibrationDischargeSampling.wallClockSeconds(expected.demoTimeScaleFactor())
						: expected.configuration().sampleIntervalSeconds();
				String qualitySignature = qualitySignature(write);
				boolean qualityChanged = runtimeExists
						? !parse(persistedQualitySignature).equals(parse(qualitySignature))
						: !persistedBlockers.equals(write.evaluation().blockers().stream().map(Enum::name).toList());
				var persistenceReasons = new ArrayList<>(CalibrationSamplePersistencePolicy.reasonsToPersist(write.evaluation(),
						write.evaluatedAtMillis(), lastPersistedAt, qualityChanged, samplingPolicy,
						persistenceIntervalSeconds));
				if(isDischargeStart(c,expected,write))persistenceReasons.add(0,CalibrationStageEvaluation.PersistenceReason.START_SNAPSHOT);
				var dischargedMilestones=dischargeMilestones(expected,write);
				if (!dischargedMilestones.isEmpty()) persistenceReasons.add(CalibrationStageEvaluation.PersistenceReason.RATED_CAPACITY_MILESTONE);
				boolean dischargeResult=expected.stageType()==CalibrationStageType.DISCHARGE
						&& write.evaluation().recommendation()==CalibrationStageEvaluation.Recommendation.READY_TO_COMPLETE
						&& write.evaluation().blockers().isEmpty();
				if(dischargeResult&&!persistenceReasons.contains(CalibrationStageEvaluation.PersistenceReason.FINAL_SNAPSHOT))
					persistenceReasons.add(CalibrationStageEvaluation.PersistenceReason.FINAL_SNAPSHOT);
				boolean persistSample = !persistenceReasons.isEmpty();
				boolean historyChanged = false;
				Long sampleId = null;
				CutoffBracket bracket=null;
				if(write.evaluation().checkpoint() instanceof DischargeStageMonitor.Checkpoint checkpoint && !checkpoint.newCutoffEndpoints().isEmpty())
					bracket=promoteCutoffBracket(c,expected,write,checkpoint.newCutoffEndpoints());

				if (persistSample) {
					long insertedSampleId = insertSample(c, expected, write, persistenceReasons);
					if (insertedSampleId < 0) {
						sampleId = -insertedSampleId;
					} else {
						sampleId = insertedSampleId;
						var evidenceMilestones=new ArrayList<>(write.evaluation().milestones());
						for(var ah:dischargedMilestones)evidenceMilestones.add(new CalibrationStageEvaluation.Milestone(CalibrationStageEvaluation.MilestoneType.DISCHARGED_AH,ah));
						insertSampleReasons(c, sampleId, persistenceReasons, evidenceMilestones);
						insertCells(c, sampleId, write.measurement(),
								expected.configuration().eventType() != CalibrationEventType.INITIAL_BASELINE);
						historyChanged = true;
					}
				}
				if (write.evaluation().checkpoint() instanceof DischargeStageMonitor.Checkpoint discharge
						&& expected.processId()!=null && !discharge.newCutoffEndpoints().isEmpty()) {
					if (sampleId == null) throw new IllegalStateException("Cutoff endpoint requires a persisted sample");
					historyChanged |= insertCutoffEndpoints(c, expected, write, sampleId, discharge.newCutoffEndpoints(),bracket);
				}
				upsertProcessRuntime(c, expected, write, qualitySignature, lastPersistedAt,
						persistenceReasons.contains(CalibrationStageEvaluation.PersistenceReason.PERIODIC_SAMPLE));

				var blockers = GSON.toJsonTree(write.evaluation().blockers());
				var state = write.evaluation().blockers().isEmpty() ? StageState.ACTIVE : StageState.BLOCKED;
				boolean automaticCompletion = expected.processId() != null && state == StageState.ACTIVE
						&& write.evaluation().recommendation() == CalibrationStageEvaluation.Recommendation.READY_TO_COMPLETE;
				if (expected.processId() != null) {
					updateProcessEvaluation(c, expected, write, state);
					if (isInitialBaselineControlledDischarge(expected)) {
						var capacity = refreshDischargeCapacitySummary(c, expected);
						if (state == StageState.ACTIVE && !isDischargeSafetyLatched(c, expected)
								&& capacity.crossedCellCount() == capacity.configuredCellCount()) {
							if (completeAllCellsControlledDischarge(c, expected)) {
								publishReferenceCurve(c, expected, capacity);
								historyChanged = true;
							}
						}
					}
					if (automaticCompletion && samplingPolicy == CalibrationProcessDefinition.SamplingPolicy.FINAL_SNAPSHOT
							&& allowsAutomaticFinalSnapshotCompletion(expected)) {
						try (var complete = c.prepareStatement("""
							UPDATE bms.calibration_process SET state='COMPLETED',completed_at=now(),updated_at=now()
							WHERE id=? AND state='ACTIVE'
							""")) {
							complete.setLong(1, expected.processId());
							if (complete.executeUpdate() == 1) {
								var evidence = automaticPolicyEvidence(c, expected, sampleId, write);
								appendAutomaticProcessTransition(c, expected.eventId(), expected.stageId(),
										expected.processId(), "ACTIVE", "COMPLETED", "AUTO_FINAL_SNAPSHOT", evidence);
								appendAutomaticStageTransition(c, expected.eventId(), expected.stageId(), "ACTIVE", "ACTIVE",
										"AUTO_FINAL_SNAPSHOT", evidence);
							}
						}
					}
				}
				// The stage-only UI reads this bounded projection. Fresh runtime must be visible
				// even when no durable history reason or event revision was emitted.
				CalibrationStageSettingsRepository.merge(c,expected.stageId(),stageProperties(write.evaluation()));
				boolean blockerStateChanged = (state == StageState.BLOCKED) != stageWasBlocked;
				if (!historyChanged && !blockerStateChanged) return false;
				try(var update=c.prepareStatement("UPDATE bms.calibration_stage SET state=?,blocker_code=?,updated_at=now() WHERE id=? AND state IN ('ACTIVE','BLOCKED')")){
					update.setString(1,state.name());update.setString(2,state==StageState.ACTIVE||write.evaluation().blockers().isEmpty()?null:write.evaluation().blockers().get(0).name());update.setLong(3,expected.stageId());if(update.executeUpdate()!=1)return false;
				}
				var codes=write.evaluation().blockers().stream().map(Enum::name).toList();
				CalibrationListsRepository.writeStageBlockers(c,expected.stageId(),codes);
				try(var update=c.prepareStatement("UPDATE bms.calibration_event SET status=?,measurement_revision=measurement_revision+1,updated_at=now() WHERE id=?")){
					update.setString(1,state==StageState.ACTIVE?"ACTIVE":"BLOCKED");update.setLong(2,expected.eventId());update.executeUpdate();
				}
				CalibrationListsRepository.writeEventBlockers(c,expected.eventId(),codes);
				if (automaticCompletion) autoAdvanceBoostToFloat(c, expected,
						automaticPolicyEvidence(c, expected, sampleId, write), null);
				return true;
			});
		}
	}

	private static boolean isInitialBaselineControlledDischarge(WorkerEvent event) {
		return event.processId() != null && event.processAttemptNumber() != null
				&& event.configuration().eventType() == CalibrationEventType.INITIAL_BASELINE
				&& event.stageType() == CalibrationStageType.DISCHARGE;
	}

	private static boolean isDischargeSafetyLatched(Connection connection, WorkerEvent event) throws SQLException {
		try (var query = connection.prepareStatement("""
			SELECT safety_state FROM bms.calibration_discharge_runtime
			WHERE calibration_process_id=? AND attempt_number=?
			""")) {
			query.setLong(1, event.processId());
			query.setInt(2, event.processAttemptNumber());
			try (var result = query.executeQuery()) {
				return result.next() && !"CLEAR".equals(result.getString(1));
			}
		}
	}

	/**
	 * Rebuilds the capacity projection from immutable cutoff rows. The projection is
	 * never trusted as the completion source; it is refreshed from the authoritative
	 * aggregate in the same worker transaction.
	 */
	private static DischargeCapacitySummary refreshDischargeCapacitySummary(Connection connection,
			WorkerEvent event) throws SQLException {
		int crossedCellCount;
		Double stringSafeUsableCapacityAh;
		Double allCellsEndpointAh;
		try (var query = connection.prepareStatement("""
			SELECT count(*),min(cell_usable_capacity_ah),max(cell_usable_capacity_ah)
			FROM bms.calibration_cell_cutoff_crossing
			WHERE calibration_process_id=? AND process_attempt_number=?
			""")) {
			query.setLong(1, event.processId());
			query.setInt(2, event.processAttemptNumber());
			try (var result = query.executeQuery()) {
				if (!result.next()) throw new IllegalStateException("Discharge capacity aggregate was not returned");
				crossedCellCount = result.getInt(1);
				stringSafeUsableCapacityAh = number(result, 2);
				allCellsEndpointAh = number(result, 3);
			}
		}
		int configuredCellCount = event.configuration().cellCount();
		try (var update = connection.prepareStatement("""
			UPDATE bms.calibration_discharge_runtime
			SET crossed_cell_count=?,configured_cell_count=?,string_safe_usable_capacity_ah=?,
				all_cells_endpoint_ah=?,updated_at=now()
			WHERE calibration_process_id=? AND attempt_number=?
			""")) {
			update.setInt(1, crossedCellCount);
			update.setInt(2, configuredCellCount);
			setNullableDouble(update, 3, stringSafeUsableCapacityAh);
			setNullableDouble(update, 4, allCellsEndpointAh);
			update.setLong(5, event.processId());
			update.setInt(6, event.processAttemptNumber());
			if (update.executeUpdate() != 1) {
				throw new IllegalStateException("Discharge runtime was not available for capacity summary");
			}
		}
		return new DischargeCapacitySummary(crossedCellCount, configuredCellCount,
				stringSafeUsableCapacityAh, allCellsEndpointAh);
	}

	private static boolean completeAllCellsControlledDischarge(Connection connection, WorkerEvent event)
			throws SQLException {
		try (var complete = connection.prepareStatement("""
			UPDATE bms.calibration_process SET state='COMPLETED',completed_at=now(),updated_at=now()
			WHERE id=? AND attempt_number=? AND state='ACTIVE'
			""")) {
			complete.setLong(1, event.processId());
			complete.setInt(2, event.processAttemptNumber());
			if (complete.executeUpdate() != 1) return false;
		}
		appendAutomaticProcessTransition(connection, event.eventId(), event.stageId(), event.processId(),
				"ACTIVE", "COMPLETED", "AUTO_ALL_CELLS_CUTOFF");
		return true;
	}

	/**
	 * Publishes the immutable Initial Baseline curve in the same transaction that
	 * completes ALL_CELLS. A malformed source aggregate throws and therefore rolls
	 * back process completion and the active-baseline pointer together.
	 */
	private static void publishReferenceCurve(Connection connection, WorkerEvent event,
			DischargeCapacitySummary capacity) throws SQLException {
		if (event.configuration().eventType() != CalibrationEventType.INITIAL_BASELINE
				|| event.stageType() != CalibrationStageType.DISCHARGE
				|| event.configuration().capacityReferenceAh() <= 0
				|| capacity.stringSafeUsableCapacityAh() == null || capacity.allCellsEndpointAh() == null
				|| capacity.crossedCellCount() != event.configuration().cellCount()) {
			throw new IllegalStateException("Initial Baseline curve source is incomplete");
		}
		try (var safety = connection.prepareStatement("""
			SELECT process.state,runtime.safety_state,process.process_type
			FROM bms.calibration_process process
			JOIN bms.calibration_discharge_runtime runtime
				ON runtime.calibration_process_id=process.id AND runtime.attempt_number=process.attempt_number
			WHERE process.id=? AND process.calibration_event_id=? AND process.calibration_stage_id=?
				AND process.attempt_number=?
			""")) {
			safety.setLong(1, event.processId());
			safety.setLong(2, event.eventId());
			safety.setLong(3, event.stageId());
			safety.setInt(4, event.processAttemptNumber());
			try (var result = safety.executeQuery()) {
				if (!result.next() || !"COMPLETED".equals(result.getString(1))
						|| !"CLEAR".equals(result.getString(2))
						|| !"CONTROLLED_DISCHARGE".equals(result.getString(3))) {
					throw new IllegalStateException("Initial Baseline curve requires completed safe discharge");
				}
			}
		}

		var candidates = loadCurveSourcePoints(connection, event.processId(), event.processAttemptNumber(),
				event.configuration().capacityReferenceAh());
		var points = withoutDerivedEstimates(
				prepareCurveSourcePoints(candidates, event.configuration().cellCount()));
		try(var insert=connection.prepareStatement("""
			INSERT INTO bms.calibration_discharge_result(process_id,attempt_number,calibration_event_id,string_id,calibration_stage_id,result_schema_version,
			 capacity_reference_ah,string_safe_usable_capacity_ah,all_cells_endpoint_ah,cell_count,point_count)
			VALUES(?,?,?,?,?,1,?,?,?,?,?) ON CONFLICT DO NOTHING
			""")){
			insert.setLong(1,event.processId());insert.setInt(2,event.processAttemptNumber());insert.setLong(3,event.eventId());insert.setObject(4,event.stringId());insert.setLong(5,event.stageId());
			insert.setDouble(6,event.configuration().capacityReferenceAh());insert.setDouble(7,capacity.stringSafeUsableCapacityAh());insert.setDouble(8,capacity.allCellsEndpointAh());
			insert.setInt(9,event.configuration().cellCount());insert.setInt(10,points.size());if(insert.executeUpdate()!=1)throw new IllegalStateException("Discharge result already published for this attempt");
		}
		insertCurvePoints(connection,event.processId(),event.processAttemptNumber(),points);
		try(var activate=connection.prepareStatement("""
			INSERT INTO bms.calibration_active_baseline(string_id,process_id,process_attempt_number,calibration_event_id,activated_at)
			VALUES(?,?,?,?,now()) ON CONFLICT(string_id) DO UPDATE SET process_id=EXCLUDED.process_id,
			 process_attempt_number=EXCLUDED.process_attempt_number,calibration_event_id=EXCLUDED.calibration_event_id,activated_at=EXCLUDED.activated_at
			""")){
			activate.setObject(1,event.stringId());activate.setLong(2,event.processId());activate.setInt(3,event.processAttemptNumber());activate.setLong(4,event.eventId());activate.executeUpdate();
		}
	}

	public static List<CurveSourcePoint> prepareCurveSourcePoints(List<CurveSourcePoint> candidates, int cellCount) {
		var byCell = new LinkedHashMap<Integer, List<CurveSourcePoint>>();
		for (var candidate : candidates) {
			if (!(candidate.cellUsableCapacityAh() > 0) || !Double.isFinite(candidate.cellUsableCapacityAh())) {
				throw new IllegalStateException("Reference curve cell capacity must be positive and finite");
			}
			byCell.computeIfAbsent(candidate.cellIndex(), ignored -> new ArrayList<>()).add(candidate);
		}
		if (byCell.size() != cellCount) {
			throw new IllegalStateException("Reference curve is missing one or more configured cells");
		}
		var points = new ArrayList<CurveSourcePoint>();
		for (int cellIndex = 1; cellIndex <= cellCount; cellIndex++) {
			var source = byCell.get(cellIndex);
			if (source == null || source.stream().noneMatch(CurveSourcePoint::cutoff)) {
				throw new IllegalStateException("Reference curve is missing cutoff endpoint for cell " + cellIndex);
			}
			var bySample = new LinkedHashMap<Long, CurveSourcePoint>();
			for (var candidate : source) {
				if (candidate.dischargedAh() > candidate.cellUsableCapacityAh() + 1e-9) continue;
				var previous = bySample.get(candidate.sampleId());
				if (previous == null || candidate.cutoff()) bySample.put(candidate.sampleId(), candidate);
			}
			var deduped = new LinkedHashMap<String, CurveSourcePoint>();
			for (var candidate : bySample.values()) {
				var key = Double.toString(candidate.milestonePercent());
				var previous = deduped.get(key);
				if (previous == null || candidate.cutoff()) deduped.put(key, candidate);
			}
			var ordered = new ArrayList<>(deduped.values());
			ordered.sort(Comparator.comparingDouble(CurveSourcePoint::dischargedAh)
					.thenComparingLong(CurveSourcePoint::sampleId));
			if (ordered.isEmpty() || ordered.stream().noneMatch(CurveSourcePoint::cutoff)) {
				throw new IllegalStateException("Reference curve has no usable cutoff endpoint for cell " + cellIndex);
			}
			points.addAll(ordered);
		}
		return List.copyOf(points);
	}

	/**
	 * Removes transient calculator estimates from a newly published baseline curve.
	 * Capacity/cutoff and physical Vcurve measurements are the source evidence.
	 */
	public static List<CurveSourcePoint> withoutDerivedEstimates(List<CurveSourcePoint> points) {
		return points.stream().map(point -> new CurveSourcePoint(point.cellIndex(), point.sampleId(),
				point.milestonePercent(), point.dischargedAh(), point.cellVoltageV(), point.cellTemperatureC(),
				point.cellResistanceUohm(), null, null, point.stringVoltageV(), point.averageVoltageV(),
				point.quality(), point.cellUsableCapacityAh(), point.cutoff())).toList();
	}

	public static List<CurveSourcePoint> loadCurveSourcePoints(Connection connection, long processId, int processAttemptNumber,
			double capacityReferenceAh) throws SQLException {
		var points = new ArrayList<CurveSourcePoint>();
		try (var query = connection.prepareStatement("""
			WITH source AS (
				SELECT crossing.cell_index,sample.id AS sample_id,CASE WHEN reason.persistence_reason='START_SNAPSHOT' THEN 0 WHEN reason.persistence_reason IN ('DISCHARGE_10AH','RATED_CAPACITY_MILESTONE') THEN reason.milestone_value/?*100 ELSE reason.milestone_value END::double precision AS milestone,
					sample.raw_used_ah::double precision AS discharged_ah,cell.voltage_v::double precision,
					cell.temperature_c::double precision,cell.resistance_uohm,cell.soc_pct::double precision,
					cell.soh_pct::double precision,sample.string_voltage_v::double precision,
					sample.average_voltage_v::double precision,sample.quality,
					crossing.cell_usable_capacity_ah::double precision AS cell_capacity,false AS cutoff
				FROM bms.calibration_cell_cutoff_crossing crossing
				JOIN bms.calibration_evidence_sample sample ON sample.calibration_process_id=crossing.calibration_process_id
					AND sample.process_attempt_number=crossing.process_attempt_number
				JOIN bms.calibration_sample_reason reason ON reason.calibration_sample_id=sample.id
					AND reason.persistence_reason IN ('START_SNAPSHOT','DOD_MILESTONE_5_PERCENT','DISCHARGE_10AH','RATED_CAPACITY_MILESTONE')
				JOIN bms.calibration_evidence_cell cell ON cell.calibration_sample_id=sample.id
					AND cell.cell_index=crossing.cell_index
				WHERE crossing.calibration_process_id=? AND crossing.process_attempt_number=?
					AND sample.quality='VALID' AND cell.quality IN ('VALID','FRESH') AND sample.raw_used_ah IS NOT NULL
					AND cell.voltage_v IS NOT NULL AND (reason.milestone_value IS NOT NULL OR reason.persistence_reason='START_SNAPSHOT')
				UNION ALL
				SELECT crossing.cell_index,sample.id,
					(sample.raw_used_ah/?*100)::double precision,sample.raw_used_ah::double precision,
					cell.voltage_v::double precision,cell.temperature_c::double precision,cell.resistance_uohm,
					cell.soc_pct::double precision,cell.soh_pct::double precision,
					sample.string_voltage_v::double precision,sample.average_voltage_v::double precision,sample.quality,
					crossing.cell_usable_capacity_ah::double precision,true
				FROM bms.calibration_cell_cutoff_crossing crossing
				JOIN bms.calibration_evidence_sample sample ON sample.id=crossing.after_sample_id
				JOIN bms.calibration_evidence_cell cell ON cell.calibration_sample_id=sample.id
					AND cell.cell_index=crossing.cell_index
				WHERE crossing.calibration_process_id=? AND crossing.process_attempt_number=?
					AND sample.quality='VALID' AND cell.quality IN ('VALID','FRESH') AND sample.raw_used_ah IS NOT NULL
					AND cell.voltage_v IS NOT NULL
			)
			SELECT cell_index,sample_id,milestone,discharged_ah,voltage_v,temperature_c,resistance_uohm,
				soc_pct,soh_pct,string_voltage_v,average_voltage_v,quality,cell_capacity,cutoff
			FROM source ORDER BY cell_index,discharged_ah,sample_id,cutoff
			""")) {
			query.setDouble(1,capacityReferenceAh);
			query.setLong(2, processId);
			query.setInt(3, processAttemptNumber);
			query.setDouble(4, capacityReferenceAh);
			query.setLong(5, processId);
			query.setInt(6, processAttemptNumber);
			try (var result = query.executeQuery()) {
				while (result.next()) points.add(new CurveSourcePoint(result.getInt(1), result.getLong(2),
						result.getDouble(3), result.getDouble(4), result.getDouble(5), number(result, 6),
						result.getObject(7, Integer.class), number(result, 8), number(result, 9), number(result, 10),
						number(result, 11), result.getString(12), result.getDouble(13), result.getBoolean(14)));
			}
		}
		return points;
	}

	private static void insertCurvePoints(Connection connection, long processId,int attempt,
			List<CurveSourcePoint> points) throws SQLException {
		try (var insert = connection.prepareStatement("""
			INSERT INTO bms.calibration_discharge_curve_point
				(process_id,attempt_number,cell_index,point_order,calibration_sample_id,milestone_percent,
				 normalized_actual_dod_percent,discharged_ah,cell_voltage_v,cell_temperature_c,
				 cell_resistance_uohm,cell_soc_pct,cell_soh_pct,string_voltage_v,average_voltage_v,quality,usable)
			VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,true)
			""")) {
			var orderByCell = new java.util.HashMap<Integer, Integer>();
			for (var point : points) {
				insert.setLong(1,processId);insert.setInt(2,attempt);
				insert.setInt(3, point.cellIndex());
				insert.setInt(4, orderByCell.merge(point.cellIndex(), 1, Integer::sum) - 1);
				insert.setLong(5, point.sampleId());
				insert.setDouble(6, point.milestonePercent());
				insert.setDouble(7, point.dischargedAh() / point.cellUsableCapacityAh() * 100.0);
				insert.setDouble(8, point.dischargedAh());
				insert.setDouble(9, point.cellVoltageV());
				setNullableDouble(insert, 10, point.cellTemperatureC());
				if (point.cellResistanceUohm() == null) insert.setNull(11, Types.INTEGER);
				else insert.setInt(11, point.cellResistanceUohm());
				// Runtime estimates are not baseline evidence. Keep the legacy columns
				// nullable for one-release read compatibility, but new curves are derived
				// only from capacity/cutoff and physical Vcurve measurements.
				insert.setNull(12, Types.NUMERIC);
				insert.setNull(13, Types.NUMERIC);
				setNullableDouble(insert, 14, point.stringVoltageV());
				setNullableDouble(insert, 15, point.averageVoltageV());
				insert.setString(16, point.quality());
				insert.addBatch();
			}
			insert.executeBatch();
		}
	}

	public static List<InitialBaselineCurveIntegrity.Point> integrityPoints(List<CurveSourcePoint> points) {
		var result = new ArrayList<InitialBaselineCurveIntegrity.Point>(points.size());
		var orderByCell = new java.util.HashMap<Integer, Integer>();
		for (var point : points) {
			int order = orderByCell.merge(point.cellIndex(), 1, Integer::sum) - 1;
			result.add(new InitialBaselineCurveIntegrity.Point(point.cellIndex(), order, point.sampleId(),
					point.milestonePercent(), point.dischargedAh() / point.cellUsableCapacityAh() * 100.0,
					point.dischargedAh(), point.cellVoltageV(), point.cellTemperatureC(), point.cellResistanceUohm(),
					point.cellSocPct(), point.cellSohPct(), point.stringVoltageV(), point.averageVoltageV(),
					point.quality(), true, point.cutoff()));
		}
		return List.copyOf(result);
	}

	public static record CurveSourcePoint(int cellIndex, long sampleId, double milestonePercent, double dischargedAh,
			double cellVoltageV, Double cellTemperatureC, Integer cellResistanceUohm, Double cellSocPct,
			Double cellSohPct, Double stringVoltageV, Double averageVoltageV, String quality,
			double cellUsableCapacityAh, boolean cutoff) {
	}

	private record DischargeCapacitySummary(int crossedCellCount, int configuredCellCount,
			Double stringSafeUsableCapacityAh, Double allCellsEndpointAh) {
	}

	/**
	 * Charge-pair processes use target properties to sequence Boost and Float.
	 * Cool-down completion is selected by its stage type, never by a historical
	 * JSON property, so a stale target cannot keep an in-range thermal process
	 * ACTIVE forever.
	 */
	static boolean allowsAutomaticFinalSnapshotCompletion(WorkerEvent event) {
		if (event.processType() != null) {
			return !Set.of("BOOST_CHARGE_TO_VBOOST", "FLOAT_SETTLEMENT_TO_VFLOAT",
					"RECOVERY_CHARGE_TO_VBOOST", "RECOVERY_FLOAT_STABILIZATION").contains(event.processType());
		}
		// Compatibility for in-memory callers created before WorkerEvent exposed the
		// authoritative process_type column.
		if (event.stageType() == CalibrationStageType.PRE_DISCHARGE_FLOAT) return true;
		if (event.processProperties() == null || !event.processProperties().isJsonObject()) return true;
		var properties = event.processProperties().getAsJsonObject();
		return !properties.has("boostTargetVoltageV") && !properties.has("floatTargetVoltageV");
	}

	/** The worker changes only physical process/stage state; it never sends a charger command. */
	private static void autoAdvanceBoostToFloat(Connection connection, WorkerEvent event, JsonObject completionEvidence,
			AuthenticatedPrincipal actor)
			throws SQLException {
		if (event.processId() == null) return;
		if ("FLOAT_SETTLEMENT_TO_VFLOAT".equals(event.processType())
				|| "RECOVERY_FLOAT_STABILIZATION".equals(event.processType())) {
			if (event.stageType() == CalibrationStageType.INITIAL_CHARGE) {
				completeAutomaticProcess(connection, event, "AUTO_FLOAT_STABLE", completionEvidence, actor);
				return;
			}
			if (finishActiveProcess(connection, event.processId(), actor)) {
				recordProcessCompletion(connection, event, "AUTO_FLOAT_STABLE", completionEvidence, actor);
				appendAutomaticStageTransition(connection, event.eventId(), event.stageId(), "ACTIVE", "ACTIVE",
						"AUTO_FLOAT_STABLE", completionEvidence);
			}
			return;
		}
		if (!"BOOST_CHARGE_TO_VBOOST".equals(event.processType())
				&& !"RECOVERY_CHARGE_TO_VBOOST".equals(event.processType())) return;
		Long nextId = null;
		try (var query = connection.prepareStatement("""
			SELECT id FROM bms.calibration_process WHERE calibration_stage_id=? AND process_order=(
				SELECT process_order+1 FROM bms.calibration_process WHERE id=?) AND state='NOT_STARTED'
			""")) {
			query.setLong(1, event.stageId());
			query.setLong(2, event.processId());
			try (var result = query.executeQuery()) { if (result.next()) nextId = result.getLong(1); }
		}
		if (nextId == null) {
			if (event.stageType() == CalibrationStageType.RECHARGE) {
				autoAdvanceRecoveryBoostToFloat(connection, event, completionEvidence, actor);
			}
			return;
		}
		if (!finishActiveProcess(connection, event.processId(), actor)) return;
		try (var start = connection.prepareStatement("""
			UPDATE bms.calibration_process SET state='ACTIVE',started_at=now(),updated_at=now()
			WHERE id=? AND state='NOT_STARTED'
			""")) {
			start.setLong(1, nextId);
			start.executeUpdate();
		}
		CalibrationListsRepository.writeEventBlockers(connection,event.eventId(),List.of());
		recordProcessCompletion(connection, event, "AUTO_REACHED_VBOOST", completionEvidence, actor);
		appendAutomaticProcessTransition(connection, event.eventId(), event.stageId(), nextId, "NOT_STARTED", "ACTIVE",
				"AUTO_START_FLOAT", appliedPolicyEvidence(connection, nextId));
		appendAutomaticStageTransition(connection, event.eventId(), event.stageId(), "ACTIVE", "ACTIVE",
				"AUTO_START_FLOAT", appliedPolicyEvidence(connection, nextId));
	}

	private static void completeAutomaticProcess(Connection connection, WorkerEvent event, String action,
			JsonElement evidence, AuthenticatedPrincipal actor)
			throws SQLException {
		if (!finishActiveProcess(connection, event.processId(), actor)) return;
		recordProcessCompletion(connection, event, action, evidence, actor);
		appendAutomaticStageTransition(connection, event.eventId(), event.stageId(), "ACTIVE", "ACTIVE", action,
				evidence);
	}

	private static boolean finishActiveProcess(Connection connection, long processId, AuthenticatedPrincipal actor)
			throws SQLException {
		try (var complete = connection.prepareStatement("""
				UPDATE bms.calibration_process SET state='COMPLETED',completed_at=now(),completed_by=?,updated_at=now()
				WHERE id=? AND state='ACTIVE'
				""")) {
			complete.setObject(1, actor == null ? null : actor.id());
			complete.setLong(2, processId);
			return complete.executeUpdate() == 1;
		}
	}

	private static void recordProcessCompletion(Connection connection, WorkerEvent event, String automaticAction,
			JsonElement evidence, AuthenticatedPrincipal actor) throws SQLException {
		if (actor == null) {
			appendAutomaticProcessTransition(connection, event.eventId(), event.stageId(), event.processId(), "ACTIVE",
					"COMPLETED", automaticAction, evidence);
		} else {
			appendProcessTransition(connection, event.eventId(), event.stageId(), event.processId(), "ACTIVE", "COMPLETED",
					"MANUAL_COMPLETION_CONFIRMED", null, actor, eventVersion(connection, event.eventId()), evidence);
		}
	}

	/**
	 * Recovery's Float process belongs to the following persisted stage. Once
	 * Vboost is reached, advance the two persisted stages and start that Float
	 * process as one worker transaction. No charger command or operator
	 * confirmation is implied by this state-only transition.
	 */
	private static void autoAdvanceRecoveryBoostToFloat(Connection connection, WorkerEvent event,
			JsonObject completionEvidence, AuthenticatedPrincipal actor) throws SQLException {
		Long floatStageId = null;
		Long floatProcessId = null;
		try (var query = connection.prepareStatement("""
			SELECT stage.id,process.id FROM bms.calibration_stage stage
			JOIN bms.calibration_process process ON process.calibration_stage_id=stage.id
			WHERE stage.calibration_event_id=? AND stage.stage_type='POST_RECHARGE_FLOAT'
				AND stage.state='NOT_STARTED' AND process.process_order=0 AND process.state='NOT_STARTED'
			""")) {
			query.setLong(1, event.eventId());
			try (var result = query.executeQuery()) {
				if (result.next()) {
					floatStageId = result.getLong(1);
					floatProcessId = result.getLong(2);
				}
			}
		}
		if (floatStageId == null || floatProcessId == null) return;
		if (!finishActiveProcess(connection, event.processId(), actor)) return;
		updateStageState(connection, event.stageId(), "COMPLETED", "PASS", null, "AUTO_REACHED_VBOOST", null,
				new JsonObject());
		try (var activate = connection.prepareStatement("""
			UPDATE bms.calibration_stage SET state='ACTIVE',started_at=now(),updated_at=now()
			WHERE id=? AND state='NOT_STARTED'
			""")) {
			activate.setLong(1, floatStageId);
			if (activate.executeUpdate() != 1) return;
		}
		try (var start = connection.prepareStatement("""
			UPDATE bms.calibration_process SET state='ACTIVE',started_at=now(),updated_at=now()
			WHERE id=? AND state='NOT_STARTED'
			""")) {
			start.setLong(1, floatProcessId);
			if (start.executeUpdate() != 1) throw new IllegalStateException("Recovery Float process was changed concurrently");
		}
		try (var eventUpdate = connection.prepareStatement("""
			UPDATE bms.calibration_event SET status='ACTIVE',current_stage_id=?,updated_at=now()
			WHERE id=?
			""")) {
			eventUpdate.setLong(1, floatStageId);
			eventUpdate.setLong(2, event.eventId());
			eventUpdate.executeUpdate();
		}
		recordProcessCompletion(connection, event, "AUTO_REACHED_VBOOST", completionEvidence, actor);
		appendAutomaticStageTransition(connection, event.eventId(), event.stageId(), "ACTIVE", "COMPLETED",
				"AUTO_REACHED_VBOOST");
		appendAutomaticStageTransition(connection, event.eventId(), floatStageId, "NOT_STARTED", "ACTIVE",
				"AUTO_ACTIVATE_FLOAT_STAGE");
		appendAutomaticProcessTransition(connection, event.eventId(), floatStageId, floatProcessId, "NOT_STARTED", "ACTIVE",
				"AUTO_START_FLOAT", appliedPolicyEvidence(connection, floatProcessId));
		appendAutomaticStageTransition(connection, event.eventId(), floatStageId, "ACTIVE", "ACTIVE",
				"AUTO_START_FLOAT", appliedPolicyEvidence(connection, floatProcessId));
	}

	private static long eventVersion(Connection connection,long eventId)throws SQLException{
		try(var query=connection.prepareStatement("SELECT event_version FROM bms.calibration_event WHERE id=?")){query.setLong(1,eventId);try(var row=query.executeQuery()){if(!row.next())throw new SQLException("Calibration event not found");return row.getLong(1);}}
	}
	private static int processAttempt(Connection connection,long processId)throws SQLException{
		try(var query=connection.prepareStatement("SELECT attempt_number FROM bms.calibration_process WHERE id=?")){query.setLong(1,processId);try(var row=query.executeQuery()){if(!row.next())throw new SQLException("Calibration process not found");return row.getInt(1);}}
	}

	private static void appendAutomaticProcessTransition(Connection connection, long eventId, long stageId, long processId,
			String fromState, String toState, String action) throws SQLException {
		appendAutomaticProcessTransition(connection, eventId, stageId, processId, fromState, toState, action,
				new JsonObject());
	}

	private static void appendAutomaticProcessTransition(Connection connection, long eventId, long stageId, long processId,
			String fromState, String toState, String action, JsonElement evidence) throws SQLException {
		CalibrationAuditFactsRepository.append(connection,eventId,stageId,processId,processAttempt(connection,processId),
				fromState,toState,action,null,null,null,eventVersion(connection,eventId),0,Instant.now(),evidence);
	}

	private static void appendAutomaticStageTransition(Connection connection, long eventId, long stageId,
			String fromState, String toState, String action) throws SQLException {
		appendAutomaticStageTransition(connection, eventId, stageId, fromState, toState, action, new JsonObject());
	}

	private static void appendAutomaticStageTransition(Connection connection, long eventId, long stageId,
			String fromState, String toState, String action, JsonElement evidence) throws SQLException {
		CalibrationAuditFactsRepository.append(connection,eventId,stageId,null,null,fromState,toState,action,null,null,null,
				eventVersion(connection,eventId),0,Instant.now(),evidence);
	}

	private static JsonObject automaticPolicyEvidence(Connection connection, WorkerEvent event, Long sampleId,
			SampleWrite write) throws SQLException {
		var evidence = new JsonObject();
		String processType;
		JsonObject applied;
		try (var query = connection.prepareStatement("SELECT process_type,bms.calibration_process_properties(id) FROM bms.calibration_process WHERE id=?")) {
			query.setLong(1, event.processId());
			try (var result = query.executeQuery()) {
				if (!result.next()) throw new IllegalStateException("Completed process was not found");
				processType = result.getString(1);
				var parsed = parse(result.getString(2));
				applied = parsed != null && parsed.isJsonObject() ? parsed.getAsJsonObject() : new JsonObject();
			}
		}
		evidence.addProperty("processType", processType);
		evidence.addProperty("attemptNumber", event.processAttemptNumber());
		evidence.addProperty("policyRevision", policyRevision(applied));
		evidence.add("appliedPolicy", applied.deepCopy());
		if (sampleId != null) evidence.addProperty("calibrationSampleId", sampleId);
		var measurement = new JsonObject();
		measurement.addProperty("snapshotSequence", write.measurement().snapshotSequence());
		if (write.measurement().domainCurrentA() != null) {
			measurement.addProperty("domainCurrentA", write.measurement().domainCurrentA());
		}
		if (write.measurement().stringVoltageV() != null) {
			measurement.addProperty("stringVoltageV", write.measurement().stringVoltageV());
		}
		measurement.addProperty("configuredCellCount", write.measurement().configuredCellCount());
		evidence.add("finalMeasurement", measurement);
		return evidence;
	}

	/** Marks restart-sensitive stages for explicit operator revalidation. */
	public int requirePhysicalStageRevalidation() throws SQLException {
		try (var connection = this.database.getConnection()) {
			return transaction(connection, c -> {
				if (this.database.usesR3Schema()) return transitionR3Revalidation(c, null, null);
				var ids = new ArrayList<Long>();
				try (var query = c.prepareStatement("""
					SELECT e.id,s.id,e.event_version,s.state FROM bms.calibration_event e
					JOIN bms.calibration_stage s ON s.id=e.current_stage_id
					WHERE e.closed_at IS NULL AND e.status IN ('ACTIVE','BLOCKED') AND s.stage_type IN
						('INITIAL_CHARGE','PRE_DISCHARGE_FLOAT','WAITING_FOR_LOAD','DISCHARGE','LOAD_DISCONNECT','RECHARGE','POST_RECHARGE_FLOAT')
					FOR UPDATE OF e
					"""); var result = query.executeQuery()) {
					while (result.next()) {
						long eventId = result.getLong(1);
						long stageId = result.getLong(2);
						long version = result.getLong(3) + 1;
						ids.add(eventId);
						appendSystemTransition(c, eventId, stageId, result.getString(4),
								"REVALIDATION_REQUIRED", "EDGE_RESTART_REVALIDATION_REQUIRED", version);
					}
				}
				for (var id : ids) {
					try (var stage = c.prepareStatement("""
						UPDATE bms.calibration_stage SET state='REVALIDATION_REQUIRED',updated_at=now()
						WHERE id=(SELECT current_stage_id FROM bms.calibration_event WHERE id=?)
						""")) {
						stage.setLong(1, id);
						stage.executeUpdate();
					}
					try (var event = c.prepareStatement("""
						UPDATE bms.calibration_event SET status='REVALIDATION_REQUIRED',restart_revalidation_required=true,
							event_version=event_version+1,updated_at=now() WHERE id=?
						""")) {
						event.setLong(1, id);
						event.executeUpdate();
					}
				}
				return ids.size();
			});
		}
	}

	private static int transitionR3Revalidation(Connection connection, Long eventId, UUID actor) throws SQLException {
		boolean restarting = eventId == null;
		var filter = restarting ? """
				e.status IN ('ACTIVE','BLOCKED') AND r.state IN ('ACTIVE','BLOCKED')
				AND NOT EXISTS (
				    SELECT 1 FROM bms.calibration_run child JOIN bms.calibration_runtime rt ON rt.run_id=child.id
				    WHERE child.parent_stage_run_id=r.id AND rt.safety_confirmed_action_id IS NOT NULL)
				AND s.step_type IN ('INITIAL_CHARGE','PRE_DISCHARGE_FLOAT','WAITING_FOR_LOAD','DISCHARGE',
				    'LOAD_DISCONNECT','RECHARGE','POST_RECHARGE_FLOAT','BASELINE_CAPTURE')
				""" : "e.id=? AND e.status='REVALIDATION_REQUIRED' AND r.state='REVALIDATION_REQUIRED'";
		var target = restarting ? "REVALIDATION_REQUIRED" : "ACTIVE";
		var action = restarting ? "EDGE_RESTART_REVALIDATION_REQUIRED" : "REVALIDATE_STAGE";
		var auditActor = restarting ? "'SYSTEM',NULL,'Edge',NULL" : "'ACCOUNT',a.id,a.display_name,a.bms_role";
		var auditJoin = restarting ? "" : "JOIN bms.account a ON a.id=? AND a.enabled";
		try (var q = connection.prepareStatement("""
				WITH candidates AS (
				    SELECT e.id,e.status,r.id AS run_id,r.step_id,r.state
				    FROM bms.calibration_event e JOIN bms.calibration_run r ON r.id=e.current_stage_run_id
				    JOIN bms.calibration_step s ON s.id=r.step_id
				    WHERE e.closed_at IS NULL AND %s FOR UPDATE OF e,r
				), runs AS (
				    UPDATE bms.calibration_run r SET state=?
				    FROM candidates p WHERE r.id=p.run_id RETURNING r.id
				), events AS (
				    UPDATE bms.calibration_event e SET status=?,event_version=event_version+1
				    FROM candidates p JOIN runs r ON r.id=p.run_id WHERE e.id=p.id RETURNING e.id,e.event_version
				), audit AS (
				    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
				        actor_role_at_action,command_code,outcome,reason)
				    SELECT now(),%s,?,'SUCCESS',e.id::text FROM events e %s RETURNING id,reason
				)
				INSERT INTO bms.calibration_action (action_id,event_id,step_id,run_id,event_action_order,
				    resulting_event_version,event_state_before,event_state_after,run_state_before,run_state_after,
				    scope_order,scope_kind,effect_kind)
				SELECT a.id,e.id,p.step_id,p.run_id,(SELECT COALESCE(max(event_action_order),-1)+1
				    FROM bms.calibration_action WHERE event_id=e.id),e.event_version,p.status,?,p.state,?,0,'RUN','LIFECYCLE'
				FROM events e JOIN candidates p ON p.id=e.id JOIN audit a ON a.reason=e.id::text
				""".formatted(filter, auditActor, auditJoin))) {
			int i = 1;
			if (!restarting) q.setLong(i++, eventId);
			q.setString(i++, target);
			q.setString(i++, target);
			q.setString(i++, action);
			if (!restarting) q.setObject(i++, actor);
			q.setString(i++, target);
			q.setString(i, target);
			return q.executeUpdate();
		}
	}

	private static void applyAction(Connection connection, EventDetail detail, Stage current,
			ExecuteActionCommand command, AuthenticatedPrincipal actor, long newVersion) throws SQLException {
		var action = command.actionCode();
		var evidence = new JsonObject();
		evidence.add("acknowledgedEvidence", GSON.toJsonTree(command.acknowledgedEvidence()));
		if (action == ActionCode.REVALIDATE_STAGE) {
			updateStageState(connection, current.id(), "ACTIVE", null, null, null, null, null);
			try (var event = connection.prepareStatement("""
				UPDATE bms.calibration_event SET status='ACTIVE',restart_revalidation_required=false,
					event_version=?,updated_at=now() WHERE id=?
				""")) {
				event.setLong(1, newVersion);
				event.setLong(2, detail.event().id());
				event.executeUpdate();
			}
			appendTransition(connection, detail.event().id(), current.id(), current.state().name(), "ACTIVE",
					action.name(), command.reason(), actor, newVersion, 0, evidence);
			return;
		}
		if (action == ActionCode.FAIL_STAGE) {
			updateStageState(connection, current.id(), "FAILED", "FAIL", actor.id(), action.name(), command.reason(), evidence);
			updateEventAfterTerminal(connection, detail.event().id(), "BLOCKED", current.id(), null, newVersion);
			appendTransition(connection, detail.event().id(), current.id(), current.state().name(), "FAILED", action.name(),
					command.reason(), actor, newVersion, 0, evidence);
			return;
		}
		if (action == ActionCode.ABORT_EVENT) {
			// Preserve the existing ABORT action, including its update of a terminal
			// current stage. The storage authorization covers only that action's fields.
			try (var authorize = connection.prepareStatement("""
				SELECT set_config('bms.calibration.abort_event_id',?,true),
					set_config('bms.calibration.abort_stage_id',?,true),
					set_config('bms.calibration.abort_actor_id',?,true)
				""")) {
				authorize.setString(1, Long.toString(detail.event().id()));
				authorize.setString(2, Long.toString(current.id()));
				authorize.setString(3, actor.id().toString());
				authorize.execute();
			}
			updateStageState(connection, current.id(), "FAILED", "FAIL", actor.id(), action.name(), command.reason(), evidence);
			try (var clear = connection.createStatement()) {
				clear.execute("SELECT set_config('bms.calibration.abort_event_id','',true),set_config('bms.calibration.abort_stage_id','',true),set_config('bms.calibration.abort_actor_id','',true)");
			}
			updateEventAfterTerminal(connection, detail.event().id(), "ABORTED", null, Instant.now(), newVersion);
			appendTransition(connection, detail.event().id(), current.id(), current.state().name(), "FAILED", action.name(),
					command.reason(), actor, newVersion, 0, evidence);
			return;
		}

		var terminalState = action == ActionCode.SKIP_STAGE ? "SKIPPED" : "COMPLETED";
		var result = switch (action) {
		case SKIP_STAGE -> "NOT_APPLICABLE";
		case COMPLETE_WITH_GAPS -> "COMPLETED_WITH_GAPS";
		default -> "PASS";
		};
		updateStageState(connection, current.id(), terminalState, result, actor.id(), action.name(), command.reason(), evidence);
		appendTransition(connection, detail.event().id(), current.id(), current.state().name(), terminalState, action.name(),
				command.reason(), actor, newVersion, 0, evidence);
		int index = detail.stages().indexOf(current);
		if (current.type() == CalibrationStageType.COMPLETION) {
			appendTransition(connection, detail.event().id(), current.id(), terminalState, terminalState,
					"CLOSE_EVENT", command.reason(), actor, newVersion, 1, evidence);
			var report = buildReport(connection, detail.event().id(), newVersion);
			insertReport(connection, detail.event().id(), actor.id(), report);
			try (var event = connection.prepareStatement("""
				UPDATE bms.calibration_event SET status='COMPLETED',current_stage_id=NULL,event_version=?,completed_at=now(),
					closed_at=now(),
					baseline_approved_at=CASE WHEN event_type='INITIAL_BASELINE' THEN now() ELSE baseline_approved_at END,
					baseline_approved_by=CASE WHEN event_type='INITIAL_BASELINE' THEN ? ELSE baseline_approved_by END,
					baseline_approved_by_name=CASE WHEN event_type='INITIAL_BASELINE' THEN ? ELSE baseline_approved_by_name END,
					updated_at=now() WHERE id=?
				""")) {
				event.setLong(1, newVersion);
				event.setObject(2, actor.id());
				event.setString(3, actor.name());
				event.setLong(4, detail.event().id());
				event.executeUpdate();
			}
			return;
		}
		var next = detail.stages().get(index + 1);
		try (var stage = connection.prepareStatement("""
			UPDATE bms.calibration_stage SET state='ACTIVE',started_at=now(),started_by=?,updated_at=now() WHERE id=?
			""")) {
			stage.setObject(1, actor.id());
			stage.setLong(2, next.id());
			stage.executeUpdate();
		}
		updateEventAfterTerminal(connection, detail.event().id(), "ACTIVE", next.id(), null, newVersion);
		appendTransition(connection, detail.event().id(), next.id(), "NOT_STARTED", "ACTIVE", "ACTIVATE_STAGE", null,
				actor, newVersion, 1, new JsonObject());
	}

	private static void updateStageState(Connection connection, long stageId, String state, String result,
			UUID actorId, String acceptedAction, String reason, JsonElement evidence) throws SQLException {
		var properties = evidence == null ? new JsonObject() : evidence.deepCopy();
		if (properties.isJsonObject() && acceptedAction != null) {
			properties.getAsJsonObject().addProperty("acceptedAction", acceptedAction);
			properties.getAsJsonObject().addProperty("acceptedReason", reason);
		}
		if ("ABORT_EVENT".equals(acceptedAction)) {
			CalibrationStageSettingsRepository.recordAbortAcceptance(connection, stageId, reason,
					properties.getAsJsonObject().get("acknowledgedEvidence"));
		} else {
			CalibrationStageSettingsRepository.merge(connection,stageId,properties);
		}
		try (var update = connection.prepareStatement("""
			UPDATE bms.calibration_stage SET state=?,result=?,completed_by=?,
				completed_at=CASE WHEN ? IN ('COMPLETED','SKIPPED','FAILED') THEN now() ELSE NULL END,
				updated_at=now() WHERE id=?
			""")) {
			update.setString(1, state);
			update.setString(2, result);
			update.setObject(3, actorId);
			update.setString(4, state);
			update.setLong(5, stageId);
			update.executeUpdate();
		}
	}

	private static void updateEventAfterTerminal(Connection connection, long eventId, String status,
			Long currentStageId, Instant closedAt, long version) throws SQLException {
		try (var update = connection.prepareStatement("""
			UPDATE bms.calibration_event SET status=?,current_stage_id=?,closed_at=?,event_version=?,updated_at=now() WHERE id=?
			""")) {
			update.setString(1, status);
			setNullableLong(update, 2, currentStageId);
			update.setTimestamp(3, closedAt == null ? null : Timestamp.from(closedAt));
			update.setLong(4, version);
			update.setLong(5, eventId);
			update.executeUpdate();
		}
	}

	private static JsonObject buildReport(Connection connection, long eventId, long version) throws SQLException {
		var report = new JsonObject();
		report.addProperty("reportSchemaVersion", 2);
		report.addProperty("calibrationEventId", eventId);
		report.addProperty("resultingEventVersion", version);
		try (var query = connection.prepareStatement("""
			SELECT event_type,string_id,bms.calibration_configuration_json(id),NULL::bigint,
				created_by,created_by_name,started_at,bms.calibration_event_missing_evidence(id)
			FROM bms.calibration_event WHERE id=?
			""")) {
			query.setLong(1, eventId);
			try (var result = query.executeQuery()) {
				result.next();
				report.addProperty("eventType", result.getString(1));
				report.addProperty("stringId", result.getObject(2, UUID.class).toString());
				report.addProperty("finalStatus", "COMPLETED");
				report.add("configuration", parse(result.getString(3)));
				report.addProperty("createdBy", result.getObject(5, UUID.class).toString());
				report.addProperty("createdByName", result.getString(6));
				addNullable(report, "startedAt", instant(result.getTimestamp(7)));
				report.add("missingEvidence", parse(result.getString(8)));
			}
		}
		var stages = new JsonArray();
		try (var query = connection.prepareStatement("""
			SELECT stage_order,stage_type,state,result,bms.calibration_stage_properties(id) FROM bms.calibration_stage
			WHERE calibration_event_id=? ORDER BY stage_order
			""")) {
			query.setLong(1, eventId);
			try (var result = query.executeQuery()) {
				while (result.next()) {
					var stage = new JsonObject();
					stage.addProperty("order", result.getInt(1));
					stage.addProperty("type", result.getString(2));
					stage.addProperty("state", result.getString(3));
					stage.addProperty("result", result.getString(4));
					stage.add("properties", parse(result.getString(5)));
					stages.add(stage);
				}
			}
		}
		report.add("stages", stages);
		report.add("latestTelemetryEvidence", latestEventTelemetryEvidence(connection, eventId));
		return report;
	}

	private static JsonElement latestEventTelemetryEvidence(Connection connection, long eventId) throws SQLException {
		try (var query = connection.prepareStatement("""
			SELECT to_jsonb(sample_record) FROM (
				SELECT s.*,COALESCE((SELECT jsonb_agg(to_jsonb(c) ORDER BY c.cell_index)
					FROM bms.calibration_evidence_cell c WHERE c.calibration_sample_id=s.id),'[]'::jsonb) AS cells
				FROM bms.calibration_evidence_sample s WHERE s.calibration_event_id=?
				ORDER BY s.measurement_time DESC,s.id DESC LIMIT 1
			) sample_record
			""")) {
			query.setLong(1, eventId);
			try (var result = query.executeQuery()) {
				return result.next() ? parse(result.getString(1)) : com.google.gson.JsonNull.INSTANCE;
			}
		}
	}

	private static void insertReport(Connection connection, long eventId, UUID actor, JsonObject report)
			throws SQLException {
		CalibrationReportRepository.save(connection,eventId,report,actor);
	}

	private static long insertSample(Connection connection, WorkerEvent expected, SampleWrite write,
			List<CalibrationStageEvaluation.PersistenceReason> persistenceReasons)
			throws SQLException {
		var measurement = write.measurement();
		// Evaluators list the regular sample first and exceptional evidence later;
		// preserve the strongest reason (cutoff/target/milestone/peak) in the row.
		var reason = persistenceReasons.get(persistenceReasons.size() - 1);
		var observation=CalibrationMeasurementAdapter.from(expected.stringId(),measurement,write.quality(),
				expected.configuration().eventType()!=CalibrationEventType.INITIAL_BASELINE);
		long canonicalId=io.openems.edge.bms.service.measurement.implement.persistence.MeasurementSampleStore.findOrInsert(connection,observation);
		try(var insert=connection.prepareStatement("""
			INSERT INTO bms.calibration_sample(calibration_event_id,calibration_stage_id,calibration_process_id,process_attempt_number,
				measurement_sample_id,string_id,persistence_reason,quality,blocker_reason,delta_seconds,delta_ah,raw_used_ah,
				representative_discharge_temperature_c,temperature_factor_kc,corrected_used_ah,dod_pct,float_target_voltage_v,boost_target_voltage_v,stage_attempt_number)
			VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING RETURNING id
			""")){
			insert.setLong(1,expected.eventId());insert.setLong(2,expected.stageId());insert.setObject(3,expected.processId());insert.setObject(4,expected.processAttemptNumber());
			insert.setLong(5,canonicalId);insert.setObject(6,expected.stringId());insert.setString(7,reason.name());insert.setString(8,write.quality());insert.setString(9,write.blockerReason());
			var discharge=write.evaluation().checkpoint() instanceof DischargeStageMonitor.Checkpoint value?value:null;
			setNullableDouble(insert,10,intervalSeconds(discharge,measurement.domainCurrentA()));setNullableDouble(insert,11,discharge==null?null:discharge.lastDeltaAh());
			setNullableDouble(insert,12,discharge==null?null:discharge.rawUsedAh());
			setNullableDouble(insert,13,discharge==null||discharge.endpoint()==null?null:discharge.endpoint().representativeTemperatureC());
			setNullableDouble(insert,14,discharge==null||discharge.endpoint()==null?null:discharge.endpoint().kcFactor());
			setNullableDouble(insert,15,discharge==null||discharge.endpoint()==null?null:discharge.endpoint().correctedAh());
			setNullableDouble(insert,16,dod(write.evaluation().checkpoint()));setNullableDouble(insert,17,target(write.evaluation().checkpoint(),true));setNullableDouble(insert,18,target(write.evaluation().checkpoint(),false));insert.setInt(19,integer(expected.checkpoint(),"attemptNumber",0));
			try(var result=insert.executeQuery()){if(result.next())return result.getLong(1);}
		}
		try(var existing=connection.prepareStatement("SELECT id FROM bms.calibration_sample WHERE calibration_event_id=? AND calibration_stage_id=? AND calibration_process_id IS NOT DISTINCT FROM ? AND process_attempt_number IS NOT DISTINCT FROM ? AND measurement_sample_id=? AND stage_attempt_number=?")){
			existing.setLong(1,expected.eventId());existing.setLong(2,expected.stageId());existing.setObject(3,expected.processId());existing.setObject(4,expected.processAttemptNumber());existing.setLong(5,canonicalId);existing.setInt(6,integer(expected.checkpoint(),"attemptNumber",0));
			try(var row=existing.executeQuery()){if(!row.next())throw new SQLException("Conflicting calibration observation binding");return -row.getLong(1);}
		}
	}

	private static boolean insertCutoffEndpoints(Connection connection, WorkerEvent expected, SampleWrite write,
			long sampleId, List<DischargeStageMonitor.CutoffEndpoint> endpoints,CutoffBracket bracket) throws SQLException {
		boolean changed = false;
		try (var insert = connection.prepareStatement("""
			INSERT INTO bms.calibration_cell_cutoff_crossing
				(calibration_event_id,calibration_stage_id,calibration_process_id,process_attempt_number,
				 cell_index,before_sample_id,after_sample_id,cutoff_voltage_v,crossing_measurement_time,
				 cell_usable_capacity_ah,interpolation_fraction)
			VALUES (?,?,?,?,?,?,?,?,?,?,NULL)
			ON CONFLICT (calibration_process_id,process_attempt_number,cell_index) DO NOTHING
			""")) {
			for (var endpoint : endpoints) {
				insert.setLong(1, expected.eventId());
				insert.setLong(2, expected.stageId());
				insert.setLong(3, expected.processId());
				insert.setInt(4, expected.processAttemptNumber());
				insert.setInt(5, endpoint.cellIndex());
				insert.setObject(6,bracket!=null&&bracket.aboveCutoffCells().contains(endpoint.cellIndex())?bracket.sampleId():null);
				insert.setLong(7, sampleId);
				insert.setDouble(8, endpoint.cutoffVoltageV());
				insert.setTimestamp(9, Timestamp.from(Instant.ofEpochMilli(write.measurement().capturedAt())));
				insert.setDouble(10, endpoint.cellUsableCapacityAh());
				changed |= insert.executeUpdate() == 1;
			}
		}
		return changed;
	}

	private static void insertSampleReasons(Connection connection, long sampleId,
			List<CalibrationStageEvaluation.PersistenceReason> reasons,
			List<CalibrationStageEvaluation.Milestone> milestones) throws SQLException {
		try (var insert = connection.prepareStatement("""
			INSERT INTO bms.calibration_sample_reason
				(calibration_sample_id,persistence_reason,reason_key,milestone_value)
			VALUES (?,?,?,?) ON CONFLICT DO NOTHING
			""")) {
			for (var reason : reasons) {
				var matchingMilestones = milestones.stream().filter(value -> switch (reason) {
				case DOD_MILESTONE_5_PERCENT -> value.type() == CalibrationStageEvaluation.MilestoneType.DOD_PERCENT;
				case DISCHARGE_10AH, RATED_CAPACITY_MILESTONE -> value.type() == CalibrationStageEvaluation.MilestoneType.DISCHARGED_AH;
				case TARGET_DOD -> value.type() == CalibrationStageEvaluation.MilestoneType.TARGET_DOD;
				case CUTOFF -> value.type() == CalibrationStageEvaluation.MilestoneType.CUTOFF;
				default -> false;
				}).toList();
				if (matchingMilestones.isEmpty()) {
					addSampleReasonBatch(insert, sampleId, reason, "", null);
				} else {
					for (var milestone : matchingMilestones) {
						addSampleReasonBatch(insert, sampleId, reason,
								milestone.type().name() + ":" + Double.toString(milestone.value()), milestone.value());
					}
				}
			}
			insert.executeBatch();
		}
	}

	private static void addSampleReasonBatch(PreparedStatement insert, long sampleId,
			CalibrationStageEvaluation.PersistenceReason reason, String reasonKey, Double milestoneValue)
			throws SQLException {
		insert.setLong(1, sampleId);
		insert.setString(2, reason.name());
		insert.setString(3, reasonKey);
		setNullableDouble(insert, 4, milestoneValue);
		insert.addBatch();
	}

	private static boolean isActiveProcess(Connection connection, WorkerEvent expected) throws SQLException {
		try (var query = connection.prepareStatement("""
			SELECT 1 FROM bms.calibration_process WHERE id=? AND calibration_event_id=? AND calibration_stage_id=?
				AND attempt_number=? AND state IN ('ACTIVE','BLOCKED')
			""")) {
			query.setLong(1, expected.processId());
			query.setLong(2, expected.eventId());
			query.setLong(3, expected.stageId());
			query.setInt(4, expected.processAttemptNumber());
			try (var result = query.executeQuery()) {
				return result.next();
			}
		}
	}

	/**
	 * A signature is deliberately categorical. Raw amperage and FRESH/RETAINED
	 * publication state are excluded because they can change on every calculator
	 * cycle without representing a new audit condition.
	 */
	static String qualitySignature(SampleWrite write) {
		var signature = new JsonObject();
		signature.addProperty("quality", write.quality());
		signature.add("blockers", GSON.toJsonTree(write.evaluation().blockers().stream().map(Enum::name).toList()));
		signature.addProperty("currentDirection", write.measurement().currentDirection().name());
		return GSON.toJson(signature);
	}

	/**
	 * Persists the common runtime envelope for every automatic process without
	 * appending a full historical cell sample. Discharge-only integration state is
	 * stored in its one-to-one extension.
	 */
	private static void upsertProcessRuntime(Connection connection, WorkerEvent expected, SampleWrite write,
			String qualitySignature, Long previousLastPeriodicAt, boolean periodicPersisted) throws SQLException {
		Long periodicAt=periodicPersisted?Long.valueOf(write.evaluatedAtMillis()):previousLastPeriodicAt;
		CalibrationRuntimeRepository.save(connection,expected,write,periodicAt);
		if (expected.processId()!=null && expected.stageType() == CalibrationStageType.DISCHARGE
				&& write.evaluation().checkpoint() instanceof DischargeStageMonitor.Checkpoint discharge) {
			upsertDischargeRuntime(connection, expected, discharge);
		}
	}

	private static JsonElement checkpointForCommonRuntime(Object checkpoint) {
		var value = GSON.toJsonTree(checkpoint);
		if (checkpoint instanceof DischargeStageMonitor.Checkpoint && value.isJsonObject()) {
			value.getAsJsonObject().remove("perCellState");
			value.getAsJsonObject().remove("newCutoffEndpoints");
			value.getAsJsonObject().remove("safetyState");
			value.getAsJsonObject().remove("frozenUsedAh");
			value.getAsJsonObject().remove("safetyTriggers");
			value.getAsJsonObject().remove("newSafetyTriggers");
		}
		return value;
	}

	private static boolean isDischargeStart(Connection connection,WorkerEvent owner,SampleWrite write)throws SQLException {
		if(owner.stageType()!=CalibrationStageType.DISCHARGE || !"VALID".equals(write.quality()) || !write.evaluation().blockers().isEmpty()
				|| !(write.evaluation().checkpoint() instanceof DischargeStageMonitor.Checkpoint discharge) || discharge.rawUsedAh()!=0
				|| write.measurement().domainCurrentA()==null || write.measurement().domainCurrentA()<=owner.configuration().currentDeadbandA())return false;
		try(var query=connection.prepareStatement("SELECT 1 FROM bms.calibration_sample sample JOIN bms.calibration_sample_reason reason ON reason.calibration_sample_id=sample.id WHERE sample.calibration_stage_id=? AND sample.stage_attempt_number=? AND sample.calibration_process_id IS NOT DISTINCT FROM ? AND sample.process_attempt_number IS NOT DISTINCT FROM ? AND reason.persistence_reason='START_SNAPSHOT' LIMIT 1")) {
			query.setLong(1,owner.stageId());query.setInt(2,integer(owner.checkpoint(),"attemptNumber",0));query.setObject(3,owner.processId());query.setObject(4,owner.processAttemptNumber());try(var row=query.executeQuery()){return !row.next();}
		}
	}
	private record CutoffBracket(long sampleId,java.util.Set<Integer> aboveCutoffCells) { }
	/** Promotes an actual preceding valid runtime frame only when it becomes essential cutoff evidence. */
	private static CutoffBracket promoteCutoffBracket(Connection connection,WorkerEvent owner,SampleWrite current,List<DischargeStageMonitor.CutoffEndpoint> endpoints)throws SQLException {
		try(var query=connection.prepareStatement("SELECT bms.calibration_measurement_json(runtime.id),bms.calibration_checkpoint_json(runtime.id) FROM bms.calibration_runtime runtime WHERE runtime.calibration_stage_id=? AND runtime.stage_attempt_number=? AND runtime.calibration_process_id IS NOT DISTINCT FROM ? AND runtime.attempt_number IS NOT DISTINCT FROM ? AND runtime.quality_code='VALID'")) {
			query.setLong(1,owner.stageId());query.setInt(2,integer(owner.checkpoint(),"attemptNumber",0));query.setObject(3,owner.processId());query.setObject(4,owner.processAttemptNumber());
			try(var row=query.executeQuery()) {
				if(!row.next()||row.getString(1)==null||row.getString(2)==null)return null;
				var measurement=GSON.fromJson(row.getString(1),CalibrationMeasurement.class);
				if(measurement.capturedAt()>=current.measurement().capturedAt())return null;
				var above=endpoints.stream().filter(endpoint->{var cell=measurement.cells().get(endpoint.cellIndex());return cell!=null&&cell.voltageV()!=null&&cell.availabilityWarning()==null&&cell.voltageV()>owner.configuration().cutoffVoltagePerCell();}).map(DischargeStageMonitor.CutoffEndpoint::cellIndex).collect(java.util.stream.Collectors.toSet());
				if(above.isEmpty())return null;
				var checkpoint=GSON.fromJson(row.getString(2),DischargeStageMonitor.Checkpoint.class);
				var reason=CalibrationStageEvaluation.PersistenceReason.CUTOFF_BRACKET;
				var previous=new SampleWrite(measurement,new CalibrationStageEvaluation<>(checkpoint,List.of(),List.of(),List.of(reason),CalibrationStageEvaluation.Recommendation.CONTINUE),"VALID",null,current.evaluatedAtMillis());
				long sample=insertSample(connection,owner,previous,List.of(reason));if(sample<0)sample=-sample;
				insertSampleReasons(connection,sample,List.of(reason),List.of());return new CutoffBracket(sample,java.util.Set.copyOf(above));
			}
		}
	}

	private static List<Double> dischargeMilestones(WorkerEvent owner, SampleWrite write) {
		if (owner.stageType() != CalibrationStageType.DISCHARGE || !"VALID".equals(write.quality())
				|| !write.evaluation().blockers().isEmpty()
				|| !(write.evaluation().checkpoint() instanceof DischargeStageMonitor.Checkpoint discharge)
				|| discharge.lastDeltaAh() <= 0 || write.measurement().domainCurrentA() == null
				|| write.measurement().domainCurrentA() <= owner.configuration().currentDeadbandA()) {
			return List.of();
		}
		double usedAh = discharge.frozenUsedAh() == null ? discharge.rawUsedAh() : discharge.frozenUsedAh();
		return CalibrationDischargeSampling.ratedCapacityMilestones(owner.configuration().ratedCapacityAh(),
				Math.max(0, usedAh - discharge.lastDeltaAh()), usedAh);
	}

	private static void upsertDischargeRuntime(Connection connection, WorkerEvent expected,
			DischargeStageMonitor.Checkpoint discharge) throws SQLException {
		int nextMilestone = Math.min(105, discharge.lastDodMilestonePercent() + 5);
		try(var upsert=connection.prepareStatement("""
			INSERT INTO bms.calibration_discharge_runtime(calibration_process_id,attempt_number,last_delta_ah,raw_used_ah,official_used_ah,
			 next_dod_milestone_percent,safety_state,safety_triggered_at,frozen_used_ah)
			VALUES(?,?,?,?,?,?,?,CASE WHEN ?='LATCHED' THEN now() ELSE NULL END,?)
			ON CONFLICT(calibration_process_id,attempt_number) DO UPDATE SET last_delta_ah=EXCLUDED.last_delta_ah,
			 raw_used_ah=CASE WHEN calibration_discharge_runtime.safety_state='CLEAR' THEN EXCLUDED.raw_used_ah ELSE calibration_discharge_runtime.raw_used_ah END,
			 official_used_ah=CASE WHEN calibration_discharge_runtime.safety_state='CLEAR' THEN EXCLUDED.official_used_ah ELSE calibration_discharge_runtime.official_used_ah END,
			 next_dod_milestone_percent=EXCLUDED.next_dod_milestone_percent,
			 safety_state=CASE WHEN calibration_discharge_runtime.safety_state='CLEAR' THEN EXCLUDED.safety_state ELSE calibration_discharge_runtime.safety_state END,
			 safety_triggered_at=CASE WHEN calibration_discharge_runtime.safety_state='CLEAR' THEN EXCLUDED.safety_triggered_at ELSE calibration_discharge_runtime.safety_triggered_at END,
			 frozen_used_ah=CASE WHEN calibration_discharge_runtime.safety_state='CLEAR' THEN EXCLUDED.frozen_used_ah ELSE calibration_discharge_runtime.frozen_used_ah END,updated_at=now()
			""")){
			upsert.setLong(1,expected.processId());upsert.setInt(2,expected.processAttemptNumber());setNullableDouble(upsert,3,discharge.lastDeltaAh());
			upsert.setDouble(4,discharge.rawUsedAh());upsert.setDouble(5,discharge.frozenUsedAh()==null?discharge.rawUsedAh():discharge.frozenUsedAh());
			upsert.setInt(6,nextMilestone);upsert.setString(7,discharge.effectiveSafetyState().name());upsert.setString(8,discharge.effectiveSafetyState().name());setNullableDouble(upsert,9,discharge.frozenUsedAh());upsert.executeUpdate();
		}
	}

	private static void updateProcessEvaluation(Connection connection, WorkerEvent expected, SampleWrite write,
			StageState stageState) throws SQLException {
		try (var update = connection.prepareStatement("""
			UPDATE bms.calibration_process SET state=?,updated_at=now()
			WHERE id=? AND state IN ('ACTIVE','BLOCKED')
			""")) {
			update.setString(1, stageState == StageState.ACTIVE ? ProcessState.ACTIVE.name() : ProcessState.BLOCKED.name());
			update.setLong(2, expected.processId());
			if (update.executeUpdate() != 1) throw new IllegalStateException("Calibration process was changed concurrently");
		}
	}

	private static void insertCells(Connection connection,long sampleId,CalibrationMeasurement measurement,boolean persistDerivedEstimates) {
		// Cells were written atomically with the canonical header by insertSample().
	}

	private static void lockString(Connection connection, UUID stringId) throws SQLException {
		try (var lock=connection.prepareStatement("SELECT id FROM bms.bms_string WHERE id=? FOR UPDATE")) {
			lock.setObject(1,stringId);
			try (var row=lock.executeQuery()) { if (!row.next()) throw new SQLException("Battery string does not exist"); }
		}
	}

	private static EventDetail loadDetail(Connection connection, long eventId, boolean lock) throws SQLException {
		if (lock) try (var owner=connection.prepareStatement("SELECT string_id FROM bms.calibration_event WHERE id=?")) {
			owner.setLong(1,eventId);
			try (var row=owner.executeQuery()) { if (row.next()) lockString(connection,row.getObject(1,UUID.class)); }
		}
		EventSummary event;
		CalibrationEventConfiguration configuration;
		Long referenceId;
		List<String> blockers;
		List<String> missing;
		try (var query = connection.prepareStatement("""
			SELECT id,string_id,event_type,status,current_stage_id,event_version,measurement_revision,
				created_by,created_by_name,created_at,closed_at,baseline_approved_at,baseline_approved_by,
				baseline_approved_by_name,bms.calibration_configuration_json(id),NULL::bigint,bms.calibration_event_blockers(id),bms.calibration_event_missing_evidence(id)
			FROM bms.calibration_event WHERE id=?
			""" + (lock ? " FOR UPDATE" : ""))) {
			query.setLong(1, eventId);
			try (var result = query.executeQuery()) {
				if (!result.next()) throw new IllegalArgumentException("Calibration event was not found");
				event = summary(result);
				configuration = configuration(result.getString(15));
				referenceId = result.getObject(16, Long.class);
				blockers = strings(parse(result.getString(17)));
				missing = strings(parse(result.getString(18)));
			}
		}
		if (event.status() == EventStatus.DRAFT) {
			var version = currentStringVersion(connection, event.stringId());
			if (version != null) {
				try {
					configuration = applyStringVersion(configuration, version);
				} catch (IllegalArgumentException invalid) {
					var draftBlockers = new ArrayList<>(blockers);
					draftBlockers.add("STRING_CONFIGURATION_INVALID");
					blockers = List.copyOf(draftBlockers);
				}
			}
		}
		var stages = new ArrayList<Stage>();
		try (var query = connection.prepareStatement("""
			SELECT s.id,s.calibration_event_id,s.stage_order,s.stage_type,s.state,bms.calibration_stage_properties(s.id),s.result,s.blocker_code,
				bms.calibration_stage_blockers(s.id),s.started_at,s.completed_at,s.completed_by,t.action,t.reason,t.actor_name,t.occurred_at,t.evidence
			FROM bms.calibration_stage s LEFT JOIN LATERAL
			(SELECT terminal.action,terminal.reason,terminal.actor_name,terminal.occurred_at,bms.calibration_transition_evidence(terminal.id) AS evidence
				 FROM bms.calibration_transition terminal
				 WHERE terminal.calibration_stage_id=s.id AND terminal.action IN
				 ('COMPLETE_STAGE','COMPLETE_WITH_GAPS','SKIP_STAGE','FAIL_STAGE','ABORT_EVENT')
				 AND terminal.id>COALESCE((SELECT max(redo.id) FROM bms.calibration_transition redo
					JOIN bms.calibration_stage redo_stage ON redo_stage.id=redo.calibration_stage_id
					WHERE redo.calibration_event_id=s.calibration_event_id AND redo.action='REDO_STAGE'
						AND redo_stage.stage_order<=s.stage_order),0)
				 ORDER BY terminal.occurred_at DESC,terminal.id DESC LIMIT 1) t ON true
			WHERE s.calibration_event_id=? ORDER BY s.stage_order
			""")) {
			query.setLong(1, eventId);
			try (var result = query.executeQuery()) {
				while (result.next()) {
					var evidence = parse(result.getString(17));
					stages.add(new Stage(result.getLong(1), result.getLong(2), result.getInt(3),
							CalibrationStageType.valueOf(result.getString(4)), StageState.valueOf(result.getString(5)),
							parse(result.getString(6)), result.getString(7), result.getString(8), parse(result.getString(9)),
							instant(result.getTimestamp(10)), instant(result.getTimestamp(11)), result.getObject(12, UUID.class),
							result.getString(13), result.getString(14), result.getString(15), instant(result.getTimestamp(16)),
							acknowledgements(evidence)));
				}
			}
		}
		var processes = new ArrayList<Process>();
		try (var query = connection.prepareStatement("""
			SELECT process.id,process.calibration_event_id,process.calibration_stage_id,process.process_order,
				process.process_type,process.attempt_number,process.state,process.sampling_policy,
				bms.calibration_process_properties(process.id),process.started_at,process.completed_at,
				runtime.calibration_process_id,runtime.snapshot_generation,runtime.snapshot_sequence,
				runtime.last_captured_at,runtime.last_current_measured_at,runtime.last_domain_current_a,
				runtime.last_periodic_persisted_at,jsonb_build_object('quality',runtime.quality_code,'blockers',bms.calibration_runtime_blockers(runtime.id),'currentDirection',runtime.current_direction)::text,bms.calibration_checkpoint_json(runtime.id),
				bms.calibration_measurement_json(runtime.id),bms.calibration_runtime_blockers(runtime.id),runtime.recommendation,runtime.created_at,runtime.updated_at,
				discharge.calibration_process_id,discharge.last_delta_ah,discharge.raw_used_ah,
				discharge.official_used_ah,discharge.next_dod_milestone_percent,bms.calibration_checkpoint_json(runtime.id)->'perCellState',
				discharge.crossed_cell_count,discharge.configured_cell_count,
				discharge.string_safe_usable_capacity_ah,discharge.all_cells_endpoint_ah,
				discharge.safety_state,discharge.safety_triggered_at,discharge.frozen_used_ah,
				bms.calibration_checkpoint_json(runtime.id)->'safetyTriggers',
				discharge.created_at,discharge.updated_at
			FROM bms.calibration_process process
			LEFT JOIN bms.calibration_runtime runtime
				ON runtime.calibration_process_id=process.id AND runtime.attempt_number=process.attempt_number
			LEFT JOIN bms.calibration_discharge_runtime discharge
				ON discharge.calibration_process_id=process.id
				AND discharge.attempt_number=process.attempt_number
				AND process.process_type='CONTROLLED_DISCHARGE'
			WHERE process.calibration_event_id=?
			ORDER BY process.calibration_stage_id,process.process_order
			""")) {
			query.setLong(1, eventId);
			try (var result = query.executeQuery()) {
				while (result.next()) {
					var processConfiguration = parse(result.getString(9));
					var processRuntime = processRuntime(result);
					var processState = ProcessState.valueOf(result.getString(7));
					var dischargeRuntime = dischargeRuntime(result, configuration, processState);
					processes.add(new Process(result.getLong(1), result.getLong(2), result.getLong(3), result.getInt(4),
							result.getString(5), result.getInt(6), processState, result.getString(8),
							processConfiguration, processRuntime, dischargeRuntime,
							processPropertiesWithRuntime(processConfiguration, processRuntime),
							instant(result.getTimestamp(10)), instant(result.getTimestamp(11))));
				}
			}
		}
		configuration = effectiveDischargeSafetyFloor(configuration, processes);
		var referenceCurve = loadReferenceCurve(connection, eventId, null, null);
		return new EventDetail(event, configuration, referenceId, blockers, missing,
				stages, processes, referenceCurve, List.of());
	}

	private static ReferenceCurve loadReferenceCurve(Connection connection,long eventId,Long processId,Integer attempt)throws SQLException{
		try(var query=connection.prepareStatement("""
			SELECT result.calibration_event_id,result.string_id,result.calibration_stage_id,result.process_id,result.attempt_number,
			 result.result_schema_version,result.capacity_reference_ah,result.string_safe_usable_capacity_ah,result.all_cells_endpoint_ah,
			 result.cell_count,result.point_count,result.published_at,active.string_id IS NOT NULL,active.activated_at
			FROM bms.calibration_discharge_result result LEFT JOIN bms.calibration_active_baseline active
			 ON active.process_id=result.process_id AND active.process_attempt_number=result.attempt_number
			WHERE result.calibration_event_id=? AND (?::bigint IS NULL OR result.process_id=?) AND (?::integer IS NULL OR result.attempt_number=?)
			ORDER BY result.published_at DESC,result.process_id DESC,result.attempt_number DESC LIMIT 1
			""")){
			query.setLong(1,eventId);query.setObject(2,processId);query.setObject(3,processId);query.setObject(4,attempt);query.setObject(5,attempt);
			try(var row=query.executeQuery()){if(!row.next())return null;return new ReferenceCurve(row.getLong(1),row.getObject(2,UUID.class),row.getLong(3),row.getLong(4),row.getInt(5),row.getInt(6),row.getDouble(7),row.getDouble(8),row.getDouble(9),row.getInt(10),row.getInt(11),instant(row.getTimestamp(12)),row.getBoolean(13),instant(row.getTimestamp(14)));}
		}
	}

	private static JsonElement processRuntime(ResultSet result) throws SQLException {
		if (result.getObject(12, Long.class) == null) return null;
		var runtime = new JsonObject();
		var generation = result.getObject(13, UUID.class);
		addNullable(runtime, "snapshotGeneration", generation == null ? null : generation.toString());
		addNullable(runtime, "snapshotSequence", result.getObject(14, Long.class));
		addNullable(runtime, "lastCapturedAt", instant(result.getTimestamp(15)));
		addNullable(runtime, "lastCurrentMeasuredAt", instant(result.getTimestamp(16)));
		addNullable(runtime, "lastDomainCurrentA", number(result, 17));
		addNullable(runtime, "lastPeriodicPersistedAt", instant(result.getTimestamp(18)));
		addNullable(runtime, "qualitySignature", result.getString(19));
		runtime.add("checkpoint", parse(result.getString(20)));
		runtime.add("latestMeasurement", parse(result.getString(21)));
		runtime.add("blockers", parse(result.getString(22)));
		addNullable(runtime, "recommendation", result.getString(23));
		addNullable(runtime, "createdAt", instant(result.getTimestamp(24)));
		addNullable(runtime, "updatedAt", instant(result.getTimestamp(25)));
		return runtime;
	}

	private static JsonElement dischargeRuntime(ResultSet result, CalibrationEventConfiguration configuration,
			ProcessState processState) throws SQLException {
		if (result.getObject(26, Long.class) == null) return null;
		var runtime = new JsonObject();
		addNullable(runtime, "lastDeltaAh", number(result, 27));
		addNullable(runtime, "rawUsedAh", number(result, 28));
		addNullable(runtime, "officialUsedAh", number(result, 29));
		addNullable(runtime, "nextDodMilestonePercent", result.getObject(30, Integer.class));
		runtime.add("perCellState", parse(result.getString(31)));
		addNullable(runtime, "crossedCellCount", result.getObject(32, Integer.class));
		addNullable(runtime, "configuredCellCount", result.getObject(33, Integer.class));
		addNullable(runtime, "stringSafeUsableCapacityAh", number(result, 34));
		addNullable(runtime, "allCellsEndpointAh", number(result, 35));
		addNullable(runtime, "safetyState", result.getString(36));
		addNullable(runtime, "safetyTriggeredAt", instant(result.getTimestamp(37)));
		addNullable(runtime, "frozenUsedAh", number(result, 38));
		runtime.add("safetyTriggerCells", parse(result.getString(39)));
		var currentMeasuredAt = result.getTimestamp(16);
		var current = number(result, 17);
		boolean currentFresh = currentMeasuredAt != null
				&& Instant.now().minusSeconds(configuration.snapshotFreshnessSeconds())
						.isBefore(currentMeasuredAt.toInstant());
		boolean canConfirm = processState == ProcessState.ACTIVE && "LATCHED".equals(result.getString(36))
				&& currentFresh && current != null && Math.abs(current) <= configuration.currentDeadbandA();
		runtime.addProperty("canConfirmDischargeStopped", canConfirm);
		addNullable(runtime, "createdAt", instant(result.getTimestamp(40)));
		addNullable(runtime, "updatedAt", instant(result.getTimestamp(41)));
		return runtime;
	}

	/** Temporary API compatibility projection while clients move to runtime DTOs. */
	private static JsonElement processPropertiesWithRuntime(JsonElement configuration, JsonElement runtime) {
		var properties = configuration != null && configuration.isJsonObject()
				? configuration.getAsJsonObject().deepCopy() : new JsonObject();
		if (runtime == null || !runtime.isJsonObject()) return properties;
		var runtimeObject = runtime.getAsJsonObject();
		for (var key : List.of("checkpoint", "latestMeasurement", "blockers", "recommendation")) {
			if (runtimeObject.has(key)) properties.add(key, runtimeObject.get(key).deepCopy());
		}
		return properties;
	}

	private static CalibrationEventConfiguration effectiveDischargeSafetyFloor(
			CalibrationEventConfiguration configuration, List<Process> processes) {
		if (configuration.eventType() != CalibrationEventType.INITIAL_BASELINE) return configuration;
		var discharge = processes.stream().filter(value -> "CONTROLLED_DISCHARGE".equals(value.type())).findFirst();
		if (discharge.isEmpty() || discharge.get().configuration() == null
				|| !discharge.get().configuration().isJsonObject()) return configuration;
		var value = discharge.get().configuration().getAsJsonObject().get("safetyFloorVoltagePerCell");
		if (value == null || value.isJsonNull() || !value.isJsonPrimitive()
				|| !value.getAsJsonPrimitive().isNumber()) return configuration;
		return configuration.withSafetyFloorVoltagePerCell(value.getAsDouble());
	}

	private static boolean isOpenForRedo(EventStatus status) {
		return status == EventStatus.ACTIVE || status == EventStatus.BLOCKED
				|| status == EventStatus.REVALIDATION_REQUIRED;
	}

	private static void appendTransition(Connection connection, long eventId, long stageId, String fromState,
			String toState, String action, String reason, AuthenticatedPrincipal actor, long version, int order,
			JsonElement evidence) throws SQLException {
		var transitionEvidence=evidence!=null&&evidence.isJsonObject()?evidence.getAsJsonObject().deepCopy():new JsonObject();
		transitionEvidence.add("telemetry",latestTelemetryEvidence(connection,eventId,stageId));
		CalibrationAuditFactsRepository.append(connection,eventId,stageId,null,null,fromState,toState,action,
				trimToNull(reason),actor.id(),actor.name(),version,order,Instant.now(),transitionEvidence);
	}

	private static void appendProcessTransition(Connection connection, long eventId, long stageId, long processId,
			String fromState, String toState, String action, AuthenticatedPrincipal actor, long version)
			throws SQLException {
		appendProcessTransition(connection, eventId, stageId, processId, fromState, toState, action, null, actor, version);
	}

	private static void appendProcessTransition(Connection connection, long eventId, long stageId, long processId,
			String fromState, String toState, String action, String reason, AuthenticatedPrincipal actor, long version)
			throws SQLException {
		appendProcessTransition(connection, eventId, stageId, processId, fromState, toState, action, reason, actor,
				version, new JsonObject());
	}

	private static void appendProcessTransition(Connection connection, long eventId, long stageId, long processId,
			String fromState, String toState, String action, String reason, AuthenticatedPrincipal actor, long version,
			JsonElement evidence) throws SQLException {
		CalibrationAuditFactsRepository.append(connection,eventId,stageId,processId,processAttempt(connection,processId),fromState,toState,
				action,reason,actor.id(),actor.name(),version,0,Instant.now(),evidence);
	}

	private static JsonObject appliedPolicyEvidence(Process process) {
		var result = new JsonObject();
		result.addProperty("processType", process.type());
		result.addProperty("attemptNumber", process.attemptNumber());
		var applied = process.configuration() != null && process.configuration().isJsonObject()
				? process.configuration().getAsJsonObject().deepCopy() : new JsonObject();
		result.addProperty("policyRevision", policyRevision(applied));
		result.add("appliedPolicy", applied);
		return result;
	}

	private static JsonObject appliedPolicyEvidence(Connection connection, long processId) throws SQLException {
		try (var query = connection.prepareStatement(
				"SELECT process_type,attempt_number,bms.calibration_process_properties(id) FROM bms.calibration_process WHERE id=?")) {
			query.setLong(1, processId);
			try (var result = query.executeQuery()) {
				if (!result.next()) throw new IllegalStateException("Calibration process was not found");
				var evidence = new JsonObject();
				evidence.addProperty("processType", result.getString(1));
				evidence.addProperty("attemptNumber", result.getInt(2));
				var parsed = parse(result.getString(3));
				var applied = parsed != null && parsed.isJsonObject() ? parsed.getAsJsonObject() : new JsonObject();
				evidence.addProperty("policyRevision", policyRevision(applied));
				evidence.add("appliedPolicy", applied.deepCopy());
				return evidence;
			}
		}
	}

	/** Captures the accepted sample as it existed in the same operator transaction. */
	private static JsonElement latestTelemetryEvidence(Connection connection, long eventId, long stageId)
			throws SQLException {
		try (var query = connection.prepareStatement("""
			SELECT to_jsonb(sample_record) FROM (
				SELECT s.*,COALESCE((SELECT jsonb_agg(to_jsonb(c) ORDER BY c.cell_index)
					FROM bms.calibration_evidence_cell c WHERE c.calibration_sample_id=s.id),'[]'::jsonb) AS cells
				FROM bms.calibration_evidence_sample s
				WHERE s.calibration_event_id=? AND s.calibration_stage_id=?
				ORDER BY s.measurement_time DESC,s.id DESC LIMIT 1
			) sample_record
			""")) {
			query.setLong(1, eventId);
			query.setLong(2, stageId);
			try (var result = query.executeQuery()) {
				return result.next() ? parse(result.getString(1)) : com.google.gson.JsonNull.INSTANCE;
			}
		}
	}

	private static void appendSystemTransition(Connection connection, long eventId, long stageId, String fromState,
			String toState, String action, long version) throws SQLException {
		CalibrationAuditFactsRepository.append(connection,eventId,stageId,null,null,fromState,toState,action,null,null,null,version,0,Instant.now(),new JsonObject());
	}

	private static Double validateReference(Connection connection, UUID stringId, Long referenceId) throws SQLException {
		if (referenceId == null) return null;
		try (var query = connection.prepareStatement("""
			SELECT bms.calibration_stage_properties(s.id) FROM bms.calibration_event e
			JOIN bms.calibration_stage s ON s.calibration_event_id=e.id AND s.stage_type='DISCHARGE'
			WHERE e.id=? AND e.string_id=? AND e.event_type='INITIAL_BASELINE' AND e.status='COMPLETED'
				AND e.baseline_approved_at IS NOT NULL AND e.baseline_approved_by IS NOT NULL
			FOR SHARE OF e,s
			""")) {
			query.setLong(1, referenceId);
			query.setObject(2, stringId);
			try (var result = query.executeQuery()) {
				if (!result.next()) throw new IllegalArgumentException("Reference must be a completed Initial Baseline for this string");
				var endpoint = object(parse(result.getString(1)), "endpoint");
				var correctedAh = endpoint == null ? null : number(endpoint, "correctedAh");
				if (endpoint == null || !"CUTOFF".equals(string(endpoint, "type"))
						|| !"FULL_CUTOFF".equals(string(endpoint, "resultMethod"))
						|| correctedAh == null || correctedAh <= 0) {
					throw new IllegalArgumentException("Reference baseline has no approved full-cutoff capacity result");
				}
				return correctedAh;
			}
		}
	}

	private static EventSummary summary(ResultSet result) throws SQLException {
		return new EventSummary(result.getLong(1), result.getObject(2, UUID.class),
				CalibrationEventType.valueOf(result.getString(3)), EventStatus.valueOf(result.getString(4)),
				result.getObject(5, Long.class), result.getLong(6), result.getLong(7),
				result.getObject(8, UUID.class), result.getString(9), instant(result.getTimestamp(10)),
				instant(result.getTimestamp(11)), instant(result.getTimestamp(12)), result.getObject(13, UUID.class),
				result.getString(14));
	}

	private static Double number(ResultSet result, int column) throws SQLException {
		var value = result.getBigDecimal(column);
		return value == null ? null : value.doubleValue();
	}

	private static Long longNumber(String value) {
		if (value == null) return null;
		try {
			return Long.valueOf(value);
		} catch (NumberFormatException e) {
			return null;
		}
	}

	static Long latestEvaluatedCurrentMeasuredAt(String checkpointValue, Long persistedValue) {
		var checkpoint = longNumber(checkpointValue);
		return checkpoint == null ? persistedValue : checkpoint;
	}

	private static int integer(JsonElement parent, String property, int fallback) {
		if (parent == null || !parent.isJsonObject()) return fallback;
		var value = parent.getAsJsonObject().get(property);
		return value == null || value.isJsonNull() || !value.isJsonPrimitive() ? fallback : value.getAsInt();
	}

	private static Stage requireCurrentStage(EventDetail detail, long stageId) {
		if (detail.event().currentStageId() == null || detail.event().currentStageId() != stageId) {
			throw new CalibrationConflictException("Calibration stage changed; reload the event detail");
		}
		return detail.stages().stream().filter(stage -> stage.id() == stageId).findFirst()
				.orElseThrow(() -> new CalibrationConflictException("Current calibration stage is unavailable"));
	}

	private static void updateEventAfterEvidence(Connection connection, long eventId, String evidenceType,
			String evidenceStatus) throws SQLException {
		if(Set.of("PASS","RECORDED").contains(evidenceStatus)){
			var missing=CalibrationListsRepository.readEventMissingEvidence(connection,eventId).stream().filter(code->!code.equals(evidenceType)).toList();
			CalibrationListsRepository.writeEventMissingEvidence(connection,eventId,missing);
		}
		try(var update=connection.prepareStatement("UPDATE bms.calibration_event SET event_version=event_version+1,updated_at=now() WHERE id=?")){update.setLong(1,eventId);update.executeUpdate();}
	}

	private static List<String> initialMissingEvidence(CalibrationEventType eventType) {
		return switch (eventType) {
			case INITIAL_BASELINE -> List.of("BATTERY_CHARGER_CONNECTIONS_CHECKED", "LOAD_MCB_OPEN_CONFIRMED",
					"SAFETY_VISUAL_INSPECTION_CONFIRMED", "CHARGE_SETPOINTS_REVIEWED",
					"BOOST_TARGET_REVIEWED", "FLOAT_MODE_REVIEWED", "CHARGER_MCB_OPEN_FOR_COOLDOWN",
					"AMBIENT_TEMPERATURE_REVIEWED", "COOLDOWN_SAFETY_VALVES_REVIEWED", "TEST_LOAD_CONNECTED",
					"DISCHARGE_CUTOFF_REVIEWED", "TEST_LOAD_DISCONNECTED",
					"RECOVERY_CHARGE_SETPOINTS_REVIEWED", "RECOVERY_CHARGER_MCB_CLOSED_CONFIRMED",
					"RECOVERY_FLOAT_STABILITY_REVIEWED", "CELL_RESISTANCE_SAMPLE_REVIEWED",
					"CHARGER_OUTPUT_CURRENT", "MIDPOINT_VOLTAGE", "RIPPLE_BEFORE_LOAD",
					"LOAD_CONNECTED_CONFIRMATION", "RIPPLE_AFTER_LOAD",
					"CHARGER_MCB_OPEN_CONFIRMATION", "VOC_BASELINE_CONFIRMATION", "BASELINE_SUMMARY_REVIEWED",
					"RETURN_TO_SERVICE_CONFIRMATION");
		case MONTHLY_INSPECTION -> List.of();
		case SIX_MONTH_INSPECTION -> List.of("MIDPOINT_VOLTAGE", "RIPPLE_BEFORE_LOAD",
				"LINKED_PERIODIC_CAPACITY_RECORD");
		case PERIODIC_DISCHARGE -> List.of();
		};
	}

	private static ArrayList<String> r3MissingEvidence(CalibrationEventType type, List<Stage> stages) {
		return switch (type) {
		case MONTHLY_INSPECTION -> new ArrayList<>(List.of("BATTERY_CHARGER_CONNECTIONS_CHECKED",
				"LOAD_MCB_OPEN_CONFIRMED", "SAFETY_VISUAL_INSPECTION_CONFIRMED", "HVAC_INSPECTION",
				"CONNECTOR_INSPECTION", "CORROSION_INSPECTION", "CASE_INSPECTION", "GROUND_IMBALANCE_INSPECTION",
				"BASELINE_SUMMARY_REVIEWED", "RETURN_TO_SERVICE_CONFIRMATION"));
		case SIX_MONTH_INSPECTION -> {
			var result = new ArrayList<>(initialMissingEvidence(CalibrationEventType.INITIAL_BASELINE));
			result.removeAll(List.of("CHARGE_SETPOINTS_REVIEWED", "BOOST_TARGET_REVIEWED", "FLOAT_MODE_REVIEWED"));
			if (!stages.isEmpty() && stages.stream().noneMatch(stage -> stage.type() == CalibrationStageType.BASELINE_CAPTURE)) {
				result.removeAll(List.of("LOAD_CONNECTED_CONFIRMATION", "RIPPLE_AFTER_LOAD",
						"CHARGER_MCB_OPEN_CONFIRMATION", "VOC_BASELINE_CONFIRMATION"));
			}
			yield result;
		}
		default -> new ArrayList<>(initialMissingEvidence(type));
		};
	}

	static CalibrationEventConfiguration configuration(String json) {
		var value = JsonParser.parseString(json).getAsJsonObject();
		addLegacyDefault(value, "floatStableDurationMinutes",
				CalibrationEventConfiguration.DEFAULT_FLOAT_STABLE_DURATION_MINUTES);
		addLegacyDefault(value, "floatVoltageToleranceV",
				CalibrationEventConfiguration.DEFAULT_FLOAT_VOLTAGE_TOLERANCE_V);
		addLegacyDefault(value, "floatCurrentMinA", CalibrationEventConfiguration.LEGACY_FLOAT_CURRENT_MIN_A);
		addLegacyDefault(value, "floatCurrentMaxA", CalibrationEventConfiguration.LEGACY_FLOAT_CURRENT_MAX_A);
		if (!value.has("chargeCurrentLimitA") || value.get("chargeCurrentLimitA").isJsonNull()) {
			value.addProperty("chargeCurrentLimitA", CalibrationEventConfiguration
					.defaultChargeCurrentLimitA(value.get("ratedCapacityAh").getAsDouble()));
		}
		if (!value.has("safetyFloorVoltagePerCell") || value.get("safetyFloorVoltagePerCell").isJsonNull()) {
			value.addProperty("safetyFloorVoltagePerCell", CalibrationEventConfiguration
					.defaultSafetyFloorVoltagePerCell(value.get("cutoffVoltagePerCell").getAsDouble()));
		}
		return GSON.fromJson(value, CalibrationEventConfiguration.class);
	}

	private static void addLegacyDefault(JsonObject value, String property, Number fallback) {
		if (!value.has(property) || value.get(property).isJsonNull()) value.addProperty(property, fallback);
	}

	private static CalibrationEventConfiguration withReference(CalibrationEventConfiguration value,
			CalibrationEventType type, Double referenceBaselineAh) {
		if (referenceBaselineAh == null) return value;
		return new CalibrationEventConfiguration(type, value.stringKey(), value.cellCount(),
				value.ratedCapacityAh(), referenceBaselineAh, referenceBaselineAh, value.cutoffVoltagePerCell(),
				value.floatVoltagePerCell(), value.boostVoltagePerCell(), value.currentDirection(), value.mappingVersion(),
				value.floatTemperatureCoefficientMvPerCellC(), value.boostTemperatureCoefficientMvPerCellC(),
				value.currentDeadbandA(), value.sampleIntervalSeconds(),
				value.snapshotFreshnessSeconds(), value.dischargeMethod(), value.dischargeEndpointMode(),
				value.targetDodPercent(), value.initialFloatCurrentLimitA(), value.periodicFloatCurrentLimitA(),
				value.floatOvercurrentReferenceA(), value.dischargeVoltageFloorPolicy(), value.floatStableDurationMinutes(),
				value.floatVoltageToleranceV(), value.floatCurrentMinA(), value.floatCurrentMaxA(),
				value.chargeCurrentLimitA(), value.safetyFloorVoltagePerCell(), value.floatVoltageTolerancePerCellV(), value.boostVoltageTolerancePerCellV());
	}

	private static JsonElement stageProperties(CalibrationStageEvaluation<?> evaluation) {
		var value = GSON.toJsonTree(evaluation.checkpoint());
		var result = value != null && value.isJsonObject() ? value.getAsJsonObject() : new JsonObject();
		result.addProperty("recommendation", evaluation.recommendation().name());
		if (evaluation.checkpoint() instanceof DischargeStageMonitor.Checkpoint checkpoint) {
			result.addProperty("currentDodPercent", checkpoint.dodPercent());
			if (checkpoint.endpoint() != null) {
				var endpoint = checkpoint.endpoint();
				result.addProperty("endpointType", endpoint.type().name());
				addNullable(result, "endpointCellIndex", endpoint.cellId());
				addNullable(result, "endpointVoltageV", endpoint.cellVoltageV());
				result.addProperty("endpointMeasurementTime", Instant.ofEpochMilli(endpoint.measurementTime()).toString());
				addNullable(result, "representativeDischargeTemperatureC", endpoint.representativeTemperatureC());
				addNullable(result, "effectiveKc", endpoint.kcFactor());
				addNullable(result, "correctedUsedAh", endpoint.correctedAh());
				result.addProperty("capacityMethod", endpoint.resultMethod().name());
				addNullable(result, "capacitySohPercent", endpoint.capacitySohPercent());
			}
		} else if (evaluation.checkpoint() instanceof FloatChargeStageMonitor.Checkpoint checkpoint) {
			result.addProperty("testResult", checkpoint.result().name());
		}
		return result;
	}

	private static JsonObject object(JsonElement parent, String key) {
		if (parent == null || !parent.isJsonObject()) return null;
		var child = parent.getAsJsonObject().get(key);
		return child != null && child.isJsonObject() ? child.getAsJsonObject() : null;
	}

	private static String string(JsonObject object, String key) {
		var value = object.get(key);
		return value == null || value.isJsonNull() || !value.isJsonPrimitive() ? null : value.getAsString();
	}

	private static Double number(JsonObject object, String key) {
		var value = object.get(key);
		return value == null || value.isJsonNull() || !value.isJsonPrimitive() ? null : value.getAsDouble();
	}

	private static void addNullable(JsonObject object, String key, Number value) {
		if (value == null) object.add(key, com.google.gson.JsonNull.INSTANCE);
		else object.addProperty(key, value);
	}

	private static void addNullable(JsonObject object, String key, String value) {
		if (value == null) object.add(key, com.google.gson.JsonNull.INSTANCE);
		else object.addProperty(key, value);
	}

	private static void addNullable(JsonObject object, String key, Instant value) {
		addNullable(object, key, value == null ? null : value.toString());
	}

	private static JsonElement parse(String json) {
		return json == null ? new JsonObject() : JsonParser.parseString(json);
	}

	private static List<String> strings(JsonElement value) {
		if (value == null || !value.isJsonArray()) return List.of();
		var result = new ArrayList<String>();
		for (var item : value.getAsJsonArray()) result.add(item.isJsonPrimitive() ? item.getAsString() : item.toString());
		return List.copyOf(result);
	}

	private static List<String> acknowledgements(JsonElement evidence) {
		if (evidence == null || !evidence.isJsonObject()
				|| !evidence.getAsJsonObject().has("acknowledgedEvidence")) return List.of();
		return strings(evidence.getAsJsonObject().get("acknowledgedEvidence"));
	}

	private static PGobject jsonb(JsonElement value) throws SQLException {
		var object = new PGobject();
		object.setType("jsonb");
		object.setValue(GSON.toJson(value == null ? new JsonObject() : value));
		return object;
	}

	private static String sha256(String value) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
					.digest(value.getBytes(StandardCharsets.UTF_8)));
		} catch (Exception e) {
			throw new IllegalStateException("Unable to hash calibration report", e);
		}
	}

	private static Double dod(Object checkpoint) {
		return checkpoint instanceof DischargeStageMonitor.Checkpoint value ? value.dodPercent() : null;
	}

	private static Double intervalSeconds(DischargeStageMonitor.Checkpoint checkpoint, Double domainCurrentA) {
		if (checkpoint == null || domainCurrentA == null || domainCurrentA <= 0) return null;
		return checkpoint.lastDeltaAh() / domainCurrentA * 3600.0;
	}

	private static Double target(Object checkpoint, boolean floatTarget) {
		CalibrationCalculations.TemperatureTargets targets = null;
		if (checkpoint instanceof ChargeStageMonitor.Checkpoint value) targets = value.targets();
		if (checkpoint instanceof FloatChargeStageMonitor.Checkpoint value) targets = value.targets();
		if (checkpoint instanceof InspectionStageMonitor.Checkpoint value) targets = value.targets();
		if (targets == null) return null;
		return floatTarget ? targets.floatStringVoltageV() : targets.boostStringVoltageV();
	}

	private static Instant instant(Timestamp value) {
		return value == null ? null : value.toInstant();
	}

	private static Long timestampMillis(Timestamp value) {
		return value == null ? null : value.toInstant().toEpochMilli();
	}

	private static String requireText(String value, String name) {
		var normalized = trimToNull(value);
		if (normalized == null) throw new IllegalArgumentException(name + " is required");
		return normalized;
	}

	private static String trimToNull(String value) {
		if (value == null || value.isBlank()) return null;
		return value.trim();
	}

	private static void setNullableLong(java.sql.PreparedStatement statement, int index, Long value)
			throws SQLException {
		if (value == null) statement.setNull(index, Types.BIGINT);
		else statement.setLong(index, value);
	}

	private static void setNullableDouble(java.sql.PreparedStatement statement, int index, Double value)
			throws SQLException {
		if (value == null) statement.setNull(index, Types.NUMERIC);
		else statement.setDouble(index, value);
	}

	private static <T> T transaction(Connection connection, SqlWork<T> work) throws SQLException {
		connection.setAutoCommit(false);
		try {
			var result = work.run(connection);
			connection.commit();
			return result;
		} catch (SQLException | RuntimeException e) {
			try {
				connection.rollback();
			} catch (SQLException rollback) {
				e.addSuppressed(rollback);
			}
			throw e;
		}
	}

	@FunctionalInterface
	private interface SqlWork<T> {
		T run(Connection connection) throws SQLException;
	}
}
