package io.openems.edge.bms.service.monitoring.contracts;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import io.openems.edge.bms.service.monitoring.model.ActiveCalibrationContext;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;

/** Public read/acknowledgement boundary for durable monitoring alarms. */
public interface MonitoringAlarmService {

	enum AcknowledgeResult {
		ACKNOWLEDGED_ACTIVE, ACKNOWLEDGED_AND_CLEARED, ALREADY_ACKNOWLEDGED, NOT_ACTIVE, NOT_FOUND
	}

	record AlarmTransition(long id, String type, Instant transitionedAt, String actor, Double observedValue,
			Double thresholdValue, String reason, BmsMonitoringSnapshot.ReferenceIdentity reference,
			java.util.UUID sourceGeneration, long sourceSequence, Instant sourceCapturedAt, int policyVersion, List<Integer> affectedCellIndices) {
		public AlarmTransition { affectedCellIndices = List.copyOf(affectedCellIndices); }
		public AlarmTransition(long id, String type, Instant transitionedAt, String actor, Double observedValue, Double thresholdValue, String reason, BmsMonitoringSnapshot.ReferenceIdentity reference, UUID sourceGeneration, long sourceSequence, Instant sourceCapturedAt, int policyVersion) {
			this(id,type,transitionedAt,actor,observedValue,thresholdValue,reason,reference,sourceGeneration,sourceSequence,sourceCapturedAt,policyVersion,List.of());
		}
	}

	record AlarmOccurrence(long id, String stringKey, BmsMonitoringSnapshot.Alarm alarm, String subjectKey,
			Integer cellIndex, String status, boolean conditionActive, Instant raisedAt, Instant conditionClearedAt,
			Instant clearedAt, Instant acknowledgedAt, String acknowledgedBy, Double triggerObservedValue,
			Double triggerThresholdValue, String triggerReason, java.util.UUID triggerGeneration,
			long triggerSequence, Instant triggerCapturedAt, BmsMonitoringSnapshot.ReferenceIdentity reference,
			ActiveCalibrationContext activeCalibration, int policyVersion, int raiseSamples, int clearSamples,
			double hysteresisValue, String hysteresisUnit, boolean latching, List<AlarmTransition> transitions, long triggerPolicyVersion, TriggerFacts triggerFacts, List<Integer> affectedCellIndices, List<Integer> currentAffectedCellIndices, List<Integer> triggerAffectedCellIndices) {

		public AlarmOccurrence(long id, String stringKey, BmsMonitoringSnapshot.Alarm alarm, String subjectKey,
			Integer cellIndex, String status, boolean conditionActive, Instant raisedAt, Instant conditionClearedAt,
			Instant clearedAt, Instant acknowledgedAt, String acknowledgedBy, Double triggerObservedValue,
			Double triggerThresholdValue, String triggerReason, java.util.UUID triggerGeneration,
			long triggerSequence, Instant triggerCapturedAt, BmsMonitoringSnapshot.ReferenceIdentity reference,
			ActiveCalibrationContext activeCalibration, int policyVersion, int raiseSamples, int clearSamples,
			double hysteresisValue, String hysteresisUnit, boolean latching, List<AlarmTransition> transitions, long triggerPolicyVersion, TriggerFacts triggerFacts) {
			this(id,stringKey,alarm,subjectKey,cellIndex,status,conditionActive,raisedAt,conditionClearedAt,clearedAt,acknowledgedAt,acknowledgedBy,triggerObservedValue,triggerThresholdValue,triggerReason,triggerGeneration,triggerSequence,triggerCapturedAt,reference,activeCalibration,policyVersion,raiseSamples,clearSamples,hysteresisValue,hysteresisUnit,latching,transitions,triggerPolicyVersion,triggerFacts,List.of(),List.of(),List.of());
		}
        public AlarmOccurrence(long id, String stringKey, BmsMonitoringSnapshot.Alarm alarm, String subjectKey,
			Integer cellIndex, String status, boolean conditionActive, Instant raisedAt, Instant conditionClearedAt,
			Instant clearedAt, Instant acknowledgedAt, String acknowledgedBy, Double triggerObservedValue,
			Double triggerThresholdValue, String triggerReason, java.util.UUID triggerGeneration,
			long triggerSequence, Instant triggerCapturedAt, BmsMonitoringSnapshot.ReferenceIdentity reference,
			ActiveCalibrationContext activeCalibration, int policyVersion, int raiseSamples, int clearSamples,
			double hysteresisValue, String hysteresisUnit, boolean latching, List<AlarmTransition> transitions, long triggerPolicyVersion) {
            this(id,stringKey,alarm,subjectKey,cellIndex,status,conditionActive,raisedAt,conditionClearedAt,clearedAt,acknowledgedAt,acknowledgedBy,triggerObservedValue,triggerThresholdValue,triggerReason,triggerGeneration,triggerSequence,triggerCapturedAt,reference,activeCalibration,policyVersion,raiseSamples,clearSamples,hysteresisValue,hysteresisUnit,latching,transitions,triggerPolicyVersion,null);
        }

        public AlarmOccurrence(long id, String stringKey, BmsMonitoringSnapshot.Alarm alarm, String subjectKey,
			Integer cellIndex, String status, boolean conditionActive, Instant raisedAt, Instant conditionClearedAt,
			Instant clearedAt, Instant acknowledgedAt, String acknowledgedBy, Double triggerObservedValue,
			Double triggerThresholdValue, String triggerReason, java.util.UUID triggerGeneration,
			long triggerSequence, Instant triggerCapturedAt, BmsMonitoringSnapshot.ReferenceIdentity reference,
			ActiveCalibrationContext activeCalibration, int policyVersion, int raiseSamples, int clearSamples,
			double hysteresisValue, String hysteresisUnit, boolean latching, List<AlarmTransition> transitions) {
            this(id,stringKey,alarm,subjectKey,cellIndex,status,conditionActive,raisedAt,conditionClearedAt,clearedAt,acknowledgedAt,acknowledgedBy,triggerObservedValue,triggerThresholdValue,triggerReason,triggerGeneration,triggerSequence,triggerCapturedAt,reference,activeCalibration,policyVersion,raiseSamples,clearSamples,hysteresisValue,hysteresisUnit,latching,transitions,0);
        }

		public AlarmOccurrence {
			transitions = List.copyOf(transitions);
			affectedCellIndices = List.copyOf(affectedCellIndices);
			currentAffectedCellIndices = List.copyOf(currentAffectedCellIndices);
			triggerAffectedCellIndices = List.copyOf(triggerAffectedCellIndices);
		}
	}

