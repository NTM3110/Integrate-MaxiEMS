package io.openems.edge.bms.service.persistence.implement;

import java.sql.Connection;
import java.sql.SQLException;

/** Typed alarm, section-14 selection and committed-transition delivery schema. */
public final class MonitoringTypedSchemaMigration {
	private MonitoringTypedSchemaMigration() { }
	public static void migrate(Connection connection) throws SQLException {
		if(connection.getAutoCommit())throw new SQLException("Monitoring migration requires caller transaction");
		try (var statement = connection.createStatement()) {
			statement.execute("""
				CREATE TABLE IF NOT EXISTS bms.alarm_policy (
					string_id UUID PRIMARY KEY REFERENCES bms.bms_string(id) ON DELETE CASCADE,
					version BIGINT NOT NULL CHECK(version > 0), mode VARCHAR(16) NOT NULL CHECK(mode IN ('DEFAULT','CUSTOM')),
					low_cell_deviation_fraction DOUBLE PRECISION NOT NULL CHECK(low_cell_deviation_fraction>=0 AND low_cell_deviation_fraction<'Infinity'::float8),
					high_cell_deviation_fraction DOUBLE PRECISION NOT NULL CHECK(high_cell_deviation_fraction>=0 AND high_cell_deviation_fraction<'Infinity'::float8),
					battery_voltage_low_v DOUBLE PRECISION NOT NULL CHECK(battery_voltage_low_v>=0 AND battery_voltage_low_v<'Infinity'::float8),
					battery_voltage_high_v DOUBLE PRECISION NOT NULL CHECK(battery_voltage_high_v>=0 AND battery_voltage_high_v<'Infinity'::float8),
					resistance_baseline_multiplier DOUBLE PRECISION NOT NULL CHECK(resistance_baseline_multiplier>=0 AND resistance_baseline_multiplier<'Infinity'::float8),
					cell_temperature_above_average_c DOUBLE PRECISION NOT NULL CHECK(cell_temperature_above_average_c>=0 AND cell_temperature_above_average_c<'Infinity'::float8),
					cell_temperature_above_ambient_c DOUBLE PRECISION NOT NULL CHECK(cell_temperature_above_ambient_c>=0 AND cell_temperature_above_ambient_c<'Infinity'::float8),
					float_current_baseline_multiplier DOUBLE PRECISION NOT NULL CHECK(float_current_baseline_multiplier>=0 AND float_current_baseline_multiplier<'Infinity'::float8),
					charge_overcurrent_capacity_fraction DOUBLE PRECISION NOT NULL CHECK(charge_overcurrent_capacity_fraction>=0 AND charge_overcurrent_capacity_fraction<'Infinity'::float8),
					low_soc_pct DOUBLE PRECISION NOT NULL CHECK(low_soc_pct>=0 AND low_soc_pct<'Infinity'::float8),
					high_ambient_temperature_c DOUBLE PRECISION NOT NULL CHECK(high_ambient_temperature_c>=0 AND high_ambient_temperature_c<'Infinity'::float8),
					midpoint_imbalance_v DOUBLE PRECISION NOT NULL CHECK(midpoint_imbalance_v>=0 AND midpoint_imbalance_v<'Infinity'::float8),
					updated_at TIMESTAMPTZ NOT NULL, updated_by VARCHAR(120) NOT NULL,
					CHECK(battery_voltage_low_v < battery_voltage_high_v),
					CHECK(low_cell_deviation_fraction < 1 AND high_cell_deviation_fraction < 1),
					CHECK(resistance_baseline_multiplier >= 1 AND charge_overcurrent_capacity_fraction <= 1 AND low_soc_pct <= 100)
				)
				""");
			statement.execute("ALTER TABLE bms.monitoring_alarm_occurrence ADD COLUMN IF NOT EXISTS trigger_policy_version BIGINT NOT NULL DEFAULT 0");
			statement.execute("ALTER TABLE bms.monitoring_alarm_occurrence ADD COLUMN IF NOT EXISTS trigger_reference_kind VARCHAR(40)");
			statement.execute("ALTER TABLE bms.monitoring_alarm_occurrence ADD COLUMN IF NOT EXISTS trigger_reference_value DOUBLE PRECISION");
			statement.execute("ALTER TABLE bms.monitoring_alarm_occurrence ADD COLUMN IF NOT EXISTS trigger_unit VARCHAR(16)");
			statement.execute("ALTER TABLE bms.monitoring_alarm_transition ADD COLUMN IF NOT EXISTS unit VARCHAR(16)");

			statement.execute("""
				CREATE TABLE IF NOT EXISTS bms.section14_record (
					sample_id BIGINT PRIMARY KEY REFERENCES bms.measurement_sample(id) ON DELETE CASCADE,
					selected_at TIMESTAMPTZ NOT NULL, eligibility_source VARCHAR(24)
						CHECK(eligibility_source IS NULL OR eligibility_source='CURRENT_INFERRED')
				)
				""");
			statement.execute("""
				CREATE TABLE IF NOT EXISTS bms.section14_record_reason (
					record_id BIGINT NOT NULL REFERENCES bms.section14_record(sample_id) ON DELETE CASCADE,
					reason_code VARCHAR(40) NOT NULL CHECK(reason_code IN ('PERIODIC_30M','CURRENT_5M','CURRENT_ABOVE_0_1C',
						'CURRENT_RESUMED','VOLTAGE_OUTSIDE_FLOAT_BAND','DISCHARGING_30M','DISCHARGE_10AH','DISCHARGE_TEST_RESULT')),
					occurrence_number BIGINT NOT NULL CHECK(occurrence_number>=0), due_at TIMESTAMPTZ, threshold_value DOUBLE PRECISION,
					observed_value DOUBLE PRECISION, reference_value DOUBLE PRECISION, milestone_ah DOUBLE PRECISION,
					process_id BIGINT REFERENCES bms.calibration_process(id), attempt_number INTEGER,
					stage_id BIGINT REFERENCES bms.calibration_stage(id),stage_attempt_number INTEGER,
					PRIMARY KEY(record_id,reason_code,occurrence_number),
					CHECK((reason_code='DISCHARGE_10AH' AND milestone_ah IS NOT NULL AND milestone_ah>0)
						OR (reason_code<>'DISCHARGE_10AH' AND milestone_ah IS NULL)),
					CHECK((reason_code IN ('DISCHARGE_10AH','DISCHARGE_TEST_RESULT') AND
						((process_id IS NOT NULL AND attempt_number IS NOT NULL AND attempt_number>=0 AND stage_id IS NULL AND stage_attempt_number IS NULL)
						OR (stage_id IS NOT NULL AND stage_attempt_number IS NOT NULL AND stage_attempt_number>=0 AND process_id IS NULL AND attempt_number IS NULL)))
						OR (reason_code NOT IN ('DISCHARGE_10AH','DISCHARGE_TEST_RESULT') AND process_id IS NULL AND attempt_number IS NULL AND stage_id IS NULL AND stage_attempt_number IS NULL)),
					CHECK(threshold_value IS NULL OR abs(threshold_value)<'Infinity'::float8),
					CHECK(observed_value IS NULL OR abs(observed_value)<'Infinity'::float8),
					CHECK(reference_value IS NULL OR abs(reference_value)<'Infinity'::float8),
					CHECK(milestone_ah IS NULL OR milestone_ah<'Infinity'::float8)
				)
				""");
			statement.execute("""
				CREATE OR REPLACE FUNCTION bms.check_section14_reason() RETURNS trigger LANGUAGE plpgsql AS $$
				DECLARE candidate BIGINT;
				BEGIN
					IF TG_TABLE_NAME='section14_record' THEN candidate:=NEW.sample_id;
					ELSE candidate:=OLD.record_id; END IF;
					IF EXISTS(SELECT 1 FROM bms.section14_record WHERE sample_id=candidate)
						AND NOT EXISTS(SELECT 1 FROM bms.section14_record_reason WHERE record_id=candidate) THEN
						RAISE EXCEPTION 'Section14 record requires a selection reason' USING ERRCODE='23514';
					END IF;
					RETURN NULL;
				END $$
				""");
			statement.execute("DROP TRIGGER IF EXISTS section14_record_requires_reason ON bms.section14_record");
			statement.execute("CREATE CONSTRAINT TRIGGER section14_record_requires_reason AFTER INSERT OR UPDATE ON bms.section14_record DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION bms.check_section14_reason()");
			statement.execute("DROP TRIGGER IF EXISTS section14_reason_delete_guard ON bms.section14_record_reason");
			statement.execute("CREATE CONSTRAINT TRIGGER section14_reason_delete_guard AFTER DELETE OR UPDATE ON bms.section14_record_reason DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION bms.check_section14_reason()");

			statement.execute("CREATE INDEX IF NOT EXISTS section14_reason_code_idx ON bms.section14_record_reason(reason_code,record_id)");
			statement.execute("""
				CREATE UNIQUE INDEX IF NOT EXISTS section14_discharge_milestone_unique
				ON bms.section14_record_reason(process_id,attempt_number,reason_code,occurrence_number)
				WHERE reason_code IN ('DISCHARGE_10AH','DISCHARGE_TEST_RESULT')
				""");
			statement.execute("""
				CREATE TABLE IF NOT EXISTS bms.section14_log_state (
					string_id UUID PRIMARY KEY REFERENCES bms.bms_string(id) ON DELETE CASCADE,
					last_source_generation UUID, last_source_sequence BIGINT NOT NULL DEFAULT -1, last_captured_at TIMESTAMPTZ,
					next_periodic_due_at TIMESTAMPTZ, next_current_due_at TIMESTAMPTZ,
					current_episode_number BIGINT NOT NULL DEFAULT 0, voltage_episode_number BIGINT NOT NULL DEFAULT 0,
					current_phase VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN' CHECK(current_phase IN ('UNKNOWN','IDLE','CHARGING','DISCHARGING')),
					current_above BOOLEAN NOT NULL DEFAULT FALSE, voltage_outside BOOLEAN NOT NULL DEFAULT FALSE
				)
				""");
			statement.execute("""
				ALTER TABLE bms.section14_log_state
					ADD COLUMN IF NOT EXISTS current_excursion_started_at TIMESTAMPTZ,
					ADD COLUMN IF NOT EXISTS voltage_excursion_started_at TIMESTAMPTZ,
					ADD COLUMN IF NOT EXISTS next_voltage_due_at TIMESTAMPTZ
				""");
			statement.execute("""
				CREATE TABLE IF NOT EXISTS bms.alarm_email_cursor (
					id INTEGER PRIMARY KEY CHECK(id=1), last_transition_id BIGINT NOT NULL DEFAULT 0
				)
				""");
			statement.execute("""
				CREATE TABLE IF NOT EXISTS bms.alarm_email_transition_seen (
					transition_id BIGINT PRIMARY KEY REFERENCES bms.monitoring_alarm_transition(id) ON DELETE CASCADE
				)
				""");
			statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS monitoring_alarm_transition_owner_unique ON bms.monitoring_alarm_transition(id,occurrence_id)");
			statement.execute("""
				CREATE TABLE IF NOT EXISTS bms.alarm_email_delivery (
					id BIGSERIAL PRIMARY KEY, transition_id BIGINT REFERENCES bms.monitoring_alarm_transition(id) ON DELETE CASCADE,
					occurrence_id BIGINT NOT NULL REFERENCES bms.monitoring_alarm_occurrence(id) ON DELETE CASCADE,
					recipient VARCHAR(254) NOT NULL, kind VARCHAR(16) NOT NULL CHECK(kind IN ('RAISED','CLEARED','REMINDER')),
					reminder_due_at TIMESTAMPTZ, status VARCHAR(16) NOT NULL CHECK(status IN ('PENDING','SENDING','RETRY','SENT','CANCELLED')),
					attempt_count INTEGER NOT NULL CHECK(attempt_count>=0), next_attempt_at TIMESTAMPTZ NOT NULL,
					sent_at TIMESTAMPTZ, last_error_code VARCHAR(64),
					FOREIGN KEY(transition_id,occurrence_id) REFERENCES bms.monitoring_alarm_transition(id,occurrence_id) ON DELETE CASCADE,
					CHECK(status<>'SENT' OR sent_at IS NOT NULL),
					CHECK((kind='REMINDER' AND transition_id IS NULL AND reminder_due_at IS NOT NULL)
						OR (kind IN ('RAISED','CLEARED') AND transition_id IS NOT NULL AND reminder_due_at IS NULL))
				)
				""");
			statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS alarm_email_transition_delivery_unique ON bms.alarm_email_delivery(transition_id,recipient,kind) WHERE transition_id IS NOT NULL");
			statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS alarm_email_reminder_unique ON bms.alarm_email_delivery(occurrence_id,recipient,reminder_due_at) WHERE kind='REMINDER'");
			statement.execute("CREATE INDEX IF NOT EXISTS alarm_email_due_idx ON bms.alarm_email_delivery(next_attempt_at,id) WHERE status IN ('PENDING','RETRY','SENDING')");
			initializeEmailCutover(connection);
			statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS section14_stage_discharge_milestone_unique ON bms.section14_record_reason(stage_id,stage_attempt_number,reason_code,occurrence_number) WHERE stage_id IS NOT NULL");

		}
	}
	/** Migration-time snapshot: the first runtime poll must consume every new transition after DB readiness. */
	public static void initializeEmailCutover(Connection connection)throws SQLException{
		if(connection.getAutoCommit())throw new SQLException("Email cutover requires caller transaction");
		boolean cutover;
		try(var init=connection.prepareStatement("INSERT INTO bms.alarm_email_cursor(id,last_transition_id) SELECT 1,COALESCE(MAX(id),0) FROM bms.monitoring_alarm_transition ON CONFLICT DO NOTHING RETURNING id");var row=init.executeQuery()){
			cutover=row.next();
		}
		if(cutover)try(var seen=connection.createStatement()){
			seen.execute("INSERT INTO bms.alarm_email_transition_seen(transition_id) SELECT id FROM bms.monitoring_alarm_transition ON CONFLICT DO NOTHING");
		}
	}

