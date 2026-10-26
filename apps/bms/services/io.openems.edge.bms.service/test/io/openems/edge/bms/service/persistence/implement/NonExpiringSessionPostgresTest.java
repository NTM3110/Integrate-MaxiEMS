package io.openems.edge.bms.service.persistence.implement;

import static org.junit.Assert.*;

import java.sql.Connection;
import java.sql.SQLException;
import org.junit.Assume;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;
import io.openems.edge.bms.service.auth.implement.platform.PlatformAuthenticationServiceImpl;

/** Only runs in a new explicitly named disposable database. Never drops a schema. */
public class NonExpiringSessionPostgresTest {
	@Test
	public void sessionsIgnoreTimeButKeepRevocationAndAccountChecks() throws Exception {
		var url = System.getenv("BMS_SESSION_TEST_POSTGRES_URL");
		Assume.assumeTrue(url != null && !url.isBlank());
		var source = new PGSimpleDataSource();
		source.setUrl(url);
		source.setUser(System.getenv("BMS_SESSION_TEST_POSTGRES_USER"));
		try (var c = source.getConnection(); var s = c.createStatement(); var r = s.executeQuery("SELECT current_database()")) {
			r.next();
			assertTrue("Requires isolated session_test_ database", r.getString(1).startsWith("session_test_"));
		}
		BmsSchema.migrate(source);
		var service = new PlatformAuthenticationServiceImpl();
		var field = PlatformAuthenticationServiceImpl.class.getDeclaredField("database");
		field.setAccessible(true);
		field.set(service, new BmsDatabase() {
			@Override public Connection getConnection() throws SQLException { return source.getConnection(); }
			@Override public boolean isAvailable() { return true; }
		});
		var bootstrap = PlatformAuthenticationServiceImpl.class.getDeclaredMethod("bootstrapAdministrator", String.class, String.class, char[].class);
		bootstrap.setAccessible(true);
		assertEquals(true, bootstrap.invoke(service, "admin", "Administrator", "test-password-only".toCharArray()));
		var login = service.authenticate("admin", "test-password-only".toCharArray()).orElseThrow();
		assertNull(login.expiresAt());
		assertTrue(service.authenticateToken(login.token()).isPresent());
		// An upgrade accepts a token whose old eight-hour deadline already passed.
		try (var c = source.getConnection(); var s = c.createStatement()) {
			s.executeUpdate("UPDATE bms.auth_session SET expires_at = now() - interval '10 days'");
		}
		assertTrue(service.authenticateToken(login.token()).isPresent());
		assertTrue(service.authenticateToken("unknown-token").isEmpty());
		try (var c = source.getConnection(); var s = c.createStatement()) {
			s.executeUpdate("UPDATE bms.auth_user SET enabled = FALSE");
		}
		assertTrue(service.authenticateToken(login.token()).isEmpty());
		try (var c = source.getConnection(); var s = c.createStatement()) {
			s.executeUpdate("UPDATE bms.auth_user SET enabled = TRUE");
		}
		assertTrue(service.logout(login.token()));
		assertTrue(service.authenticateToken(login.token()).isEmpty());
		var replacement = service.authenticate("admin", "test-password-only".toCharArray()).orElseThrow();
		assertTrue(service.authenticateToken(replacement.token()).isPresent());
		assertTrue(service.changePassword(replacement.principal(), "test-password-only".toCharArray(), "replacement-test-password".toCharArray()));
		assertTrue(service.authenticateToken(replacement.token()).isEmpty());
		assertTrue(service.authenticate("admin", "replacement-test-password".toCharArray()).isPresent());
	}
}
