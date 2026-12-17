package io.openems.edge.bms.service.auth.implement.platform;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Set;
import java.util.UUID;

import org.apache.felix.webconsole.servlet.User;
import org.junit.Assume;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;

import io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal;
import io.openems.edge.bms.service.auth.model.PlatformRole;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

public class AdministratorRecoveryPostgresTest {

	@Test
	@org.junit.jupiter.api.Test
	public void rejectsBlankPasswordsBeforeAccessingAccountStorage() throws Exception {
		var database = mock(BmsDatabase.class);
		when(database.isAvailable()).thenReturn(true);
		when(database.usesR3Schema()).thenReturn(true);
		var auth = authentication(database);
		var admin = new AuthenticatedPrincipal(UUID.randomUUID(), "fixture-admin", "Fixture Administrator",
				Set.of(PlatformRole.PLATFORM_ADMIN));

		for (var blank : new String[] { "", " \t\u00a0" }) {
			assertThrows(IllegalArgumentException.class, () -> auth.createAccount(admin, "viewer", "Viewer",
					blank.toCharArray(), Set.of(PlatformRole.BMS_VIEWER)));
			assertFalse(auth.changePassword(admin, "old".toCharArray(), blank.toCharArray()));
			assertThrows(IllegalArgumentException.class,
					() -> auth.recoverAdministrator("console-admin", admin.username(), blank.toCharArray()));
		}
		verify(database, never()).getConnection();
	}

	@Test
	public void localConsoleAdministratorRequiresTargetToRotateTemporaryPassword() throws Exception {
		var source = disposableR3Database();
		var auth = authentication(source);
		var console = new AdministratorRecoveryServlet(auth);
		var original = UUID.randomUUID().toString();
		var recovered = "r" + UUID.randomUUID().toString().substring(0, 7);
		var operator = "v" + UUID.randomUUID().toString().substring(0, 7);
		var config = mock(Config.class);
		when(config.bootstrapAdminPassword()).thenReturn(original);
		when(config.bootstrapAdminUsername()).thenReturn("r3-test-admin");
		when(config.bootstrapAdminName()).thenReturn("R3 Administrator");
		auth.activate(config);
		var admin = auth.authenticate("r3-test-admin", original.toCharArray()).orElseThrow();
		auth.createAccount(admin.principal(), "r3-test-viewer", "R3 Viewer", operator.toCharArray(),
				Set.of(PlatformRole.BMS_VIEWER));
		var viewer = auth.authenticate("r3-test-viewer", operator.toCharArray()).orElseThrow();

		submit(console, "192.0.2.1", "http://localhost:8080", true, "r3-test-admin", recovered, 403);
		submit(console, "127.0.0.1", "http://localhost:8080", false, "r3-test-admin", recovered, 403);
		submit(console, "127.0.0.1", "https://example.invalid", true, "r3-test-admin", recovered, 403);
		submit(console, "127.0.0.1", "http://localhost:8080", true, "r3-test-viewer", recovered, 400);
		assertTrue(auth.authenticateToken(admin.token()).isPresent());
		submit(console, "127.0.0.1", "http://localhost:8080", true, "r3-test-admin", recovered, 200);
		assertTrue(auth.authenticateToken(admin.token()).isEmpty());
		assertTrue(auth.authenticateToken(viewer.token()).isPresent());
		assertTrue(auth.authenticate("r3-test-admin", original.toCharArray()).isEmpty());
		var newLogin = auth.authenticate("r3-test-admin", recovered.toCharArray()).orElseThrow();
		assertEquals(admin.principal().id(), newLogin.principal().id());
		assertTrue(newLogin.principal().passwordChangeRequired());
		assertTrue(newLogin.principal().roles().isEmpty());
		assertTrue(auth.authenticateToken(newLogin.token()).isEmpty());
		var restarted = authentication(source);
		assertEquals(newLogin.principal(), restarted.authenticatePasswordChangeToken(newLogin.token()).orElseThrow());
		var secondLogin = restarted.authenticate("r3-test-admin", recovered.toCharArray()).orElseThrow();
		assertTrue(secondLogin.principal().passwordChangeRequired());
		assertTrue(restarted.authenticateToken(secondLogin.token()).isEmpty());

		try (var connection = source.getConnection(); var query = connection.prepareStatement("""
				SELECT actor_kind,actor_name_at_action,actor_account_id,account_target_account_id,
				    account_credential_epoch_before,account_credential_epoch_after,account_revoked_session_count
				FROM bms.audit_action WHERE command_code='ADMINISTRATOR_RECOVERED' AND outcome='SUCCESS'
				"""); var audit = query.executeQuery()) {
			assertTrue(audit.next());
			assertEquals("SYSTEM", audit.getString(1));
			assertEquals("fixture-console-admin", audit.getString(2));
			assertNull(audit.getObject(3));
			assertEquals(admin.principal().id(), audit.getObject(4, UUID.class));
			assertEquals(1, audit.getLong(5));
			assertEquals(2, audit.getLong(6));
			assertEquals(1, audit.getInt(7));
			assertFalse(audit.next());
		}

		var rotated = "n" + UUID.randomUUID().toString().substring(0, 7);
		assertFalse(auth.changePassword(newLogin.principal(), original.toCharArray(), rotated.toCharArray()));
		assertFalse(auth.changePassword(newLogin.principal(), recovered.toCharArray(), recovered.toCharArray()));
		assertTrue(auth.authenticatePasswordChangeToken(newLogin.token()).orElseThrow().passwordChangeRequired());
		assertTrue(auth.changePassword(newLogin.principal(), recovered.toCharArray(), rotated.toCharArray()));
		assertTrue(auth.authenticatePasswordChangeToken(newLogin.token()).isEmpty());
		assertTrue(auth.authenticatePasswordChangeToken(secondLogin.token()).isEmpty());
		assertTrue(auth.authenticateToken(viewer.token()).isPresent());
		assertTrue(auth.authenticate("r3-test-admin", recovered.toCharArray()).isEmpty());
		var finalLogin = auth.authenticate("r3-test-admin", rotated.toCharArray()).orElseThrow();
		assertEquals(admin.principal(), finalLogin.principal());
		assertEquals(admin.principal(), auth.authenticateToken(finalLogin.token()).orElseThrow());
	}

