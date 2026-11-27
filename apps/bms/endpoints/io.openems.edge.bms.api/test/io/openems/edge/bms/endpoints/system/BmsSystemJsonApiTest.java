package io.openems.edge.bms.endpoints.system;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.*;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.Test;
import com.google.gson.JsonObject;
import io.openems.common.exceptions.OpenemsException;
import io.openems.edge.bms.service.auth.contracts.PlatformAuthenticationService;
import io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal;
import io.openems.edge.bms.service.auth.model.PlatformRole;
import io.openems.edge.bms.service.system.contracts.BmsSystemService;

public class BmsSystemJsonApiTest {
	@Test
	public void rebootAuditPrecedesSystemCommandAndOmitsCredentials() throws Exception {
		var api = new BmsSystemJsonApi();
		var auth = mock(PlatformAuthenticationService.class);
		var system = mock(BmsSystemService.class);
		inject(api, "authentication", auth);
		inject(api, "system", system);
		var principal = principal(PlatformRole.PLATFORM_ADMIN);
		var params = new JsonObject();
		params.addProperty("token", "session-secret");
		var output = new ByteArrayOutputStream();
		var expectedMarker = "MAXIEMS_REBOOT_REQUEST method=bms.tools.system.reboot actorId=" + principal.id();
		doAnswer(invocation -> {
			assertEquals(expectedMarker, output.toString(StandardCharsets.UTF_8).strip());
			return null;
		}).when(system).reboot();

		var originalOut = System.out;
		try (var capture = new PrintStream(output, true, StandardCharsets.UTF_8)) {
			System.setOut(capture);
			assertThrows(SecurityException.class, () -> api.reboot(params));
			assertEquals("", output.toString(StandardCharsets.UTF_8));
			when(auth.authenticateToken("session-secret")).thenReturn(Optional.of(principal));
			assertTrue(api.reboot(params).get("accepted").getAsBoolean());
			verify(system).reboot();
		} finally {
			System.setOut(originalOut);
		}
	}

	@Test
	public void restartRequiresCurrentAdministratorAndNeverRunsForOtherCallers() throws Exception {
		var api = new BmsSystemJsonApi();
		var auth = mock(PlatformAuthenticationService.class);
		var system = mock(BmsSystemService.class);
		inject(api, "authentication", auth); inject(api, "system", system);
		var params = new JsonObject();
		assertThrows(SecurityException.class, () -> api.restartKiosk(params));
		params.addProperty("token", "current");
		when(auth.authenticateToken("current")).thenReturn(Optional.empty());
		assertThrows(SecurityException.class, () -> api.restartKiosk(params));
		for (var role : new PlatformRole[] {PlatformRole.BMS_VIEWER, PlatformRole.BMS_OPERATOR, PlatformRole.MAINTENANCE}) {
			when(auth.authenticateToken("current")).thenReturn(Optional.of(principal(role)));
			assertThrows(SecurityException.class, () -> api.restartKiosk(params));
		}
		verifyZeroInteractions(system);
		when(auth.authenticateToken("current")).thenReturn(Optional.of(principal(PlatformRole.PLATFORM_ADMIN)));
		assertTrue(api.restartKiosk(params).get("accepted").getAsBoolean());
		verify(system).restartKiosk(); verify(system, never()).reboot();
	}

	@Test
	public void helperFailureIsNotAcknowledgedAsSuccess() throws Exception {
		var api = new BmsSystemJsonApi();
		var auth = mock(PlatformAuthenticationService.class);
		var system = mock(BmsSystemService.class);
		inject(api, "authentication", auth); inject(api, "system", system);
		when(auth.authenticateToken("current")).thenReturn(Optional.of(principal(PlatformRole.PLATFORM_ADMIN)));
		doThrow(new OpenemsException("Kiosk service is unavailable")).when(system).restartKiosk();
		var params = new JsonObject(); params.addProperty("token", "current");
		assertThrows(OpenemsException.class, () -> api.restartKiosk(params));
	}

	private static AuthenticatedPrincipal principal(PlatformRole role) {
		return new AuthenticatedPrincipal(UUID.randomUUID(), "test", "Test", Set.of(role));
	}
	private static void inject(Object object, String fieldName, Object value) throws Exception {
		var field = object.getClass().getDeclaredField(fieldName); field.setAccessible(true); field.set(object, value);
	}
}
