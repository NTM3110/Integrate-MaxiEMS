package io.openems.edge.bms.service.persistence.implement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.Assume;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;

import io.openems.edge.bms.service.assets.implement.PostgresAssetManagementService;

/** Requires a disposable database with the complete R3 migrations. */
public class DeviceSerialDefaultsPostgresTest {
	@Test
	public void persistsDefaultOnceAndPreservesConcurrentManualSave() throws Exception {
		var url = System.getenv("BMS_SERIAL_TEST_POSTGRES_URL");
		Assume.assumeTrue("Disposable serial fixture required", url != null && !url.isBlank());
		var source = new PGSimpleDataSource();
		source.setUrl(url);
		source.setUser(System.getenv("BMS_SERIAL_TEST_POSTGRES_USER"));
		source.setPassword(System.getenv("BMS_SERIAL_TEST_POSTGRES_PASSWORD"));
		try (var connection = source.getConnection(); var query = connection.createStatement();
				var rows = query.executeQuery("SELECT current_database()")) {
			assertTrue(rows.next());
			assertEquals("bms_test_device_serial", rows.getString(1));
			SchemaContractGuard.requireR3(connection);
		}
		try (var connection = source.getConnection(); var statement = connection.createStatement()) {
			statement.executeUpdate("UPDATE bms.site SET maxicom_serial=NULL WHERE id=1");
			var epoch = epoch(connection);
			DeviceSerialDefaults.seed(connection, true, "MB00E09A443BC2");
			assertEquals("MB00E09A443BC2", serial(connection));
			assertEquals(epoch + 1, epoch(connection));
			DeviceSerialDefaults.seed(connection, true, "MB00E09A443BC3");
			assertEquals("MB00E09A443BC2", serial(connection));
			assertEquals(epoch + 1, epoch(connection));
			statement.executeUpdate("UPDATE bms.site SET maxicom_serial='  ' WHERE id=1");
			DeviceSerialDefaults.seed(connection, true, "MB00E09A443BC2");
			assertEquals("MB00E09A443BC2", serial(connection));
		}
		var assets = new PostgresAssetManagementService();
		var reference = PostgresAssetManagementService.class.getDeclaredField("database");
		reference.setAccessible(true);
		reference.set(assets, new BmsDatabase() {
			@Override
			public Connection getConnection() throws SQLException { return source.getConnection(); }
			@Override
			public boolean isAvailable() { return true; }
			@Override
			public boolean usesR3Schema() { return true; }
		});
		assertEquals("MB00E09A443BC2", assets.getSite().getAsJsonObject("profile").get("maxicomSerial").getAsString());
		try (var connection = source.getConnection(); var statement = connection.createStatement()) {
			statement.executeUpdate("UPDATE bms.site SET maxicom_serial=NULL WHERE id=1");
		}
		var backendPid = new CompletableFuture<Integer>();
		var executor = Executors.newSingleThreadExecutor();
		try (var manual = source.getConnection(); var statement = manual.createStatement()) {
			manual.setAutoCommit(false);
			statement.executeUpdate("UPDATE bms.site SET maxicom_serial='CUSTOM-DEVICE' WHERE id=1");
			var waitingSeed = executor.submit(() -> {
				try (var connection = source.getConnection(); var query = connection.createStatement();
						var row = query.executeQuery("SELECT pg_backend_pid()")) {
					row.next();
					backendPid.complete(row.getInt(1));
					DeviceSerialDefaults.seed(connection, true, "MB00E09A443BC2");
				}
				return null;
			});
			var pid = backendPid.get(5, TimeUnit.SECONDS);
			var blocked = false;
			var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
			try (var observer = source.getConnection();
					var query = observer.prepareStatement("SELECT cardinality(pg_blocking_pids(?))>0")) {
				query.setInt(1, pid);
				while (System.nanoTime() < deadline) {
					try (var row = query.executeQuery()) {
						row.next();
						if (row.getBoolean(1)) { blocked = true; break; }
					}
					Thread.sleep(10);
				}
			}
			assertTrue("Default initializer must wait for the concurrent manual save", blocked);
			manual.commit();
			waitingSeed.get(5, TimeUnit.SECONDS);
			assertEquals("CUSTOM-DEVICE", serial(manual));
			DeviceSerialDefaults.seed(manual, true, "MB00E09A443BC2");
			assertEquals("CUSTOM-DEVICE", serial(manual));
			manual.commit();
		} finally {
			executor.shutdownNow();
		}
		assertEquals("CUSTOM-DEVICE", assets.getSite().getAsJsonObject("profile").get("maxicomSerial").getAsString());
		// Exercise compatibility storage inside a rolled-back fixture transaction.
		try (var connection = source.getConnection(); var statement = connection.createStatement()) {
			connection.setAutoCommit(false);
			statement.execute("CREATE TABLE bms.asset_site_profile(id smallint PRIMARY KEY,"
					+ "maxicom_serial text,updated_at timestamptz DEFAULT now())");
			DeviceSerialDefaults.seed(connection, false, "MB00E09A443BC2");
			DeviceSerialDefaults.seed(connection, false, "MB00E09A443BC3");
			try (var row = statement.executeQuery("SELECT maxicom_serial FROM bms.asset_site_profile WHERE id=1")) {
				assertTrue(row.next());
				assertEquals("MB00E09A443BC2", row.getString(1));
			}
			statement.executeUpdate("UPDATE bms.asset_site_profile SET maxicom_serial='CUSTOM-LEGACY'");
			DeviceSerialDefaults.seed(connection, false, "MB00E09A443BC2");
			try (var row = statement.executeQuery("SELECT maxicom_serial FROM bms.asset_site_profile WHERE id=1")) {
				assertTrue(row.next());
				assertEquals("CUSTOM-LEGACY", row.getString(1));
			}
			statement.executeUpdate("UPDATE bms.asset_site_profile SET maxicom_serial=' '");
			DeviceSerialDefaults.seed(connection, false, "MB00E09A443BC2");
			try (var row = statement.executeQuery("SELECT maxicom_serial FROM bms.asset_site_profile WHERE id=1")) {
				assertTrue(row.next());
				assertEquals("MB00E09A443BC2", row.getString(1));
			}
			connection.rollback();
			SchemaContractGuard.requireR3(connection);
		}
	}

	private static String serial(Connection connection) throws SQLException {
		try (var query = connection.createStatement();
				var row = query.executeQuery("SELECT maxicom_serial FROM bms.site WHERE id=1")) {
			assertTrue(row.next());
			return row.getString(1);
		}
	}

	private static long epoch(Connection connection) throws SQLException {
		try (var query = connection.createStatement();
				var row = query.executeQuery("SELECT row_epoch FROM bms.site WHERE id=1")) {
			assertTrue(row.next());
			return row.getLong(1);
		}
	}
}
