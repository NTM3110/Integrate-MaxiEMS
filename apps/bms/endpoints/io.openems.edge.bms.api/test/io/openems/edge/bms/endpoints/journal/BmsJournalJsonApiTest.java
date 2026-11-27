package io.openems.edge.bms.endpoints.journal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.Test;

import com.google.gson.JsonObject;

import io.openems.edge.bms.service.auth.contracts.PlatformAuthenticationService;
import io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal;
import io.openems.edge.bms.service.auth.model.PlatformRole;
import io.openems.edge.bms.service.journal.model.BmsJournalLimits;

public class BmsJournalJsonApiTest {
	@Test
	public void statusNeedsSessionAndConfigureNeedsAdmin() throws Exception {
		var api = new BmsJournalJsonApi();
		var auth = mock(PlatformAuthenticationService.class);
		var field = BmsJournalJsonApi.class.getDeclaredField("authentication");
		field.setAccessible(true);
		field.set(api, auth);
		var params = new JsonObject();
		assertThrows(SecurityException.class, () -> api.authorize(params, false));
		params.addProperty("token", "token");
		when(auth.authenticateToken("token")).thenReturn(Optional.of(new AuthenticatedPrincipal(
				UUID.randomUUID(), "viewer", "Viewer", Set.of(PlatformRole.BMS_VIEWER))));
		api.authorize(params, false);
		assertThrows(SecurityException.class, () -> api.authorize(params, true));
		when(auth.authenticateToken("token")).thenReturn(Optional.of(new AuthenticatedPrincipal(
				UUID.randomUUID(), "admin", "Admin", Set.of(PlatformRole.PLATFORM_ADMIN))));
		api.authorize(params, true);
	}

	@Test
	public void responseContainsAllSevenIntegerLimits() {
		var json = BmsJournalJsonApi.json(new BmsJournalLimits(128, 1024, 16, 8, 7, 30, 5000));
		assertEquals(7, json.size());
		assertEquals(128, json.get("maximumUseMiB").getAsInt());
		assertEquals(5000, json.get("rateLimitBurst").getAsInt());
	}

	@Test
	public void requestTraceSettingRequiresBoolean() {
		var params = new JsonObject();
		assertThrows(IllegalArgumentException.class, () -> BmsJournalJsonApi.traceEnabled(params));
		params.addProperty("enabled", "true");
		assertThrows(IllegalArgumentException.class, () -> BmsJournalJsonApi.traceEnabled(params));
		params.addProperty("enabled", true);
		assertTrue(BmsJournalJsonApi.traceEnabled(params));
		params.addProperty("enabled", false);
		assertFalse(BmsJournalJsonApi.traceEnabled(params));
	}
}
