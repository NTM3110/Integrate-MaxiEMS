package io.openems.edge.bms.endpoints.auth;

import io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal;
import io.openems.edge.bms.endpoints.auth.PlatformAuthenticationJsonApi;
import io.openems.edge.bms.service.auth.contracts.PlatformAccountAdminService;
import io.openems.edge.bms.service.auth.contracts.PlatformAuthenticationService;
import io.openems.edge.bms.service.auth.model.PlatformRole;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.lang.reflect.Field;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.Test;

import com.google.gson.JsonObject;

import io.openems.common.jsonrpc.base.GenericJsonrpcRequest;
import io.openems.common.jsonrpc.base.JsonrpcRequest;
import io.openems.common.jsonrpc.base.JsonrpcResponse;
import io.openems.edge.common.jsonapi.Call;
import io.openems.edge.common.jsonapi.JsonApiBuilder;

public class PlatformAuthenticationJsonApiTest {

	@Test
	@org.junit.jupiter.api.Test
	public void accountDeleteRequiresAnActiveAdminSession() throws Exception {
		var admin = new AuthenticatedPrincipal(UUID.randomUUID(), "admin", "Administrator",
				Set.of(PlatformRole.PLATFORM_ADMIN));
		var viewer = new AuthenticatedPrincipal(UUID.randomUUID(), "viewer", "Viewer", Set.of(PlatformRole.BMS_VIEWER));
		var accountAdmin = mock(PlatformAccountAdminService.class);
		var api = new PlatformAuthenticationJsonApi();
		var service = PlatformAuthenticationJsonApi.class.getDeclaredField("accountAdmin");
		service.setAccessible(true);
		service.set(api, accountAdmin);
		var builder = new JsonApiBuilder();
		api.buildJsonApiRoutes(builder);
		var id = UUID.randomUUID();

		setAuthentication(api, new AvailableAuthenticationService(true, viewer));
		assertEquals("Administrator permission is required", deleteAccount(builder, "valid", id)
				.getAsJsonObject("error").get("message").getAsString());
		setAuthentication(api, new AvailableAuthenticationService(true, admin));
		assertEquals("Session is invalid or expired", deleteAccount(builder, "expired", id)
				.getAsJsonObject("error").get("message").getAsString());
		verify(accountAdmin, never()).deleteAccount(any(), any());
		assertEquals(0, deleteAccount(builder, "valid", id).getAsJsonObject("result").size());
		verify(accountAdmin).deleteAccount(admin, id);
	}

	private static JsonObject deleteAccount(JsonApiBuilder builder, String token, UUID id) throws Exception {
		var params = new JsonObject();
		params.addProperty("token", token);
		params.addProperty("id", id.toString());
		var call = new Call<JsonrpcRequest, JsonrpcResponse>(
				new GenericJsonrpcRequest("platformAccounts.delete", params));
		builder.handle(call);
		return call.getResponse().toJsonObject();
	}

	@Test
	public void readyRouteReturnsOnlyAvailabilityWithoutParameters() throws Exception {
		assertReadyResponse(true);
		assertReadyResponse(false);
	}

	@Test
	public void sessionAndAccountNameResponsesUseRequiredDisplayName() throws Exception {
		var principal = new AuthenticatedPrincipal(UUID.randomUUID(), "operator", "Nguyen Van A",
				Set.of(PlatformRole.BMS_OPERATOR));
		var api = new PlatformAuthenticationJsonApi();
		setAuthentication(api, new AvailableAuthenticationService(true, principal));
		var builder = new JsonApiBuilder();
		api.buildJsonApiRoutes(builder);

		var tokenParams = new JsonObject();
		tokenParams.addProperty("token", "valid");
		var tokenCall = new Call<JsonrpcRequest, JsonrpcResponse>(
				new GenericJsonrpcRequest(PlatformAuthenticationJsonApi.AUTHENTICATE_TOKEN, tokenParams));
		builder.handle(tokenCall);
		assertEquals("Nguyen Van A",
				tokenCall.getResponse().toJsonObject().getAsJsonObject("result").get("name").getAsString());

		var updateParams = tokenParams.deepCopy();
		updateParams.addProperty("name", "Tran Thi B");
		var updateCall = new Call<JsonrpcRequest, JsonrpcResponse>(
				new GenericJsonrpcRequest(PlatformAuthenticationJsonApi.UPDATE_ACCOUNT_NAME, updateParams));
		builder.handle(updateCall);
		assertEquals("Tran Thi B",
				updateCall.getResponse().toJsonObject().getAsJsonObject("result").get("name").getAsString());
	}

