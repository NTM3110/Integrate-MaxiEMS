package io.openems.edge.bms.service.persistence.implement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.nio.file.Files;
import java.sql.Connection;
import java.sql.SQLException;

import org.junit.Test;

public class DeviceSerialDefaultsTest {
	@Test
	public void formatsSixByteUnicastMac() {
		assertEquals("MB00E09A443BC2", DeviceSerialDefaults.fromMac("00:e0:9a:44:3b:c2\n"));
		assertEquals("MB00E09A443BC2", DeviceSerialDefaults.fromMac("00:E0:9A:44:3B:C2"));
		assertEquals("MB02E09A443BC2", DeviceSerialDefaults.fromMac("02:e0:9a:44:3b:c2"));
	}

	@Test
	public void rejectsInvalidOrNonUnicastAddresses() {
		assertNull(DeviceSerialDefaults.fromMac(null));
		for (var mac : new String[] { "", "00:00:00:00:00:00", "ff:ff:ff:ff:ff:ff",
				"01:e0:9a:44:3b:c2", "00:e0:9a:44:3b", "00:e0:9a:44:3b:c2:01",
				"00-e0-9a-44-3b-c2", "00:e0:9a:44:3b:zz" }) {
			assertNull(mac, DeviceSerialDefaults.fromMac(mac));
		}
	}

	@Test
	public void readsAddressEvenWithoutCarrierAndHandlesUnavailableFile() throws Exception {
		var directory = Files.createTempDirectory("eth1-serial-");
		try {
			var address = directory.resolve("address");
			Files.writeString(directory.resolve("operstate"), "down\n");
			Files.writeString(directory.resolve("carrier"), "0\n");
			assertNull(DeviceSerialDefaults.read(address));
			DeviceSerialDefaults.initialize(unexpectedDatabase(), address);
			Files.writeString(address, "00:e0:9a:44:3b:c2\n");
			assertEquals("MB00E09A443BC2", DeviceSerialDefaults.read(address));
			Files.writeString(address, "invalid");
			DeviceSerialDefaults.initialize(unexpectedDatabase(), address);
			assertNull(DeviceSerialDefaults.read(address));
			assertNull(DeviceSerialDefaults.read(directory));
		} finally {
			try (var paths = Files.list(directory)) {
				for (var path : paths.toList()) Files.delete(path);
			}
			Files.delete(directory);
		}
	}

	private static BmsDatabase unexpectedDatabase() {
		return new BmsDatabase() {
			@Override
			public Connection getConnection() throws SQLException {
				throw new AssertionError("Unavailable eth1 must not write a default");
			}
			@Override
			public boolean isAvailable() { return true; }
			@Override
			public boolean usesR3Schema() { return true; }
		};
	}
}
