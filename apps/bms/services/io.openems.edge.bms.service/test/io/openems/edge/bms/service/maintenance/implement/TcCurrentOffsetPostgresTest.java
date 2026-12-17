package io.openems.edge.bms.service.maintenance.implement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;

import org.junit.Assume;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import io.openems.edge.bms.service.persistence.implement.BmsDatabase;

public class TcCurrentOffsetPostgresTest {

	// The module's Gradle runner still discovers tests through JUnit 4.
	@Test
	@org.junit.Test
	public void restoresSignedOffsetsFromDatabaseAfterRestart() throws SQLException {
		var url = System.getenv("BMS_R3_TEST_POSTGRES_URL");
		Assume.assumeTrue("Disposable R3 PostgreSQL fixture required", url != null && !url.isBlank());
		var source = new PGSimpleDataSource();
		source.setUrl(url);
		source.setUser(System.getenv("BMS_R3_TEST_POSTGRES_USER"));
		source.setPassword(System.getenv("BMS_R3_TEST_POSTGRES_PASSWORD"));
		try (var connection = source.getConnection();
				var query = connection.createStatement();
				var rows = query.executeQuery("SELECT current_database(), installed_schema_version FROM bms.site WHERE id = 1")) {
			assertTrue(rows.next());
			assertEquals("bms_test_r3_verification", rows.getString(1));
			assertEquals(17, rows.getInt(2));
		}
		var database = new BmsDatabase() {
			@Override
			public Connection getConnection() throws SQLException {
				return source.getConnection();
			}

			@Override
			public boolean isAvailable() {
				return true;
			}

			@Override
			public boolean usesR3Schema() {
				return true;
			}
		};
		var service = new PostgresTcCurrentOffsetService(database);
		var previousPort1 = service.offsetRaw("modbus0");
		var previousPort2 = service.offsetRaw("modbus1");
		var previousPort3 = service.offsetRaw("modbus2");
		try {
			assertEquals(-32767, service.saveOffsetRaw("modbus0", -32767));
			assertEquals(33, service.saveOffsetRaw("modbus2", 33));
			assertEquals(33, service.saveOffsetRaw("modbus2", 33));
			var restarted = new PostgresTcCurrentOffsetService(database);
			assertEquals(-32767, restarted.offsetRaw("modbus0"));
			assertEquals(33, restarted.offsetRaw("modbus2"));
			assertEquals(0, restarted.saveOffsetRaw("modbus0", 0));
			assertEquals(0, new PostgresTcCurrentOffsetService(database).offsetRaw("modbus0"));
			try (var connection = source.getConnection(); var sql = connection.createStatement()) {
				var error = assertThrows(SQLException.class,
						() -> sql.executeUpdate("UPDATE bms.site SET tc_current_offset_modbus0 = -32768 WHERE id = 1"));
				assertEquals("23514", error.getSQLState());
			}
			restarted.saveOffsetRaw("modbus0", 15);
			restarted.saveOffsetRaw("modbus1", -25);
			restarted.resetAllOffsets();
			var reloaded = new PostgresTcCurrentOffsetService(database);
			assertEquals(0, reloaded.offsetRaw("modbus0"));
			assertEquals(0, reloaded.offsetRaw("modbus1"));
			assertEquals(0, reloaded.offsetRaw("modbus2"));
		} finally {
			service.saveOffsetRaw("modbus0", previousPort1);
			service.saveOffsetRaw("modbus1", previousPort2);
			service.saveOffsetRaw("modbus2", previousPort3);
		}
	}
}