	/** Install after the typed process-attempt schema and legacy backfill are verified. */
	public static void installAttemptOwnership(Connection connection) throws SQLException {
		try(var statement=connection.createStatement()) {
			statement.execute("""
				DO $$ BEGIN
					IF NOT EXISTS(SELECT 1 FROM pg_constraint WHERE conname='section14_process_attempt_fk'
							AND conrelid='bms.section14_record_reason'::regclass) THEN
						ALTER TABLE bms.section14_record_reason ADD CONSTRAINT section14_process_attempt_fk
							FOREIGN KEY(process_id,attempt_number) REFERENCES bms.calibration_process_attempt(calibration_process_id,attempt_number);
						ALTER TABLE bms.section14_record_reason ADD CONSTRAINT section14_stage_attempt_fk
							FOREIGN KEY(stage_id,stage_attempt_number) REFERENCES bms.calibration_stage_attempt(calibration_stage_id,attempt_number);
					END IF;
				END $$
				""");
			statement.execute("""
				CREATE OR REPLACE FUNCTION bms.check_section14_process_owner() RETURNS trigger LANGUAGE plpgsql AS $$
				BEGIN
					IF (NEW.process_id IS NOT NULL OR NEW.stage_id IS NOT NULL) AND NOT EXISTS(
						SELECT 1 FROM bms.section14_record r JOIN bms.measurement_sample m ON m.id=r.sample_id
						LEFT JOIN bms.calibration_process p ON p.id=NEW.process_id
						LEFT JOIN bms.calibration_stage stage ON stage.id=NEW.stage_id
						JOIN bms.calibration_event e ON e.id=COALESCE(p.calibration_event_id,stage.calibration_event_id)
						WHERE r.sample_id=NEW.record_id AND m.string_id=e.string_id) THEN
						RAISE EXCEPTION 'Section14 discharge reason belongs to another string' USING ERRCODE='23514';
					END IF;
					RETURN NULL;
				END $$
				""");
			statement.execute("DROP TRIGGER IF EXISTS section14_process_owner ON bms.section14_record_reason");
			statement.execute("CREATE CONSTRAINT TRIGGER section14_process_owner AFTER INSERT OR UPDATE ON bms.section14_record_reason DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION bms.check_section14_process_owner()");
		}
	}

	public static void retireLegacyHistory(Connection connection) throws SQLException {
		try(var statement=connection.createStatement()) {
			for(var table:java.util.List.of("monitoring_5m","monitoring_10m","monitoring_hourly","monitoring_raw","monitoring_history_state","email_alert_event"))
				statement.execute("DROP TABLE IF EXISTS bms." + table);
			for(var table:java.util.List.of("monitoring_alarm_occurrence","monitoring_alarm_transition")) {
				for(var column:java.util.List.of("reference_event_id","reference_curve_version_id","reference_process_id",
						"reference_process_attempt","reference_float_sample_id","reference_voc_sample_id","reference_content_hash"))
					statement.execute("ALTER TABLE bms."+table+" DROP COLUMN IF EXISTS "+column);
			}
		}
	}
}
