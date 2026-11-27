package io.openems.edge.bms.service.persistence.implement;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Locale;

/** Seeds the device identity on the running appliance, never on the build host. */
final class DeviceSerialDefaults {

	private static final Path ETH1_ADDRESS = Path.of("/sys/class/net/eth1/address");

	private DeviceSerialDefaults() {
	}

	static void initialize(BmsDatabase database) throws SQLException {
		initialize(database, ETH1_ADDRESS);
	}

	static void initialize(BmsDatabase database, Path address) throws SQLException {
		var serial = read(address);
		if (serial == null) return;
		try (var connection = database.getConnection()) {
			seed(connection, database.usesR3Schema(), serial);
		}
	}

	static String read(Path address) {
		try {
			return fromMac(Files.readString(address));
		} catch (IOException | SecurityException e) {
			return null;
		}
	}

	static String fromMac(String address) {
		if (address == null) return null;
		var mac = address.trim();
		if (!mac.matches("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")) return null;
		if ((Integer.parseInt(mac.substring(0, 2), 16) & 1) != 0
				|| "00:00:00:00:00:00".equals(mac)) return null;
		return "MB" + mac.replace(":", "").toUpperCase(Locale.ROOT);
	}

	static void seed(Connection connection, boolean r3, String serial) throws SQLException {
		// PostgreSQL rechecks the predicate after a concurrent row update. A saved
		// serial always wins, and repeated starts leave both value and epoch intact.
		var sql = r3 ? """
				UPDATE bms.site SET maxicom_serial=?,row_epoch=row_epoch+1
				WHERE id=1 AND (maxicom_serial IS NULL OR btrim(maxicom_serial)='')
				""" : """
				INSERT INTO bms.asset_site_profile(id,maxicom_serial) VALUES(1,?)
				ON CONFLICT(id) DO UPDATE SET maxicom_serial=EXCLUDED.maxicom_serial,updated_at=now()
				WHERE asset_site_profile.maxicom_serial IS NULL OR btrim(asset_site_profile.maxicom_serial)=''
				""";
		try (var statement = connection.prepareStatement(sql)) {
			statement.setString(1, serial);
			statement.executeUpdate();
		}
	}
}
