package io.openems.edge.bms.service.persistence.implement;

import java.sql.Connection;
import java.sql.SQLException;

/** Typed site, asset and restart state; no operational measurement history is deleted here. */
final class TypedNonCalibrationMigration {
	private TypedNonCalibrationMigration() { }

	static boolean columnExists(Connection connection, String table, String column) throws SQLException {
		try (var query=connection.prepareStatement("""
			SELECT 1 FROM information_schema.columns WHERE table_schema='bms' AND table_name=? AND column_name=?
			""")) {
			query.setString(1,table); query.setString(2,column);
			try (var rows=query.executeQuery()) { return rows.next(); }
		}
	}


	private static void migrateLegacySiteProfile(Connection connection) throws SQLException {
		try (var query=connection.prepareStatement("SELECT setting_value FROM bms.site_setting WHERE setting_key='asset_management.site_profile.v1'")) {
			try (var rows=query.executeQuery()) {
				if (!rows.next()) return;
				var value=com.google.gson.JsonParser.parseString(rows.getString(1));
				if (!value.isJsonObject()) throw new SQLException("Malformed legacy site profile", "22023");
				var fields=java.util.List.of("owner","operationalTeam","substation","coordinates","maxicomSerial");
				var profile=value.getAsJsonObject();
				for (var entry:profile.entrySet()) {
					if (!fields.contains(entry.getKey()) || !(entry.getValue().isJsonNull()
							|| entry.getValue().isJsonPrimitive() && entry.getValue().getAsJsonPrimitive().isString()))
						throw new SQLException("Unmapped legacy site profile field", "22023");
				}
				try (var existing=connection.prepareStatement("SELECT owner,operational_team,substation,coordinates,maxicom_serial FROM bms.asset_site_profile WHERE id=1");
						var typed=existing.executeQuery()) {
					if (typed.next()) {
						for (var index=0; index<fields.size();index++) {
							var field=profile.get(fields.get(index));
							String text=field==null || field.isJsonNull() || field.getAsString().isEmpty() ? null : field.getAsString();
							if (!java.util.Objects.equals(text,typed.getString(index+1)))
								throw new SQLException("Conflicting legacy site profile", "22023");
						}
					} else try (var insert=connection.prepareStatement("INSERT INTO bms.asset_site_profile(id,owner,operational_team,substation,coordinates,maxicom_serial) VALUES(1,?,?,?,?,?)")) {
						for (var index=0;index<fields.size();index++) {
							var field=profile.get(fields.get(index));
							insert.setString(index+1,field==null || field.isJsonNull() || field.getAsString().isEmpty() ? null : field.getAsString());
						}
						insert.executeUpdate();
					}
				}
			}
		}
		try (var delete=connection.prepareStatement("DELETE FROM bms.site_setting WHERE setting_key='asset_management.site_profile.v1'")) { delete.executeUpdate(); }
	}

