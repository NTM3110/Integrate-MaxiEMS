package io.openems.edge.bms.service.discharge.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;

/** Freezes typed legacy history without rewriting it as new Calibration Event data. */
public final class LegacyDischargeArchiveMigration {

	private static final String[] TABLES = {
			"discharge_calibration_config", "discharge_event", "discharge_sample", "soc_voltage_curve" };

	private LegacyDischargeArchiveMigration() {
	}

	/** Installs archive guards inside the caller's schema migration transaction. */
	public static void migrate(Connection connection) throws SQLException {
		if (connection.getAutoCommit()) {
			throw new SQLException("Legacy discharge archive migration requires a transaction", "25001");
		}
		try (var statement = connection.createStatement()) {
			statement.execute("""
					CREATE OR REPLACE FUNCTION bms.reject_legacy_discharge_write() RETURNS trigger
					LANGUAGE plpgsql AS $$
					BEGIN
						RAISE EXCEPTION USING ERRCODE='55000',
							MESSAGE='LEGACY_DISCHARGE_READ_ONLY: legacy discharge history is read-only; use bms.calibration.* for new work';
					END
					$$
					""");
			for (var table : TABLES) {
				statement.execute("DROP TRIGGER IF EXISTS legacy_discharge_archive_write ON bms." + table);
				statement.execute("CREATE TRIGGER legacy_discharge_archive_write BEFORE INSERT OR UPDATE OR DELETE ON bms."
						+ table + " FOR EACH ROW EXECUTE FUNCTION bms.reject_legacy_discharge_write()");
				statement.execute("DROP TRIGGER IF EXISTS legacy_discharge_archive_truncate ON bms." + table);
				statement.execute("CREATE TRIGGER legacy_discharge_archive_truncate BEFORE TRUNCATE ON bms."
						+ table + " FOR EACH STATEMENT EXECUTE FUNCTION bms.reject_legacy_discharge_write()");
			}
		}
	}
}
