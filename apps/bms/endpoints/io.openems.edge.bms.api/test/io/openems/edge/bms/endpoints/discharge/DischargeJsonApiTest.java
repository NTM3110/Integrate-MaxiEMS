package io.openems.edge.bms.endpoints.discharge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.Test;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import io.openems.common.jsonrpc.base.GenericJsonrpcRequest;
import io.openems.common.jsonrpc.base.JsonrpcRequest;
import io.openems.common.jsonrpc.base.JsonrpcResponse;
import io.openems.edge.bms.service.auth.contracts.PlatformAuthenticationService;
import io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal;
import io.openems.edge.bms.service.auth.model.PlatformRole;
import io.openems.edge.bms.service.discharge.contracts.DischargeQueryService;
import io.openems.edge.common.jsonapi.Call;
import io.openems.edge.common.jsonapi.JsonApiBuilder;

public class DischargeJsonApiTest {

	private static final List<String> WRITES = List.of("create", "saveConfig", "stop", "delete", "activateBaseline", "promoteCurve");
	private static final List<String> READS = List.of("list", "samples", "getConfig", "curve");

	@Test
	public void everyLegacyMutationIsRetiredEvenForAnAdministrator() throws Exception {
		var queries = new Queries();
		var api = api(PlatformRole.PLATFORM_ADMIN, queries);
		var malformed = params();
		malformed.add("id", JsonNull.INSTANCE);
		malformed.addProperty("startTime", "invalid-date");
		malformed.addProperty("stringIndex", "not-an-index");
		malformed.add("automaticMode", new JsonArray());
		for (var operation : WRITES) {
			var error = invoke(api, operation, malformed).getAsJsonObject("error");
			assertTrue(operation, error.get("message").getAsString().contains("LEGACY_DISCHARGE_READ_ONLY"));
			assertTrue(operation, error.get("message").getAsString().contains("bms.calibration.create"));
		}
		assertTrue(queries.calls.isEmpty());
	}

	@Test
	public void authenticationAndRoleChecksRunBeforeRetirementOrBusinessParsing() throws Exception {
		var queries = new Queries();
		var api = api(PlatformRole.BMS_OPERATOR, queries);
		var malformed = params();
		malformed.add("eventId", new JsonArray());
		malformed.add("stringIndex", new JsonArray());
		for (var operation : WRITES) {
			assertTrue(invoke(api, operation, malformed).getAsJsonObject("error").get("message")
					.getAsString().contains("Administrator permission"));
		}
		malformed.addProperty("token", "invalid-token");
		var operations = new ArrayList<>(WRITES);
		operations.addAll(READS);
		for (var operation : operations) {
			var message = invoke(api, operation, malformed).getAsJsonObject("error").get("message").getAsString();
			assertTrue(operation, message.contains("session"));
			assertFalse(operation, message.contains("LEGACY_DISCHARGE_READ_ONLY"));
		}
		assertTrue(queries.calls.isEmpty());
	}

	@Test
	public void authenticatedViewerCanStillReadEveryHistoricalProjection() throws Exception {
		var queries = new Queries();
		var api = api(PlatformRole.BMS_VIEWER, queries);
		var params = params();
		params.addProperty("eventId", 42);
		params.addProperty("stringIndex", 2);
		for (var operation : READS) {
			assertTrue(operation, invoke(api, operation, params).getAsJsonObject("result").get("readOnly").getAsBoolean());
		}
		assertEquals(List.of("events", "samples:42", "config", "curve:2"), queries.calls);
	}

	@Test
	public void archiveReadIdsMustBePositiveExactIntegers() throws Exception {
		var queries = new Queries();
		var api = api(PlatformRole.BMS_VIEWER, queries);
		for (var operation : List.of("samples", "curve")) {
			var key = operation.equals("samples") ? "eventId" : "stringIndex";
			for (var value : List.of(-1, 0, 1.5, 2147483648L)) {
				var params = params();
				params.addProperty(key, value);
				assertTrue(invoke(api, operation, params).has("error"));
			}
			var params = params();
			params.addProperty(key, "1");
			assertTrue(invoke(api, operation, params).has("error"));
		}
		assertTrue(queries.calls.isEmpty());
	}

	private static DischargeJsonApi api(PlatformRole role, Queries queries) throws Exception {
		var api = new DischargeJsonApi();
		var auth = (PlatformAuthenticationService) Proxy.newProxyInstance(
				PlatformAuthenticationService.class.getClassLoader(), new Class<?>[] { PlatformAuthenticationService.class },
				(proxy, method, args) -> {
					if (method.getName().equals("authenticateToken")) {
						return "valid-token".equals(args[0])
								? Optional.of(new AuthenticatedPrincipal(UUID.randomUUID(), "operator", "BMS Operator", Set.of(role)))
								: Optional.empty();
					}
					return null;
				});
		var field = DischargeJsonApi.class.getDeclaredField("authentication");
		field.setAccessible(true);
		field.set(api, auth);
		field = DischargeJsonApi.class.getDeclaredField("queries");
		field.setAccessible(true);
		field.set(api, queries);
		return api;
	}

	private static JsonObject params() {
		var params = new JsonObject();
		params.addProperty("token", "valid-token");
		return params;
	}

	private static JsonObject invoke(DischargeJsonApi api, String operation, JsonObject params) throws Exception {
		var builder = new JsonApiBuilder();
		api.buildJsonApiRoutes(builder);
		var call = new Call<JsonrpcRequest, JsonrpcResponse>(new GenericJsonrpcRequest("bms.tools.discharge." + operation, params));
		builder.handle(call);
		return call.getResponse().toJsonObject();
	}

	private static final class Queries implements DischargeQueryService {
		private final List<String> calls = new ArrayList<>();
		private JsonObject read(String operation) {
			this.calls.add(operation);
			var result = new JsonObject();
			result.addProperty("readOnly", true);
			return result;
		}
		@Override public JsonObject events() { return this.read("events"); }
		@Override public JsonObject samples(int id) { return this.read("samples:" + id); }
		@Override public JsonObject config() { return this.read("config"); }
		@Override public JsonObject curve(int index) { return this.read("curve:" + index); }
	}
}
