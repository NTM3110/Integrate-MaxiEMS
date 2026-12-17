package io.openems.edge.bms.endpoints.monitoring;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.Test;

import com.google.gson.JsonObject;

import io.openems.common.jsonrpc.base.GenericJsonrpcRequest;
import io.openems.common.jsonrpc.base.JsonrpcRequest;
import io.openems.common.jsonrpc.base.JsonrpcResponse;
import io.openems.edge.bms.service.auth.contracts.PlatformAuthenticationService;
import io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal;
import io.openems.edge.bms.service.auth.model.PlatformRole;
import io.openems.edge.bms.service.monitoring.contracts.AlarmProcessorSettingsService;
import io.openems.edge.bms.service.monitoring.contracts.AlarmProcessorSettingsService.State;
import io.openems.edge.bms.service.monitoring.model.AlarmProcessorSettings;
import io.openems.edge.bms.service.monitoring.model.AlarmProcessorSettings.Margin;
import io.openems.edge.common.jsonapi.Call;
import io.openems.edge.common.jsonapi.JsonApiBuilder;

public class AlarmProcessorSettingsJsonApiTest {
	private static final String PREFIX = "bms.monitoring.alarmProcessor.";

	@Test
	public void allRoutesRequireAdminBeforeReadingOrParsingSettings() throws Exception {
		var service = mock(AlarmProcessorSettingsService.class);
		var unauthorized = routes(service, null);
		var viewer = routes(service, PlatformRole.BMS_VIEWER);
		for (var method : List.of("get", "update", "setDebugLogging")) {
			assertTrue(call(unauthorized, method, params()).has("error"));
			assertTrue(call(viewer, method, params()).has("error"));
		}
		verifyNoMoreInteractions(service);
	}

	@Test
	public void returnsSavedSettingsSeparatelyFromEffectiveProcessorState() throws Exception {
		var service = mock(AlarmProcessorSettingsService.class);
		var defaults = AlarmProcessorSettings.defaults();
		when(service.get()).thenReturn(new State(defaults, true, false, true, false, 2));
		when(service.update(any())).thenAnswer(invocation ->
				new State(invocation.getArgument(0), true, true, true, true, 2));
		when(service.setDebugLogging(false)).thenReturn(new State(defaults, false, true, true, true, 2));
		var routes = routes(service, PlatformRole.PLATFORM_ADMIN);
		var read = call(routes, "get", params()).getAsJsonObject("result");
		assertEquals(1, read.get("clearSamples").getAsInt());
		assertTrue(read.get("debugLoggingEnabled").getAsBoolean());
		assertFalse(read.get("applied").getAsBoolean());
		assertFalse(read.get("databaseAvailable").getAsBoolean());
		assertEquals(2, read.get("providerCount").getAsInt());

		var update = params();
		var settings = settings();
		settings.addProperty("clearSamples", 2);
		settings.addProperty(Margin.BATTERY_VOLTAGE_HIGH.property(), 1.25);
		update.add("settings", settings);
		var saved = call(routes, "update", update).getAsJsonObject("result");
		assertEquals(2, saved.get("clearSamples").getAsInt());
		assertEquals(1.25, saved.get(Margin.BATTERY_VOLTAGE_HIGH.property()).getAsDouble(), 0.0);
		assertTrue(saved.get("debugLoggingEnabled").getAsBoolean());
		assertTrue(saved.get("applied").getAsBoolean());

		var toggle = params();
		toggle.addProperty("enabled", false);
		var toggled = call(routes, "setDebugLogging", toggle).getAsJsonObject("result");
		assertFalse(toggled.get("debugLoggingEnabled").getAsBoolean());
		assertTrue(toggled.get("running").getAsBoolean());
	}

	@Test
	public void rejectsInvalidSettingsAndLogFlagWithoutWriting() throws Exception {
		var service = mock(AlarmProcessorSettingsService.class);
		var routes = routes(service, PlatformRole.PLATFORM_ADMIN);
		var update = params();
		var settings = settings();
		update.add("settings", settings);
		settings.addProperty("clearSamples", 1.5);
		assertTrue(call(routes, "update", update).has("error"));
		settings.addProperty("clearSamples", 1);
		settings.addProperty(Margin.LOW_CELL_VOLTAGE.property(), -1.0);
		assertTrue(call(routes, "update", update).has("error"));
		var toggle = params();
		toggle.addProperty("enabled", "true");
		assertTrue(call(routes, "setDebugLogging", toggle).has("error"));
		verifyNoMoreInteractions(service);
	}

	private static JsonApiBuilder routes(AlarmProcessorSettingsService service, PlatformRole role) throws Exception {
		var api = new AlarmProcessorSettingsJsonApi();
		var auth = mock(PlatformAuthenticationService.class);
		when(auth.authenticateToken("session")).thenReturn(role == null ? Optional.empty()
				: Optional.of(new AuthenticatedPrincipal(UUID.randomUUID(), "operator", "Operator", Set.of(role))));
		set(api, "authentication", auth);
		set(api, "service", service);
		var routes = new JsonApiBuilder();
		api.buildJsonApiRoutes(routes);
		return routes;
	}

	private static void set(AlarmProcessorSettingsJsonApi api, String name, Object service) throws Exception {
		var field = AlarmProcessorSettingsJsonApi.class.getDeclaredField(name);
		field.setAccessible(true);
		field.set(api, service);
	}

	private static JsonObject params() {
		var params = new JsonObject();
		params.addProperty("token", "session");
		return params;
	}

	private static JsonObject settings() {
		var settings = new JsonObject();
		settings.addProperty("enabled", true);
		settings.addProperty("pollSeconds", 1);
		settings.addProperty("clearSamples", 1);
		for (var margin : Margin.values()) {
			settings.addProperty(margin.property(), 0.0);
		}
		return settings;
	}

	private static JsonObject call(JsonApiBuilder routes, String method, JsonObject params) throws Exception {
		var call = new Call<JsonrpcRequest, JsonrpcResponse>(new GenericJsonrpcRequest(PREFIX + method, params));
		routes.handle(call);
		return call.getResponse().toJsonObject();
	}
}
