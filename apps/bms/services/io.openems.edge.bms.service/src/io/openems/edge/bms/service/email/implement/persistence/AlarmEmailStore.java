package io.openems.edge.bms.service.email.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import io.openems.edge.bms.service.email.contracts.EmailAlertService;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.Alarm;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;

/** Durable per-recipient outbox built only from committed alarm transitions. */
public final class AlarmEmailStore {
	private final BmsDatabase database;
	public AlarmEmailStore(BmsDatabase database) { this.database = database; }
	public record Delivery(long id, long occurrenceId, String recipient, String kind, String stringKey,
			String alarm, Integer cellIndex, Double observedValue, Double thresholdValue, String reason, int attempts,String unit) { }
	public void enqueue(EmailAlertService.Settings settings, Instant now) throws SQLException {
		try (var connection = this.database.getConnection()) {
			connection.setAutoCommit(false);
			try {
				if (this.database.usesR3Schema()) {
					io.openems.edge.bms.service.alarms.implement.persistence.AlarmHistoryClearStore.lockMutation(connection);
					enqueueR3(connection, settings, now);
					connection.commit();
					return;
				}
				// Migration initializes historical seen IDs. Repairing a missing cursor must not discard new alarms.
				try(var init=connection.createStatement()){init.executeUpdate("INSERT INTO bms.alarm_email_cursor(id,last_transition_id) VALUES(1,0) ON CONFLICT DO NOTHING");}

				long cursor;
				try (var lock = connection.prepareStatement("SELECT last_transition_id FROM bms.alarm_email_cursor WHERE id=1 FOR UPDATE"); var rows=lock.executeQuery()) {
					rows.next(); cursor=rows.getLong(1);
				}

				long max=cursor;
				try (var query=connection.prepareStatement("SELECT t.id,t.occurrence_id,t.transition_type,o.alarm_type FROM bms.monitoring_alarm_transition t JOIN bms.monitoring_alarm_occurrence o ON o.id=t.occurrence_id WHERE NOT EXISTS(SELECT 1 FROM bms.alarm_email_transition_seen v WHERE v.transition_id=t.id) ORDER BY t.id LIMIT 500")) {
					try (var rows=query.executeQuery()) {
						while(rows.next()) {
							max=rows.getLong(1);
							try(var seen=connection.prepareStatement("INSERT INTO bms.alarm_email_transition_seen(transition_id) VALUES(?) ON CONFLICT DO NOTHING")) { seen.setLong(1,max);seen.executeUpdate(); }
							String kind=rows.getString(3), alarm=rows.getString(4);
							if (!settings.enabled() || !selected(settings.categories(),alarm)
									|| !("RAISED".equals(kind) || settings.sendRecovery() && "CLEARED".equals(kind))) continue;
							for (var recipient:settings.recipients()) insert(connection,max,rows.getLong(2),recipient,kind,null,now,false);
						}
					}
				}
				try(var update=connection.prepareStatement("UPDATE bms.alarm_email_cursor SET last_transition_id=GREATEST(last_transition_id,?) WHERE id=1")) {
					update.setLong(1,max); update.executeUpdate();
				}
				if(settings.enabled()) {
					long interval=settings.reminderMinutes()*60L;
					var due=Instant.ofEpochSecond(now.getEpochSecond()/interval*interval);
					try(var query=connection.prepareStatement("SELECT o.id,o.alarm_type FROM bms.monitoring_alarm_occurrence o WHERE o.cleared_at IS NULL AND o.raised_at<=?")) {
						query.setTimestamp(1,Timestamp.from(due.minusSeconds(interval)));
						try(var rows=query.executeQuery()) {
							while(rows.next()) if(selected(settings.categories(),rows.getString(2))) {
								for(var recipient:settings.recipients()) insert(connection,null,rows.getLong(1),recipient,"REMINDER",due,now,false);
							}
						}
					}
				}
				connection.commit();
			} catch(SQLException|RuntimeException error) { connection.rollback(); throw error; }
		}
	}
	private static void enqueueR3(Connection connection, EmailAlertService.Settings settings, Instant now)
			throws SQLException {
		try (var transitions = connection.prepareStatement("""
				SELECT t.id,t.occurrence_id,t.transition_type,o.alarm_type FROM bms.alarm_transition t
				JOIN bms.alarm_occurrence o ON o.id=t.occurrence_id
				WHERE t.email_considered_at IS NULL ORDER BY t.id LIMIT 500 FOR UPDATE OF t SKIP LOCKED
				"""); var rows = transitions.executeQuery();
				var considered = connection.prepareStatement(
						"UPDATE bms.alarm_transition SET email_considered_at=? WHERE id=?")) {
			while (rows.next()) {
				var id = rows.getLong(1);
				var kind = rows.getString(3);
				if (settings.enabled() && selected(settings.categories(), rows.getString(4))
						&& ("RAISED".equals(kind) || settings.sendRecovery() && "CLEARED".equals(kind))) {
					for (var recipient : settings.recipients()) {
						insert(connection, id, rows.getLong(2), recipient, kind, null, now, true);
					}
				}
				considered.setTimestamp(1, Timestamp.from(now));
				considered.setLong(2, id);
				considered.executeUpdate();
			}
		}
		if (!settings.enabled()) return;
		long interval = settings.reminderMinutes() * 60L;
		var due = Instant.ofEpochSecond(now.getEpochSecond() / interval * interval);
		try (var query = connection.prepareStatement("""
				SELECT id,alarm_type FROM bms.alarm_occurrence WHERE cleared_at IS NULL AND raised_at<=?
				""")) {
			query.setTimestamp(1, Timestamp.from(due.minusSeconds(interval)));
			try (var rows = query.executeQuery()) {
				while (rows.next()) {
					if (!selected(settings.categories(), rows.getString(2))) continue;
					for (var recipient : settings.recipients()) {
						insert(connection, null, rows.getLong(1), recipient, "REMINDER", due, now, true);
					}
				}
			}
		}
	}

