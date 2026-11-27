package io.openems.edge.bms.endpoints.keyboard;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.Test;
import com.google.gson.JsonObject;
import io.openems.common.exceptions.OpenemsException;
import io.openems.edge.bms.service.auth.contracts.PlatformAuthenticationService;
import io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal;
import io.openems.edge.bms.service.auth.model.PlatformRole;
import io.openems.edge.bms.service.keyboard.contracts.BmsKeyboardService;

public class BmsKeyboardJsonApiTest {
	@Test public void loginRecoveryOnlyOpensFixedNormalLayout() throws Exception {
		var keyboard = mock(BmsKeyboardService.class);
		var auth = mock(PlatformAuthenticationService.class);
		var api = api(auth, keyboard);
		assertTrue(api.openKeyboard(new JsonObject()).get("requested").getAsBoolean());
		verify(keyboard).command(BmsKeyboardService.Action.FORCE_NORMAL);
		verifyZeroInteractions(auth);
		var params = new JsonObject(); params.addProperty("action", "hide");
		assertThrows(IllegalArgumentException.class, () -> api.openKeyboard(params));
		verifyNoMoreInteractions(keyboard);
	}

	@Test public void optionalSessionIsReauthorizedBeforeCommandFields() throws Exception {
		var keyboard = mock(BmsKeyboardService.class);
		var auth = mock(PlatformAuthenticationService.class);
		var api = api(auth, keyboard);
		when(auth.authenticateToken("expired")).thenReturn(Optional.empty());
		var params = new JsonObject(); params.addProperty("token", "expired"); params.addProperty("action", "hide");
		assertThrows(SecurityException.class, () -> api.openKeyboard(params));
		verifyZeroInteractions(keyboard);
		params.remove("action"); params.addProperty("token", "current");
		when(auth.authenticateToken("current")).thenReturn(Optional.of(new AuthenticatedPrincipal(
				UUID.randomUUID(), "viewer", "Viewer", Set.of(PlatformRole.BMS_VIEWER))));
		api.openKeyboard(params);
		verify(keyboard).command(BmsKeyboardService.Action.FORCE_NORMAL);
	}

	@Test public void failedHelperIsNotAcknowledged() throws Exception {
		var keyboard = mock(BmsKeyboardService.class);
		doThrow(new OpenemsException("Controller unavailable")).when(keyboard).command(BmsKeyboardService.Action.FORCE_NORMAL);
		assertThrows(OpenemsException.class,
				() -> api(mock(PlatformAuthenticationService.class), keyboard).openKeyboard(new JsonObject()));
	}

	private static BmsKeyboardJsonApi api(PlatformAuthenticationService auth, BmsKeyboardService keyboard) throws Exception {
		var api = new BmsKeyboardJsonApi();
		for (var entry : java.util.Map.of("authentication", auth, "keyboard", keyboard).entrySet()) {
			var field = api.getClass().getDeclaredField(entry.getKey()); field.setAccessible(true); field.set(api, entry.getValue());
		}
		return api;
	}
}
