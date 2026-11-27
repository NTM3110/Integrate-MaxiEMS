package io.openems.edge.bms.endpoints.monitoring;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import com.google.gson.JsonObject;
import io.openems.common.jsonrpc.base.GenericJsonrpcResponseSuccess;
import io.openems.edge.bms.service.auth.contracts.PlatformAuthenticationService;
import io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal;
import io.openems.edge.bms.service.auth.model.PlatformRole;
import io.openems.edge.bms.service.monitoring.contracts.AlarmPolicyService;
import io.openems.edge.bms.service.monitoring.model.AlarmPolicy;
import io.openems.edge.common.jsonapi.JsonApi;
import io.openems.edge.common.jsonapi.JsonApiBuilder;

@Component(property = "entry=edge.websocket.root")
public final class AlarmPolicyJsonApi implements JsonApi {
	public static final String GET = "bms.monitoring.alarmPolicy.get";
	public static final String SAVE = "bms.monitoring.alarmPolicy.save";
	public static final String LIST_CHANGES = "bms.monitoring.alarmPolicy.changes.list";
	@Reference private PlatformAuthenticationService authentication;
	@Reference private AlarmPolicyService policies;
	@Override public void buildJsonApiRoutes(JsonApiBuilder builder) {
		builder.handleRequest(GET, call -> {
			var params = call.getRequest().getParams();
			var principal = authorize(params, false);
			var policy = this.policies.get(text(params, "stringKey"));
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), json(policy, principal.hasRole(PlatformRole.PLATFORM_ADMIN)));
		});
		builder.handleRequest(LIST_CHANGES, call -> {
			var params = call.getRequest().getParams();
			authorize(params, false);
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(),
					this.policies.listChanges(text(params, "stringKey"), historyLimit(params)));
		});
		builder.handleRequest(SAVE, call -> {
			var params = call.getRequest().getParams();
			var principal = authorize(params, true); // Authentication/role BEFORE parsing business fields.
			var mode = AlarmPolicy.Mode.valueOf(text(params, "mode"));
			var thresholds = mode == AlarmPolicy.Mode.DEFAULT ? AlarmPolicy.Thresholds.defaults() : parse(params.getAsJsonObject("policy"));
			long expected;
			try {
				if (!params.has("expectedVersion") || !params.get("expectedVersion").isJsonPrimitive()
						|| !params.getAsJsonPrimitive("expectedVersion").isNumber()) throw new ArithmeticException();
				expected=params.get("expectedVersion").getAsBigDecimal().longValueExact();
				if(expected<0||expected==Long.MAX_VALUE)throw new ArithmeticException();
			} catch(ArithmeticException error) {throw new IllegalArgumentException("Invalid expectedVersion");}
			var saved = this.policies.save(text(params, "stringKey"), expected, mode, thresholds, principal.username());
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), json(saved, true));
		});
	}
	private AuthenticatedPrincipal authorize(JsonObject params, boolean admin) {
		String token;
		try { token = text(params, "token"); } catch (RuntimeException error) { throw new SecurityException("BMS session token is required"); }
		var principal = this.authentication.authenticateToken(token).orElseThrow(() -> new SecurityException("BMS session is invalid"));
		if (admin ? !principal.hasRole(PlatformRole.PLATFORM_ADMIN)
				: !(principal.hasRole(PlatformRole.BMS_VIEWER) || principal.hasRole(PlatformRole.BMS_OPERATOR) || principal.hasRole(PlatformRole.PLATFORM_ADMIN)))
			throw new SecurityException("Insufficient role for alarm policy");
		return principal;
	}
	private static int historyLimit(JsonObject params) {
		var value = params.get("limit");
		if (value == null || value.isJsonNull()) return 100;
		if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
			throw new IllegalArgumentException("limit must be an integer");
		try {
			return value.getAsBigDecimal().intValueExact();
		} catch (ArithmeticException e) {
			throw new IllegalArgumentException("limit must be an integer");
		}
	}

	private static AlarmPolicy.Thresholds parse(JsonObject value) {
		if (value == null) throw new IllegalArgumentException("policy is required");
		return new AlarmPolicy.Thresholds(number(value, "lowCellDeviationFraction"), number(value, "highCellDeviationFraction"), number(value, "batteryVoltageLowV"), number(value, "batteryVoltageHighV"), number(value, "resistanceBaselineMultiplier"), number(value, "cellTemperatureAboveAverageC"), number(value, "cellTemperatureAboveAmbientC"), number(value, "floatCurrentBaselineMultiplier"), number(value, "chargeOvercurrentCapacityFraction"), number(value, "lowSocPct"), number(value, "highAmbientTemperatureC"), number(value, "midpointImbalanceV"));
	}
	private static JsonObject json(AlarmPolicy value, boolean editable) {
		var result = new JsonObject(); result.addProperty("stringKey", value.stringKey()); result.addProperty("version", value.version());
		result.addProperty("mode", value.mode().name()); result.addProperty("editable", editable);
		result.addProperty("updatedAt", value.updatedAt() == null ? null : value.updatedAt().toString()); result.addProperty("updatedBy", value.updatedBy());
		var policy = new JsonObject();
		policy.addProperty("lowCellDeviationFraction", value.policy().lowCellDeviationFraction());
		policy.addProperty("highCellDeviationFraction", value.policy().highCellDeviationFraction());
		policy.addProperty("batteryVoltageLowV", value.policy().batteryVoltageLowV());
		policy.addProperty("batteryVoltageHighV", value.policy().batteryVoltageHighV());
		policy.addProperty("resistanceBaselineMultiplier", value.policy().resistanceBaselineMultiplier());
		policy.addProperty("cellTemperatureAboveAverageC", value.policy().cellTemperatureAboveAverageC());
		policy.addProperty("cellTemperatureAboveAmbientC", value.policy().cellTemperatureAboveAmbientC());
		policy.addProperty("floatCurrentBaselineMultiplier", value.policy().floatCurrentBaselineMultiplier());
		policy.addProperty("chargeOvercurrentCapacityFraction", value.policy().chargeOvercurrentCapacityFraction());
		policy.addProperty("lowSocPct", value.policy().lowSocPct());
		policy.addProperty("highAmbientTemperatureC", value.policy().highAmbientTemperatureC());
		policy.addProperty("midpointImbalanceV", value.policy().midpointImbalanceV());
		result.add("policy", policy); return result;
	}
	private static String text(JsonObject params, String key) {
		if (params == null || !params.has(key) || !params.get(key).isJsonPrimitive() || !params.getAsJsonPrimitive(key).isString()
				|| params.get(key).getAsString().isBlank()) throw new IllegalArgumentException(key + " is required");
		return params.get(key).getAsString().trim();
	}
	private static double number(JsonObject params, String key) {
		if (params == null || !params.has(key) || !params.get(key).isJsonPrimitive() || !params.getAsJsonPrimitive(key).isNumber())
			throw new IllegalArgumentException(key + " must be a number");
		double value = params.get(key).getAsDouble(); if (!Double.isFinite(value)) throw new IllegalArgumentException(key + " must be finite"); return value;
	}
}