	static void migrate(Connection connection) throws SQLException {
		try (var sql=connection.createStatement()) {
			sql.execute("""
				CREATE TABLE IF NOT EXISTS bms.site_configuration (
					id SMALLINT PRIMARY KEY DEFAULT 1 CHECK (id=1),
					site_name VARCHAR(120) NOT NULL CHECK (btrim(site_name)<>''),
					updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),updated_by UUID REFERENCES bms.auth_user(id))
				""");
			if (columnExists(connection,"site_setting","setting_value")) {
				migrateLegacySiteProfile(connection);
				// Unknown keys and conflicting scalar values stop cutover; no JSON catch-all survives.
				sql.execute("""
					DO $$ BEGIN
						IF EXISTS(SELECT 1 FROM bms.site_setting WHERE setting_key<>'siteName'
							OR jsonb_typeof(setting_value)<>'string' OR length(setting_value#>>'{}')>120
							OR btrim(setting_value#>>'{}')='') THEN
							RAISE EXCEPTION 'Unmapped site setting blocks typed migration' USING ERRCODE='22023'; END IF;
						IF EXISTS(SELECT 1 FROM bms.site_setting legacy CROSS JOIN bms.site_configuration typed
							WHERE typed.id=1 AND typed.site_name IS DISTINCT FROM legacy.setting_value#>>'{}') THEN
							RAISE EXCEPTION 'Conflicting site name blocks typed migration' USING ERRCODE='22023'; END IF;
					END $$
					""");
				sql.execute("""
					INSERT INTO bms.site_configuration(id,site_name,updated_at,updated_by)
					SELECT 1,setting_value#>>'{}',updated_at,updated_by FROM bms.site_setting WHERE setting_key='siteName'
					ON CONFLICT(id) DO NOTHING
					""");
				sql.execute("DROP TABLE bms.site_setting");
			}
			if (columnExists(connection,"asset","metadata")) {
				sql.execute("""
					DO $$ BEGIN IF EXISTS(SELECT 1 FROM bms.asset WHERE metadata IS DISTINCT FROM '{}'::jsonb) THEN
						RAISE EXCEPTION 'Unmapped or conflicting asset metadata blocks typed migration' USING ERRCODE='22023';
					END IF; END $$
					""");
				sql.execute("ALTER TABLE bms.asset DROP COLUMN metadata");
			}
			if (columnExists(connection,"soc_estimator_checkpoint","cell_state")) {
				// Old checkpoints have no baseline-selection timestamp: their restore cannot be proven safe.
				// Cold start is deliberate; this is disposable restart state, never measurement/evidence history.
				sql.execute("DROP TABLE bms.soc_estimator_checkpoint");
			}
			sql.execute("CREATE UNIQUE INDEX IF NOT EXISTS calibration_process_event_key ON bms.calibration_process(id,calibration_event_id)");
			sql.execute("""
				CREATE TABLE IF NOT EXISTS bms.soc_estimator_checkpoint (
					string_id UUID PRIMARY KEY REFERENCES bms.bms_string(id) ON DELETE CASCADE,
					string_key VARCHAR(80) NOT NULL UNIQUE,schema_version SMALLINT NOT NULL CHECK(schema_version=2),
					cell_count INTEGER NOT NULL CHECK(cell_count>0),source_generation UUID NOT NULL,
					source_sequence BIGINT NOT NULL CHECK(source_sequence>=0),measurement_time TIMESTAMPTZ NOT NULL,
					baseline_event_id BIGINT NOT NULL REFERENCES bms.calibration_event(id),
					baseline_process_id BIGINT NOT NULL,baseline_process_attempt INTEGER NOT NULL CHECK(baseline_process_attempt>=0),
					baseline_selected_at TIMESTAMPTZ NOT NULL,updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
					FOREIGN KEY(baseline_process_id,baseline_event_id)
						REFERENCES bms.calibration_process(id,calibration_event_id))
				""");
			sql.execute("""
				CREATE TABLE IF NOT EXISTS bms.soc_estimator_cell_checkpoint (
					string_id UUID NOT NULL REFERENCES bms.soc_estimator_checkpoint(string_id) ON DELETE CASCADE,
					cell_index INTEGER NOT NULL CHECK(cell_index>0),soc_pct DOUBLE PRECISION NOT NULL CHECK(soc_pct BETWEEN 0 AND 100),
					current_measured_at TIMESTAMPTZ NOT NULL,PRIMARY KEY(string_id,cell_index))
				""");
			sql.execute("""
			 DO $$ BEGIN IF NOT EXISTS(SELECT 1 FROM pg_constraint WHERE conrelid='bms.soc_estimator_checkpoint'::regclass AND conname='soc_checkpoint_business_result_owner') THEN
			  ALTER TABLE bms.soc_estimator_checkpoint ADD CONSTRAINT soc_checkpoint_business_result_owner FOREIGN KEY(baseline_process_id,baseline_process_attempt,string_id,baseline_event_id)
			  REFERENCES bms.calibration_discharge_result(process_id,attempt_number,string_id,calibration_event_id);
			 END IF; END $$
			 """);
			sql.execute("""
			 CREATE OR REPLACE FUNCTION bms.check_soc_checkpoint_complete() RETURNS trigger LANGUAGE plpgsql AS $$
			 DECLARE owner_id UUID; expected_count INTEGER; actual_count INTEGER; max_index INTEGER; min_index INTEGER; bad_time BOOLEAN;
			 BEGIN
			  owner_id:=CASE WHEN TG_OP='DELETE' THEN OLD.string_id ELSE NEW.string_id END;
			  SELECT cell_count INTO expected_count FROM bms.soc_estimator_checkpoint WHERE string_id=owner_id;
			  IF NOT FOUND THEN RETURN NULL; END IF;
			  SELECT count(*),min(cell_index),max(cell_index),COALESCE(bool_or(cell.current_measured_at>parent.measurement_time),false)
			   INTO actual_count,min_index,max_index,bad_time FROM bms.soc_estimator_cell_checkpoint cell JOIN bms.soc_estimator_checkpoint parent ON parent.string_id=cell.string_id WHERE cell.string_id=owner_id;
			  IF actual_count<>expected_count OR min_index<>1 OR max_index<>expected_count OR bad_time THEN RAISE EXCEPTION 'incomplete SoC checkpoint cell state' USING ERRCODE='23514'; END IF;
			  IF NOT EXISTS(SELECT 1 FROM bms.soc_estimator_checkpoint checkpoint JOIN bms.calibration_active_baseline active
			   ON active.string_id=checkpoint.string_id AND active.calibration_event_id=checkpoint.baseline_event_id
			   AND active.process_id=checkpoint.baseline_process_id AND active.process_attempt_number=checkpoint.baseline_process_attempt
			   AND active.activated_at=checkpoint.baseline_selected_at WHERE checkpoint.string_id=owner_id) THEN
			   RAISE EXCEPTION 'SoC checkpoint selection is obsolete' USING ERRCODE='23514'; END IF;RETURN NULL;
			 END $$
			 """);
			for(var table:java.util.List.of("soc_estimator_checkpoint","soc_estimator_cell_checkpoint")) {
				sql.execute("DROP TRIGGER IF EXISTS "+table+"_complete ON bms."+table);
				sql.execute("CREATE CONSTRAINT TRIGGER "+table+"_complete AFTER INSERT OR UPDATE OR DELETE ON bms."+table+" DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION bms.check_soc_checkpoint_complete()");
			}

			sql.execute("""
				CREATE OR REPLACE FUNCTION bms.reset_checkpoint_for_baseline_selection() RETURNS trigger AS $$
				BEGIN
					IF TG_OP='DELETE' THEN
						PERFORM 1 FROM bms.bms_string WHERE id=OLD.string_id FOR UPDATE;
						RAISE EXCEPTION 'active baseline must be replaced using its business selection' USING ERRCODE='55000';
					END IF;
					PERFORM 1 FROM bms.bms_string WHERE id=NEW.string_id FOR UPDATE;
					NEW.activated_at := clock_timestamp();
					IF TG_OP='UPDATE' THEN
						NEW.activated_at := greatest(NEW.activated_at,OLD.activated_at+interval '1 microsecond');
					END IF;
					DELETE FROM bms.soc_estimator_checkpoint WHERE string_id=NEW.string_id;
					RETURN NEW;
				END $$ LANGUAGE plpgsql
				""");
			sql.execute("DROP TRIGGER IF EXISTS calibration_baseline_checkpoint_reset ON bms.calibration_active_baseline");
			sql.execute("""
				CREATE TRIGGER calibration_baseline_checkpoint_reset BEFORE INSERT OR UPDATE OR DELETE
				ON bms.calibration_active_baseline FOR EACH ROW EXECUTE FUNCTION bms.reset_checkpoint_for_baseline_selection()
				""");
		}
	}
}
