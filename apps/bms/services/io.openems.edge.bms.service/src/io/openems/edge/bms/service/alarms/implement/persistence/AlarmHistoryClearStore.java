package io.openems.edge.bms.service.alarms.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;

import io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal;
import io.openems.edge.bms.service.auth.model.PlatformRole;
import io.openems.edge.bms.service.monitoring.contracts.MonitoringAlarmService.ClearHistoryResult;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;

/** Atomically purges closed alarm records, preserving measurements and live alarm state. */
public final class AlarmHistoryClearStore {
	static final long HISTORY_LOCK = 7165463149039L;
	private final BmsDatabase database;

	public AlarmHistoryClearStore(BmsDatabase database) { this.database = database; }

	public ClearHistoryResult clear(AuthenticatedPrincipal actor) throws SQLException {
		if (actor == null || !actor.hasRole(PlatformRole.PLATFORM_ADMIN)) {
			throw new SecurityException("Only PLATFORM_ADMIN can permanently delete closed alarm history");
		}
		if (!this.database.usesR3Schema()) throw new UnsupportedOperationException("Alarm history purge requires R3");
		try (var connection = this.database.getConnection()) {
			connection.setAutoCommit(false);
			try {
				String name;
				try (var query=connection.prepareStatement("""
						SELECT display_name FROM bms.account
						WHERE id=? AND enabled AND bms_role='PLATFORM_ADMIN' AND NOT password_change_required FOR SHARE
						""")) {
					query.setObject(1,actor.id());
					try (var rows=query.executeQuery()) {
						if (!rows.next()) throw new SecurityException("Administrator access was revoked");
						name=rows.getString(1);
					}
				}
				try (var query=connection.prepareStatement("SELECT pg_advisory_xact_lock(?)")) {
					query.setLong(1,HISTORY_LOCK);query.execute();
				}
				long deleted;
				long transitions;
				long emails;
				try (var sql=connection.createStatement()) {
					sql.execute("CREATE TEMP TABLE alarm_purge_targets(id bigint PRIMARY KEY) ON COMMIT DROP");
					sql.execute("""
						INSERT INTO alarm_purge_targets
						SELECT o.id FROM bms.alarm_occurrence o
						WHERE o.status='CLEARED' AND NOT o.condition_active AND o.cleared_at IS NOT NULL
						 AND NOT EXISTS (SELECT 1 FROM bms.alarm_condition state WHERE state.occurrence_id=o.id AND state.lifecycle_status<>'INACTIVE')
						ORDER BY o.id FOR UPDATE OF o
						""");
					sql.execute("""
						CREATE TEMP TABLE alarm_purge_actions ON COMMIT DROP AS
						SELECT action_id AS id FROM bms.alarm_transition WHERE occurrence_id IN (SELECT id FROM alarm_purge_targets)
						UNION SELECT id FROM bms.audit_action WHERE ack_occurrence_id IN (SELECT id FROM alarm_purge_targets)
						""");
					try (var inconsistent=sql.executeQuery("""
						SELECT EXISTS (SELECT 1 FROM bms.email_delivery d
						 JOIN bms.alarm_transition t ON t.id=d.transition_id
						 WHERE t.occurrence_id IN (SELECT id FROM alarm_purge_targets)
						 AND d.occurrence_id NOT IN (SELECT id FROM alarm_purge_targets))
						""")) {
						inconsistent.next();
						if (inconsistent.getBoolean(1)) throw new SQLException("Cannot purge closed history: an active email record references a closed alarm transition", "55000");
					}
					// Keep the measurement and its saved reason/value, but remove the deleted alarm's identities.
					sql.executeUpdate("""
						UPDATE bms.measurement_reason SET alarm_occurrence_id=NULL,occurrence_number=NULL,alarm_history_purged_at=clock_timestamp()
						WHERE alarm_occurrence_id IN (SELECT id FROM alarm_purge_targets)
						""");
					sql.executeUpdate("UPDATE bms.alarm_condition SET occurrence_id=NULL WHERE lifecycle_status='INACTIVE' AND occurrence_id IN (SELECT id FROM alarm_purge_targets)");
					sql.executeUpdate("UPDATE bms.alarm_occurrence SET ack_transition_id=NULL WHERE id IN (SELECT id FROM alarm_purge_targets)");
					emails=sql.executeLargeUpdate("DELETE FROM bms.email_delivery WHERE occurrence_id IN (SELECT id FROM alarm_purge_targets)");
					transitions=sql.executeLargeUpdate("DELETE FROM bms.alarm_transition WHERE occurrence_id IN (SELECT id FROM alarm_purge_targets)");
					// Only alarm-owned audit rows are removable. Shared or unrelated domain evidence remains protected by its FKs.
					sql.executeUpdate("""
						DELETE FROM bms.audit_action a WHERE a.id IN (SELECT id FROM alarm_purge_actions)
						 AND (left(a.command_code,6)='ALARM_' OR a.command_code IN ('ACK_ALARM','ACKNOWLEDGE_ALARM'))
						 AND NOT EXISTS (SELECT 1 FROM bms.alarm_transition t WHERE t.action_id=a.id)
						 AND NOT EXISTS (SELECT 1 FROM bms.asset_change x WHERE x.action_id=a.id)
						 AND NOT EXISTS (SELECT 1 FROM bms.string_change x WHERE x.action_id=a.id)
						 AND NOT EXISTS (SELECT 1 FROM bms.calibration_runtime x WHERE x.safety_confirmed_action_id=a.id)
						 AND NOT EXISTS (SELECT 1 FROM bms.calibration_action x WHERE x.action_id=a.id)
						 AND NOT EXISTS (SELECT 1 FROM bms.calibration_detail x WHERE x.action_id=a.id)
						 AND NOT EXISTS (SELECT 1 FROM bms.battery_string_config_version x WHERE x.action_id=a.id)
						""");
					// A shared audit row may own unrelated domain changes. Erase only its deleted-alarm acknowledgement facts.
					sql.executeUpdate("""
						UPDATE bms.audit_action SET ack_occurrence_id=NULL,ack_observation_state=NULL,
						 ack_before_status=NULL,ack_before_condition_active=NULL,ack_before_acknowledged_at=NULL,
						 ack_before_actor_name=NULL,ack_after_acknowledged_at=NULL,ack_after_actor_name=NULL
						WHERE ack_occurrence_id IN (SELECT id FROM alarm_purge_targets)
						""");
					deleted=sql.executeLargeUpdate("DELETE FROM bms.alarm_occurrence WHERE id IN (SELECT id FROM alarm_purge_targets)");
				}
				try (var insert=connection.prepareStatement("""
						INSERT INTO bms.audit_action(recorded_at,actor_kind,actor_account_id,actor_name_at_action,
						 actor_role_at_action,command_code,outcome,reason)
						VALUES (clock_timestamp(),'ACCOUNT',?,?,'PLATFORM_ADMIN','ALARM_HISTORY_PURGED','SUCCESS',?)
						""")) {
					insert.setObject(1,actor.id());insert.setString(2,name);
					insert.setString(3,"Permanently deleted "+deleted+" closed alarm occurrences, "+transitions+" transitions and "+emails+" email delivery records across all strings.");
					insert.executeUpdate();
				}
				connection.commit();return new ClearHistoryResult(deleted,transitions,emails);
			} catch (SQLException|RuntimeException error) {
				connection.rollback();throw error;
			}
		}
	}

	/** Processing, acknowledgement and outbox enqueue take shared locks; the purge takes the exclusive counterpart. */
	public static void lockMutation(Connection connection) throws SQLException {
		try (var lock=connection.prepareStatement("SELECT pg_advisory_xact_lock_shared(?)")) {
			lock.setLong(1,HISTORY_LOCK);lock.execute();
		}
	}
}