	private static void submit(AdministratorRecoveryServlet console, String peer, String origin,
			boolean authorized, String username, String password, int status) throws Exception {
		var request = mock(HttpServletRequest.class);
		var response = mock(HttpServletResponse.class);
		var body = new StringWriter();
		var user = mock(User.class);
		when(request.getAttribute(User.USER_ATTRIBUTE)).thenReturn(user);
		when(user.authorize("bms-admin-recovery")).thenReturn(authorized);
		when(request.getRemoteUser()).thenReturn("fixture-console-admin");
		when(request.getRemoteAddr()).thenReturn(peer);
		when(request.getServerName()).thenReturn("localhost");
		when(request.getScheme()).thenReturn("http");
		when(request.getServerPort()).thenReturn(8080);
		when(request.getMethod()).thenReturn("POST");
		when(request.getHeader("Origin")).thenReturn(origin);
		when(request.getParameter("username")).thenReturn(username);
		when(request.getParameter("password")).thenReturn(password);
		when(request.getParameter("confirmation")).thenReturn(password);
		when(response.getWriter()).thenReturn(new PrintWriter(body));
		console.service((ServletRequest) request, response);
		verify(response).setStatus(status);
		assertFalse(body.toString().contains(password));
	}

	private static PGSimpleDataSource disposableR3Database() throws SQLException {
		var url = System.getenv("BMS_RECOVERY_TEST_POSTGRES_URL");
		Assume.assumeTrue("Fresh R3 PostgreSQL fixture required", url != null && !url.isBlank());
		var source = new PGSimpleDataSource();
		source.setUrl(url);
		source.setUser(System.getenv("BMS_RECOVERY_TEST_POSTGRES_USER"));
		source.setPassword(System.getenv("BMS_RECOVERY_TEST_POSTGRES_PASSWORD"));
		try (var connection = source.getConnection(); var query = connection.createStatement();
				var rows = query.executeQuery("SELECT current_database(), NOT EXISTS (SELECT 1 FROM bms.account)")) {
			assertTrue(rows.next());
			assertEquals("bms_test_r3_recovery", rows.getString(1));
			assertTrue("Use a fresh R3 database", rows.getBoolean(2));
		}
		return source;
	}

	private static PlatformAuthenticationServiceImpl authentication(PGSimpleDataSource source) throws Exception {
		return authentication(new BmsDatabase() {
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
		});
	}

	private static PlatformAuthenticationServiceImpl authentication(BmsDatabase database) throws Exception {
		var auth = new PlatformAuthenticationServiceImpl();
		var reference = PlatformAuthenticationServiceImpl.class.getDeclaredField("database");
		reference.setAccessible(true);
		reference.set(auth, database);
		return auth;
	}
}