	@Test
	public void nonExpiringLoginReturnsExplicitNullDeadline() throws Exception {
		var principal = new AuthenticatedPrincipal(UUID.randomUUID(), "operator", "Operator",
				Set.of(PlatformRole.BMS_OPERATOR));
		var api = new PlatformAuthenticationJsonApi();
		setAuthentication(api, new AvailableAuthenticationService(true, principal));
		var builder = new JsonApiBuilder();
		api.buildJsonApiRoutes(builder);
		var params = new JsonObject();
		params.addProperty("username", "operator");
		params.addProperty("password", "test-password");
		var call = new Call<JsonrpcRequest, JsonrpcResponse>(
				new GenericJsonrpcRequest(PlatformAuthenticationJsonApi.AUTHENTICATE, params));
		builder.handle(call);
		var result = call.getResponse().toJsonObject().getAsJsonObject("result");
		assertEquals("valid", result.get("token").getAsString());
		assertEquals(true, result.get("expiresAt").isJsonNull());
	}

	@Test
	public void recoveryTokenIsAcceptedForReadbackAndPasswordChangeOnly() throws Exception {
		var principal = new AuthenticatedPrincipal(UUID.randomUUID(), "admin", "Administrator",
				Set.of(PlatformRole.PLATFORM_ADMIN), true);
		var api = new PlatformAuthenticationJsonApi();
		setAuthentication(api, new AvailableAuthenticationService(true, principal));
		var builder = new JsonApiBuilder();
		api.buildJsonApiRoutes(builder);

		var params = new JsonObject();
		params.addProperty("token", "valid");
		var status = new Call<JsonrpcRequest, JsonrpcResponse>(
				new GenericJsonrpcRequest(PlatformAuthenticationJsonApi.AUTHENTICATE_TOKEN, params));
		builder.handle(status);
		var result = status.getResponse().toJsonObject().getAsJsonObject("result");
		assertEquals(true, result.get("passwordChangeRequired").getAsBoolean());
		assertEquals(0, result.getAsJsonArray("roles").size());

		var updateParams = params.deepCopy();
		updateParams.addProperty("name", "Administrator Two");
		var update = new Call<JsonrpcRequest, JsonrpcResponse>(
				new GenericJsonrpcRequest(PlatformAuthenticationJsonApi.UPDATE_ACCOUNT_NAME, updateParams));
		builder.handle(update);
		assertEquals("Session is invalid or expired",
				update.getResponse().toJsonObject().getAsJsonObject("error").get("message").getAsString());

		var credentials = params.deepCopy();
		credentials.addProperty("oldPassword", "temporary-password");
		credentials.addProperty("newPassword", "permanent-password");
		var change = new Call<JsonrpcRequest, JsonrpcResponse>(
				new GenericJsonrpcRequest(PlatformAuthenticationJsonApi.CHANGE_PASSWORD, credentials));
		builder.handle(change);
		assertEquals(true, change.getResponse().toJsonObject().has("result"));
	}

	private static void assertReadyResponse(boolean available) throws Exception {
		var api = new PlatformAuthenticationJsonApi();
		setAuthentication(api, new AvailableAuthenticationService(available));
		var builder = new JsonApiBuilder();
		api.buildJsonApiRoutes(builder);

		var call = new Call<JsonrpcRequest, JsonrpcResponse>(
				new GenericJsonrpcRequest(PlatformAuthenticationJsonApi.READY, new JsonObject()));
		builder.handle(call);

		var result = call.getResponse().toJsonObject().getAsJsonObject("result");
		assertEquals(1, result.size());
		assertEquals(available, result.get("ready").getAsBoolean());
	}

	private static void setAuthentication(PlatformAuthenticationJsonApi api, PlatformAuthenticationService authentication)
			throws ReflectiveOperationException {
		Field field = PlatformAuthenticationJsonApi.class.getDeclaredField("authentication");
		field.setAccessible(true);
		field.set(api, authentication);
	}

	private static final class AvailableAuthenticationService implements PlatformAuthenticationService {
		private final boolean available;
		private final AuthenticatedPrincipal principal;

		private AvailableAuthenticationService(boolean available) {
			this(available, null);
		}

		private AvailableAuthenticationService(boolean available, AuthenticatedPrincipal principal) {
			this.available = available;
			this.principal = principal;
		}

		@Override
		public Optional<Login> authenticate(String username, char[] password) {
			return Optional.ofNullable(this.principal).map(value -> new Login("valid", value, null));
		}

		@Override
		public boolean isAvailable() {
			return this.available;
		}

		@Override
		public Optional<AuthenticatedPrincipal> authenticateToken(String token) {
			return this.authenticatePasswordChangeToken(token).filter(principal -> !principal.passwordChangeRequired());
		}

		@Override
		public Optional<AuthenticatedPrincipal> authenticatePasswordChangeToken(String token) {
			return "valid".equals(token) ? Optional.ofNullable(this.principal) : Optional.empty();
		}

		@Override
		public boolean logout(String token) {
			return false;
		}

		@Override
		public boolean changePassword(AuthenticatedPrincipal principal, char[] oldPassword, char[] newPassword) {
			return principal.passwordChangeRequired();
		}

		@Override
		public Optional<AuthenticatedPrincipal> updateName(AuthenticatedPrincipal principal, String name) {
			return Optional.of(new AuthenticatedPrincipal(principal.id(), principal.username(), name.trim(),
					principal.roles()));
		}
	}
}