	private static void insert(Connection connection,Long transition,long occurrence,String recipient,String kind,Instant due,Instant now,boolean r3) throws SQLException {
		var table = r3 ? "bms.email_delivery" : "bms.alarm_email_delivery";
		if("REMINDER".equals(kind)) try(var previous=connection.prepareStatement("SELECT 1 FROM " + table + " WHERE occurrence_id=? AND recipient=? AND kind='RAISED' AND status='SENT'")) {
			previous.setLong(1,occurrence);previous.setString(2,recipient);try(var row=previous.executeQuery()) {if(!row.next())return;}
		}
		try(var insert=connection.prepareStatement("INSERT INTO " + table + "(transition_id,occurrence_id,recipient,kind,reminder_due_at,status,attempt_count,next_attempt_at) VALUES(?,?,?,?,?,'PENDING',0,?) ON CONFLICT DO NOTHING")) {
			insert.setObject(1,transition);insert.setLong(2,occurrence);insert.setString(3,recipient);insert.setString(4,kind);
			insert.setTimestamp(5,due==null?null:Timestamp.from(due));insert.setTimestamp(6,Timestamp.from(now));insert.executeUpdate();
		}
	}
	public Delivery claim(Instant now) throws SQLException {
		try(var connection=this.database.getConnection()) {
			connection.setAutoCommit(false);
			try(var cancel=connection.prepareStatement(sql("""
					UPDATE bms.alarm_email_delivery d SET status='CANCELLED'
					FROM bms.monitoring_alarm_occurrence o WHERE o.id=d.occurrence_id
					AND d.kind='REMINDER' AND d.status IN ('PENDING','RETRY','SENDING')
					AND o.cleared_at IS NOT NULL
					"""))){cancel.executeUpdate();}
			try(var query=connection.prepareStatement(sql("""
					SELECT d.id,d.occurrence_id,d.recipient,d.kind,s.string_key,o.alarm_type,o.cell_index,
						CASE WHEN d.kind='REMINDER' THEN o.trigger_observed_value ELSE transition.observed_value END,
						CASE WHEN d.kind='REMINDER' THEN o.trigger_threshold_value ELSE transition.threshold_value END,
						CASE WHEN d.kind='REMINDER' THEN o.trigger_reason ELSE transition.reason END,d.attempt_count,
						CASE WHEN d.kind='REMINDER' THEN o.trigger_unit ELSE transition.unit END
					FROM bms.alarm_email_delivery d JOIN bms.monitoring_alarm_occurrence o ON o.id=d.occurrence_id
					JOIN bms.bms_string s ON s.id=o.string_id
					LEFT JOIN bms.monitoring_alarm_transition transition ON transition.id=d.transition_id
					WHERE d.status IN ('PENDING','RETRY','SENDING') AND d.next_attempt_at<=?
					AND (d.kind<>'REMINDER' OR o.cleared_at IS NULL)
					ORDER BY d.id LIMIT 1 FOR UPDATE OF d SKIP LOCKED
					"""))) {
				query.setTimestamp(1,Timestamp.from(now));
				Delivery result;
				try(var row=query.executeQuery()) {
					if(!row.next()) { connection.commit();return null; }
					result=new Delivery(row.getLong(1),row.getLong(2),row.getString(3),row.getString(4),row.getString(5),row.getString(6),
							(Integer)row.getObject(7),number(row,8),number(row,9),row.getString(10),row.getInt(11)+1,row.getString(12));
				}
				try(var update=connection.prepareStatement(sql("UPDATE bms.alarm_email_delivery SET status='SENDING',attempt_count=attempt_count+1,next_attempt_at=? WHERE id=?"))) {
					update.setTimestamp(1,Timestamp.from(now.plusSeconds(120)));update.setLong(2,result.id());update.executeUpdate();
				}
				connection.commit();return result;
			} catch(SQLException|RuntimeException error) {connection.rollback();throw error;}
		}
	}
	public void complete(Delivery value,boolean success,Instant now) throws SQLException {
		try(var connection=this.database.getConnection();var update=connection.prepareStatement(sql("UPDATE bms.alarm_email_delivery SET status=?,sent_at=?,last_error_code=?,next_attempt_at=? WHERE id=? AND status='SENDING' AND attempt_count=?"))) {
			update.setString(1,success?"SENT":"RETRY");update.setTimestamp(2,success?Timestamp.from(now):null);
			update.setString(3,success?null:"SMTP_DELIVERY_FAILED");
			update.setTimestamp(4,Timestamp.from(now.plusSeconds(Math.min(3600,30L<<Math.min(7,value.attempts())))));
			update.setLong(5,value.id());update.setInt(6,value.attempts());update.executeUpdate();
		}
	}
	public List<EmailAlertService.DeliveryStatus> statuses() throws SQLException {
		var result = new java.util.ArrayList<EmailAlertService.DeliveryStatus>();
		try (var connection = this.database.getConnection(); var query = connection.prepareStatement(sql("""
				SELECT d.id,o.cleared_at IS NULL,d.sent_at,d.status,COALESCE(d.sent_at,d.next_attempt_at),
					d.occurrence_id,s.string_key,o.alarm_type,o.cell_index,d.recipient,d.kind,d.attempt_count,
					CASE WHEN d.status IN ('PENDING','RETRY') THEN d.next_attempt_at END,
					d.reminder_due_at,d.last_error_code
				FROM bms.alarm_email_delivery d
				JOIN bms.monitoring_alarm_occurrence o ON o.id=d.occurrence_id
				JOIN bms.bms_string s ON s.id=o.string_id
				ORDER BY d.id DESC LIMIT 200
				""")); var rows = query.executeQuery()) {
			while (rows.next()) {
				var sentAt = epochMillis(rows.getTimestamp(3));
				var updatedAt = epochMillis(rows.getTimestamp(5));
				result.add(new EmailAlertService.DeliveryStatus("alarm-delivery:" + rows.getLong(1),
						rows.getBoolean(2), sentAt == null ? 0L : sentAt, rows.getString(4),
						updatedAt == null ? 0L : updatedAt, Long.toString(rows.getLong(6)), rows.getString(7),
						rows.getString(8), rows.getObject(9, Integer.class), rows.getString(10), rows.getString(11),
						rows.getInt(12), epochMillis(rows.getTimestamp(13)), epochMillis(rows.getTimestamp(14)),
						rows.getString(15)));
			}
		}
		return List.copyOf(result);
	}

