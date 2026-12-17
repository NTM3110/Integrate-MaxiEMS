package io.openems.edge.bms.endpoints.monitoring;

import java.util.EnumMap;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import io.openems.common.jsonrpc.base.GenericJsonrpcResponseSuccess;
import io.openems.edge.bms.service.auth.contracts.PlatformAuthenticationService;
import io.openems.edge.bms.service.auth.model.PlatformRole;
import io.openems.edge.bms.service.monitoring.contracts.AlarmProcessorSettingsService;
import io.openems.edge.bms.service.monitoring.contracts.AlarmProcessorSettingsService.State;
import io.openems.edge.bms.service.monitoring.model.AlarmProcessorSettings;
import io.openems.edge.bms.service.monitoring.model.AlarmProcessorSettings.Margin;
import io.openems.edge.common.jsonapi.JsonApi;
import io.openems.edge.common.jsonapi.JsonApiBuilder;

@Component(property = "entry=edge.websocket.root")
public final class AlarmProcessorSettingsJsonApi implements JsonApi {
	public static final String GET = "bms.monitoring.alarmProcessor.get";
	public static final String UPDATE = "bms.monitoring.alarmProcessor.update";
	public static final String SET_DEBUG_LOGGING = "bms.monitoring.alarmProcessor.setDebugLogging";

	@Reference
	private PlatformAuthenticationService authentication;
	@Reference
	private AlarmProcessorSettingsService service;

	@Override
	public void buildJsonApiRoutes(JsonApiBuilder builder) {
		builder.handleRequest(GET, call -> {
			this.authorize(call.getRequest().getParams());
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), json(this.service.get()));
		});
		builder.handleRequest(UPDATE, call -> {
			var params = call.getRequest().getParams();
			this.authorize(params);
			var settings = params.get("settings");
			if (settings == null || !settings.isJsonObject()) {
				throw new IllegalArgumentException("settings must be an object");
			}
			var values = settings.getAsJsonObject();
			var margins = new EnumMap<Margin, Double>(Margin.class);
			for (var margin : Margin.values()) {
				margins.put(margin, number(values, margin.property()).getAsDouble());
			}
			var request = new AlarmProcessorSettings(flag(values, "enabled"), integer(values, "pollSeconds"),
					integer(values, "clearSamples"), margins);
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), json(this.service.update(request)));
		});
		builder.handleRequest(SET_DEBUG_LOGGING, call -> {
			var params = call.getRequest().getParams();
			this.authorize(params);
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(),
					json(this.service.setDebugLogging(flag(params, "enabled"))));
		});
	}

	private void authorize(JsonObject params) {
		var token = params == null ? null : params.get("token");
		if (token == null || !token.isJsonPrimitive() || !token.getAsJsonPrimitive().isString()
				|| token.getAsString().isBlank()) {
			throw new SecurityException("BMS session token is required");
		}
		var principal = this.authentication.authenticateToken(token.getAsString().trim())
				.orElseThrow(() -> new SecurityException("BMS session is invalid"));
		if (!principal.hasRole(PlatformRole.PLATFORM_ADMIN)) {
			throw new SecurityException("Insufficient role for alarm processor settings");
		}
	}

	private static JsonObject json(State state) {
		var value = new JsonObject();
		var settings = state.settings();
		value.addProperty("enabled", settings.enabled());
		value.addProperty("pollSeconds", settings.pollSeconds());
		value.addProperty("clearSamples", settings.clearSamples());
		settings.recoveryMargins().forEach((margin, number) -> value.addProperty(margin.property(), number));
		value.addProperty("debugLoggingEnabled", state.debugLoggingEnabled());
		value.addProperty("applied", state.applied());
		value.addProperty("running", state.running());
		value.addProperty("databaseAvailable", state.databaseAvailable());
		value.addProperty("providerCount", state.providerCount());
		return value;
	}

	private static boolean flag(JsonObject values, String key) {
		var value = values.get(key);
		if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
			throw new IllegalArgumentException(key + " must be a boolean");
		}
		return value.getAsBoolean();
	}

	private static int integer(JsonObject values, String key) {
		try {
			return number(values, key).getAsBigDecimal().intValueExact();
		} catch (ArithmeticException | NumberFormatException e) {
			throw new IllegalArgumentException(key + " must be an integer");
		}
	}

	private static JsonPrimitive number(JsonObject values, String key) {
		var value = values.get(key);
		if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
			throw new IllegalArgumentException(key + " must be a number");
		}
		return value.getAsJsonPrimitive();
	}
}
