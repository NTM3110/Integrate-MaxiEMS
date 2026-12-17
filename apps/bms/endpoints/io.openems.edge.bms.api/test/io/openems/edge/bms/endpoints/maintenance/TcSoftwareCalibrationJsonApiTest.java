package io.openems.edge.bms.endpoints.maintenance;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.google.gson.JsonObject;

import io.openems.common.jsonrpc.base.GenericJsonrpcRequest;
import io.openems.common.jsonrpc.base.JsonrpcRequest;
import io.openems.common.jsonrpc.base.JsonrpcResponse;
import io.openems.edge.bms.service.auth.contracts.PlatformAuthenticationService;
import io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal;
import io.openems.edge.bms.service.auth.model.PlatformRole;
import io.openems.edge.bms.service.maintenance.contracts.BmsMaintenanceService;
import io.openems.edge.common.jsonapi.Call;
import io.openems.edge.common.jsonapi.JsonApiBuilder;

public class TcSoftwareCalibrationJsonApiTest {
	@org.junit.Test
	@org.junit.jupiter.api.Test
	public void readsOffsetOnlyForAnAdministrator() throws Exception {
		var service = mock(BmsMaintenanceService.class);
		var params = params();
		assertTrue(invoke(api(service, PlatformRole.BMS_VIEWER), BmsMaintenanceJsonApi.TC_OFFSET_GET, params).has("error"));
		verifyNoMoreInteractions(service);

		when(service.tcOffsetRaw("modbus2")).thenReturn(-47);
		var response = invoke(api(service, PlatformRole.PLATFORM_ADMIN), BmsMaintenanceJsonApi.TC_OFFSET_GET, params);
		assertEquals(-47, response.getAsJsonObject("result").get("offsetRaw").getAsInt());
	}

	@org.junit.Test
	@org.junit.jupiter.api.Test
	public void rejectsCalibrationValueThatWouldOverflowAnInt() throws Exception {
		var service = mock(BmsMaintenanceService.class);
		var params = params();
		params.addProperty("action", "tc-calibrate");
		params.addProperty("value", 4_294_967_296L);

		var response = invoke(api(service, PlatformRole.PLATFORM_ADMIN), BmsMaintenanceJsonApi.TC, params);
		assertTrue(response.getAsJsonObject("error").get("message").getAsString().contains("supported range"));
		verifyNoMoreInteractions(service);
	}

	@org.junit.Test
	@org.junit.jupiter.api.Test
	public void resetsAllOffsetsOnlyForAnAdministratorWithExplicitConfirmation() throws Exception {
		var service = mock(BmsMaintenanceService.class);
		var params = params();
		params.remove("bridgeId");
		var admin = api(service, PlatformRole.PLATFORM_ADMIN);
		var route = BmsMaintenanceJsonApi.TC_OFFSET_RESET_ALL;
		assertTrue(invoke(admin, route, params).has("error"));
		params.addProperty("confirmed", false);
		assertTrue(invoke(admin, route, params).has("error"));
		params.addProperty("confirmed", "true");
		assertTrue(invoke(admin, route, params).has("error"));
		params.addProperty("confirmed", true);
		assertTrue(invoke(api(service, PlatformRole.BMS_VIEWER), route, params).has("error"));
		verifyNoMoreInteractions(service);

		var response = invoke(admin, route, params);
		assertEquals(0, response.getAsJsonObject("result").get("offsetRaw").getAsInt());
		verify(service).resetAllTcOffsets();
	}

	private static JsonObject params() {
		var params = new JsonObject();
		params.addProperty("token", "valid-token");
		params.addProperty("bridgeId", "modbus2");
		return params;
	}

	private static BmsMaintenanceJsonApi api(BmsMaintenanceService service, PlatformRole role) throws Exception {
		var api = new BmsMaintenanceJsonApi();
		var auth = mock(PlatformAuthenticationService.class);
		when(auth.authenticateToken("valid-token")).thenReturn(Optional.of(
				new AuthenticatedPrincipal(UUID.randomUUID(), "user", "User", Set.of(role))));
		setReference(api, "authentication", auth);
		setReference(api, "maintenance", service);
		return api;
	}

	private static JsonObject invoke(BmsMaintenanceJsonApi api, String method, JsonObject params) throws Exception {
		var builder = new JsonApiBuilder();
		api.buildJsonApiRoutes(builder);
		var call = new Call<JsonrpcRequest, JsonrpcResponse>(new GenericJsonrpcRequest(method, params));
		builder.handle(call);
		return call.getResponse().toJsonObject();
	}

	private static void setReference(BmsMaintenanceJsonApi api, String name, Object value) throws Exception {
		var field = BmsMaintenanceJsonApi.class.getDeclaredField(name);
		field.setAccessible(true);
		field.set(api, value);
	}
}