	private String sql(String statement) {
		if (!this.database.usesR3Schema()) return statement;
		return statement.replace("bms.alarm_email_delivery", "bms.email_delivery")
				.replace("bms.monitoring_alarm_occurrence", "bms.alarm_occurrence")
				.replace("bms.monitoring_alarm_transition", "bms.alarm_transition")
				.replace("bms.bms_string", "bms.battery_string");
	}

	private static Double number(java.sql.ResultSet row, int column) throws SQLException {
		var value = (Number) row.getObject(column);
		return value == null ? null : value.doubleValue();
	}

	private static Long epochMillis(Timestamp timestamp) {
		return timestamp == null ? null : timestamp.getTime();
	}

	public static boolean selected(List<String> categories,String alarm) {
		if(categories.contains(alarm))return true;
		String legacy=switch(Alarm.valueOf(alarm)) {
			case SENSOR_MODULE_FAILURE -> "missing-stale-data";
			case CELL_RESISTANCE -> "high-resistance";
			case CELL_TEMPERATURE,HIGH_AMBIENT_TEMPERATURE -> "high-temperature";
			case LOW_CELL_VOLTAGE,BATTERY_VOLTAGE_LOW -> "low-voltage";
			case HIGH_CELL_VOLTAGE,BATTERY_VOLTAGE_HIGH -> "high-voltage";
			default -> "";
		};
		return categories.contains(legacy);
	}
}
