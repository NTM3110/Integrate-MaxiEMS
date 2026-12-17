package io.openems.edge.bms.endpoints.auth;

import java.util.EnumSet;
import java.util.UUID;

import io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal;
import io.openems.edge.bms.service.auth.contracts.PlatformAuthenticationService;
import io.openems.edge.bms.service.auth.contracts.PlatformAccountAdminService;
import io.openems.edge.bms.service.auth.model.PlatformRole;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import io.openems.common.jsonrpc.base.GenericJsonrpcResponseSuccess;
import io.openems.edge.common.jsonapi.JsonApi;
import io.openems.edge.common.jsonapi.JsonApiBuilder;

/** WebSocket JSON-RPC facade for the Svelte authentication service. */
@Component(name = "io.openems.edge.bms.platform.auth.PlatformAuthenticationJsonApi", property = "entry=edge.websocket.root")
public class PlatformAuthenticationJsonApi implements JsonApi {

	public static final String AUTHENTICATE = "platformAuthenticate";
	public static final String AUTHENTICATE_TOKEN = "platformAuthenticateWithToken";
	public static final String LOGOUT = "platformLogout";
	public static final String CHANGE_PASSWORD = "platformChangePassword";
	public static final String UPDATE_ACCOUNT_NAME = "platformUpdateAccountName";
	public static final String READY = "platformReady";

	@Reference
	private PlatformAuthenticationService authentication;
	@Reference
	private PlatformAccountAdminService accountAdmin;

	@Override
	public void buildJsonApiRoutes(JsonApiBuilder builder) {
		builder.handleRequest("platformAccounts.list", call -> {
			var actor = administrator(call.getRequest().getParams());
			var result = new JsonObject();
			var accounts = new JsonArray();
			this.accountAdmin.listAccounts(actor).forEach(account -> accounts.add(accountJson(account)));
			result.add("accounts", accounts);
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), result);
		});
		builder.handleRequest("platformAccounts.create", call -> {
			var params = call.getRequest().getParams();
			var actor = administrator(params);
			var roles = accountRoles(params);
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), accountJson(this.accountAdmin
					.createAccount(actor, required(params, "username").trim(), required(params, "name").trim(),
							required(params, "password").toCharArray(), roles)));
		});
		builder.handleRequest("platformAccounts.update", call -> {
			var params = call.getRequest().getParams();
			var actor = administrator(params);
			var enabled = params.get("enabled");
			if (enabled == null || !enabled.isJsonPrimitive() || !enabled.getAsJsonPrimitive().isBoolean()) {
				throw new IllegalArgumentException("enabled must be true or false");
			}
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), accountJson(this.accountAdmin
					.updateAccount(actor, UUID.fromString(required(params, "id")), enabled.getAsBoolean(),
							accountRoles(params))));
		});
		builder.handleRequest("platformAccounts.delete", call -> {
			var params = call.getRequest().getParams();
			var actor = administrator(params);
			this.accountAdmin.deleteAccount(actor, UUID.fromString(required(params, "id")));
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId());
		});
		builder.handleRequest(READY, call -> {
			var response = new JsonObject();
			response.addProperty("ready", this.authentication.isAvailable());
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), response);
		});
		builder.handleRequest(AUTHENTICATE, call -> {
			if (!this.authentication.isAvailable()) {
				throw new IllegalStateException("Platform authentication database is unavailable. Check the PostgreSQL connection settings.");
			}
			var params = call.getRequest().getParams();
			var login = this.authentication.authenticate(required(params, "username"), required(params, "password").toCharArray());
			if (login.isEmpty()) throw new SecurityException("Invalid username or password");
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), loginJson(login.get()));
		});
		builder.handleRequest(AUTHENTICATE_TOKEN, call -> {
			var principal = this.authentication.authenticatePasswordChangeToken(required(call.getRequest().getParams(), "token"));
			if (principal.isEmpty()) throw new SecurityException("Session is invalid or expired");
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), principalJson(principal.get()));
		});
		builder.handleRequest(LOGOUT, call -> {
			this.authentication.logout(required(call.getRequest().getParams(), "token"));
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId());
		});
		builder.handleRequest(CHANGE_PASSWORD, call -> {
			var params = call.getRequest().getParams();
			var principal = this.authentication.authenticatePasswordChangeToken(required(params, "token"))
					.orElseThrow(() -> new SecurityException("Session is invalid or expired"));
			if (!this.authentication.changePassword(principal, required(params, "oldPassword").toCharArray(),
					required(params, "newPassword").toCharArray())) {
				throw new SecurityException("Password change was rejected");
			}
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId());
		});
		builder.handleRequest(UPDATE_ACCOUNT_NAME, call -> {
			var params = call.getRequest().getParams();
			var principal = this.authentication.authenticateToken(required(params, "token"))
					.orElseThrow(() -> new SecurityException("Session is invalid or expired"));
			var updated = this.authentication.updateName(principal, required(params, "name"))
					.orElseThrow(() -> new IllegalArgumentException("Account name must be between 1 and 160 characters"));
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), principalJson(updated));
		});
	}

	private AuthenticatedPrincipal administrator(JsonObject params) {
		var principal = this.authentication.authenticateToken(required(params, "token"))
				.orElseThrow(() -> new SecurityException("Session is invalid or expired"));
		if (!principal.hasRole(PlatformRole.PLATFORM_ADMIN)) {
			throw new SecurityException("Administrator permission is required");
		}
		return principal;
	}

	private static EnumSet<PlatformRole> accountRoles(JsonObject params) {
		var raw = params.get("roles");
		if (raw == null || !raw.isJsonArray()) throw new IllegalArgumentException("Select one or more roles");
		var roles = EnumSet.noneOf(PlatformRole.class);
		for (var item : raw.getAsJsonArray()) {
			if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
				throw new IllegalArgumentException("Roles must be named platform roles");
			}
			roles.add(PlatformRole.valueOf(item.getAsString()));
		}
		return roles;
	}

	private static JsonObject accountJson(PlatformAccountAdminService.Account account) {
		var result = new JsonObject();
		result.addProperty("id", account.id().toString());
		result.addProperty("username", account.username());
		result.addProperty("name", account.name());
		result.addProperty("enabled", account.enabled());
		var roles = new JsonArray();
		account.roles().stream().sorted().forEach(role -> roles.add(role.name()));
		result.add("roles", roles);
		return result;
	}

	private static String required(JsonObject params, String field) {
		if (!params.has(field) || params.get(field).isJsonNull() || params.get(field).getAsString().isBlank()) throw new IllegalArgumentException("Missing " + field);
		return params.get(field).getAsString();
	}

	private static JsonObject loginJson(PlatformAuthenticationService.Login login) {
		var json = principalJson(login.principal()); json.addProperty("token", login.token()); json.addProperty("expiresAt", login.expiresAt() == null ? null : login.expiresAt().toString()); return json;
	}

	private static JsonObject principalJson(AuthenticatedPrincipal principal) {
		var json = new JsonObject(); json.addProperty("userId", principal.id().toString()); json.addProperty("username", principal.username());
		json.addProperty("name", principal.name());
		json.addProperty("passwordChangeRequired", principal.passwordChangeRequired());
		var roles = new JsonArray(); principal.roles().forEach(role -> roles.add(role.name())); json.add("roles", roles); return json;
	}
}
