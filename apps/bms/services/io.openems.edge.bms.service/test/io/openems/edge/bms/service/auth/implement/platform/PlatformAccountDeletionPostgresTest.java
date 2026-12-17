package io.openems.edge.bms.service.auth.implement.platform;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.Assume;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal;
import io.openems.edge.bms.service.auth.model.PlatformRole;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;

public class PlatformAccountDeletionPostgresTest {

	@Test
	@org.junit.Test
	public void deletionRevokesSessionsPreservesAttributionAndSerializesAdminRemoval() throws Exception {
		var url = System.getenv("BMS_ACCOUNT_DELETE_TEST_POSTGRES_URL");
		Assume.assumeTrue("Disposable R3 account-deletion PostgreSQL fixture required", url != null && !url.isBlank());
		var source = new PGSimpleDataSource();
		source.setUrl(url);
		source.setUser(System.getenv("BMS_ACCOUNT_DELETE_TEST_POSTGRES_USER"));
		source.setPassword(System.getenv("BMS_ACCOUNT_DELETE_TEST_POSTGRES_PASSWORD"));
		try (var connection = source.getConnection(); var query = connection.createStatement();
				var row = query.executeQuery("SELECT current_database(), NOT EXISTS (SELECT 1 FROM bms.account)")) {
			assertTrue(row.next());
			assertTrue("Use a dedicated account-deletion database",
					row.getString(1).matches("bms_test_r3_account_delete(?:_[a-z0-9_]+)?"));
			assertTrue("Use a fresh account-deletion database", row.getBoolean(2));
		}

		var auth = new PlatformAuthenticationServiceImpl();
		var database = mock(BmsDatabase.class);
		when(database.getConnection()).thenAnswer(ignored -> source.getConnection());
		when(database.isAvailable()).thenReturn(true);
		var field = PlatformAuthenticationServiceImpl.class.getDeclaredField("database");
		field.setAccessible(true);
		field.set(auth, database);
		var config = mock(Config.class);
		var password = UUID.randomUUID().toString();
		when(config.bootstrapAdminPassword()).thenReturn(password);
		when(config.bootstrapAdminUsername()).thenReturn("admin-first");
		when(config.bootstrapAdminName()).thenReturn("First Admin");
		auth.activate(config);
		var first = auth.authenticate("admin-first", password.toCharArray()).orElseThrow();
		var viewer = auth.createAccount(first.principal(), "reader", "Test Reader", password.toCharArray(),
				Set.of(PlatformRole.BMS_VIEWER));
		var viewerLogin = auth.authenticate(viewer.username(), password.toCharArray()).orElseThrow();
		assertThrows(SecurityException.class, () -> auth.deleteAccount(viewerLogin.principal(), first.principal().id()));
		assertThrows(IllegalArgumentException.class, () -> auth.deleteAccount(first.principal(), first.principal().id()));
		assertTrue(auth.authenticateToken(first.token()).isPresent());

		auth.deleteAccount(first.principal(), viewer.id());
		assertFalse(auth.authenticateToken(viewerLogin.token()).isPresent());
		assertFalse(auth.authenticate(viewer.username(), password.toCharArray()).isPresent());
		assertFalse(auth.listAccounts(first.principal()).stream().anyMatch(account -> account.id().equals(viewer.id())));
		assertThrows(IllegalArgumentException.class,
				() -> auth.updateAccount(first.principal(), viewer.id(), true, viewer.roles()));
		try (var connection = source.getConnection(); var query = connection.prepareStatement("""
				SELECT account.display_name, account.enabled, account.deleted_at IS NOT NULL,
				    deletion.account_revoked_session_count,
				    EXISTS(SELECT 1 FROM bms.audit_action history
				        WHERE history.actor_account_id=account.id AND history.command_code='LOGIN_SUCCEEDED')
				FROM bms.account account
				JOIN bms.audit_action deletion ON deletion.account_target_account_id=account.id
				WHERE account.id=? AND deletion.command_code='ACCOUNT_DELETED'
				""")) {
			query.setObject(1, viewer.id());
			try (var row = query.executeQuery()) {
				assertTrue(row.next());
				assertEquals(viewer.name(), row.getString(1));
				assertFalse(row.getBoolean(2));
				assertTrue(row.getBoolean(3));
				assertEquals(1, row.getInt(4));
				assertTrue(row.getBoolean(5));
				assertFalse(row.next());
			}
		}

		var second = auth.createAccount(first.principal(), "admin-second", "Second Admin", password.toCharArray(),
				Set.of(PlatformRole.PLATFORM_ADMIN));
		var secondLogin = auth.authenticate(second.username(), password.toCharArray()).orElseThrow();
		var start = new CountDownLatch(1);
		var executor = Executors.newFixedThreadPool(2);
		try {
			var deleteFirst = executor.submit(() -> attemptDelete(auth, secondLogin.principal(), first.principal().id(), start));
			var deleteSecond = executor.submit(() -> attemptDelete(auth, first.principal(), second.id(), start));
			start.countDown();
			assertTrue(deleteFirst.get(10, TimeUnit.SECONDS) ^ deleteSecond.get(10, TimeUnit.SECONDS));
			assertTrue(auth.authenticateToken(first.token()).isPresent()
					^ auth.authenticateToken(secondLogin.token()).isPresent());
		} finally {
			executor.shutdownNow();
		}
	}

	private static boolean attemptDelete(PlatformAuthenticationServiceImpl auth, AuthenticatedPrincipal actor,
			UUID id, CountDownLatch start) throws Exception {
		if (!start.await(10, TimeUnit.SECONDS)) {
			throw new IllegalStateException("Concurrent deletion did not start");
		}
		try {
			auth.deleteAccount(actor, id);
			return true;
		} catch (SecurityException error) {
			assertEquals("Administrator permission is required", error.getMessage());
			return false;
		}
	}
}