	record TriggerFacts(String referenceKind, Double referenceValue, String unit, Long sampleId) {
		public TriggerFacts(String referenceKind, Double referenceValue, String unit) {
			this(referenceKind, referenceValue, unit, null);
		}
	}
	/** Last publication committed by the alarm processor for one string. */
	record ProcessorCheckpoint(UUID publicationGeneration, Long publicationRevision, Instant processedAt) {
		public static ProcessorCheckpoint unavailable() {
			return new ProcessorCheckpoint(null, null, null);
		}
	}

	record AlarmListResult(List<AlarmOccurrence> alarms, ProcessorCheckpoint processorCheckpoint) {
		public AlarmListResult {
			alarms = List.copyOf(alarms);
		}
	}

	List<AlarmOccurrence> list(String stringKey, boolean includeCleared, int offset, int limit) throws SQLException;

	/** Read occurrences and the processing watermark from one database snapshot. */
	AlarmListResult listWithCheckpoint(String stringKey, boolean includeCleared, int offset, int limit)
			throws SQLException;

    record AlarmFilter(String alarm, String status, Integer cellIndex, Instant from, Instant to, Instant cursorAt, Long cursorId) {
        public AlarmFilter(String alarm,String status,Integer cellIndex,Instant from,Instant to) {this(alarm,status,cellIndex,from,to,null,null);}
        public AlarmFilter {
            if (alarm != null) BmsMonitoringSnapshot.Alarm.valueOf(alarm);
            if (status != null && !List.of("ACTIVE", "CLEARED", "LATCHED").contains(status)) throw new IllegalArgumentException("Invalid alarm status");
            if (cellIndex != null && cellIndex < 1) throw new IllegalArgumentException("Invalid cellIndex");
            if (from != null && to != null && from.isAfter(to)) throw new IllegalArgumentException("Invalid time range");
            if((cursorAt==null)!=(cursorId==null)||cursorId!=null&&cursorId<1)throw new IllegalArgumentException("Invalid alarm cursor");
        }
        public static AlarmFilter none() { return new AlarmFilter(null, null, null, null, null); }
    }
    default AlarmListResult listWithCheckpoint(String stringKey, boolean includeCleared, int offset, int limit, AlarmFilter filter) throws SQLException {
        return listWithCheckpoint(stringKey, includeCleared, offset, limit);
    }
	/** Permanently removes closed alarm history while retaining live alarms and measurements. */
	record ClearHistoryResult(long deletedCount, long deletedTransitionCount, long deletedEmailCount) { }
	default ClearHistoryResult clearHistory(io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal actor) throws SQLException {
		throw new UnsupportedOperationException("Alarm history clear is unavailable");
	}

	AcknowledgeResult acknowledge(long occurrenceId, String actor, Instant acknowledgedAt) throws SQLException;
}
