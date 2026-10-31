package io.openems.edge.bms.endpoints.discharge;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;

import com.google.gson.JsonObject;

import io.openems.common.jsonrpc.base.GenericJsonrpcResponseSuccess;
import io.openems.edge.bms.service.auth.contracts.PlatformAuthenticationService;
import io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal;
import io.openems.edge.bms.service.auth.model.PlatformRole;
import io.openems.edge.bms.service.discharge.contracts.DischargeQueryService;
import io.openems.edge.common.jsonapi.JsonApi;
import io.openems.edge.common.jsonapi.JsonApiBuilder;

/** Authenticated access to the read-only legacy discharge archive. */
@Component(name = "io.openems.edge.bms.platform.discharge.DischargeJsonApi", property = "entry=edge.websocket.root")
public class DischargeJsonApi implements JsonApi {

	private static final String PREFIX = "bms.tools.discharge.";
	private static final String RETIRED_MESSAGE = "LEGACY_DISCHARGE_READ_ONLY: legacy discharge writes are retired. "
			+ "Use Calibration Event APIs (bms.calibration.create, bms.calibration.start, "
			+ "bms.calibration.executeStageAction). Existing discharge history remains readable.";

	@Reference
	private PlatformAuthenticationService authentication;
	@Reference
	private DischargeQueryService queries;

	@Override
	public void buildJsonApiRoutes(JsonApiBuilder builder) {
		for (var operation : new String[] { "create", "saveConfig", "stop", "delete", "activateBaseline", "promoteCurve" }) {
			builder.handleRequest(PREFIX + operation, call -> {
				throw this.retiredMutation(call.getRequest().getParams());
			});
		}
		builder.handleRequest(PREFIX + "list", call -> {
			this.authenticate(call.getRequest().getParams());
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), this.queries.events());
		});
		builder.handleRequest(PREFIX + "samples", call -> {
			var params = call.getRequest().getParams();
			this.authenticate(params);
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(),
					this.queries.samples(positiveInteger(params, "eventId")));
		});
		builder.handleRequest(PREFIX + "getConfig", call -> {
			this.authenticate(call.getRequest().getParams());
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), this.queries.config());
		});
		builder.handleRequest(PREFIX + "curve", call -> {
			var params = call.getRequest().getParams();
			this.authenticate(params);
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(),
					this.queries.curve(positiveInteger(params, "stringIndex")));
		});
	}

	private AuthenticatedPrincipal authenticate(JsonObject params) {
		if (!params.has("token") || !params.get("token").isJsonPrimitive()
				|| !params.getAsJsonPrimitive("token").isString() || params.get("token").getAsString().isBlank()) {
			throw new SecurityException("BMS session is invalid or expired");
		}
		return this.authentication.authenticateToken(params.get("token").getAsString())
				.orElseThrow(() -> new SecurityException("BMS session is invalid or expired"));
	}

	private UnsupportedOperationException retiredMutation(JsonObject params) {
		if (!this.authenticate(params).hasRole(PlatformRole.PLATFORM_ADMIN)) {
			throw new SecurityException("Administrator permission is required");
		}
		return new UnsupportedOperationException(RETIRED_MESSAGE);
	}

	private static int positiveInteger(JsonObject params, String key) {
		if (!params.has(key) || !params.get(key).isJsonPrimitive()
				|| !params.getAsJsonPrimitive(key).isNumber()) {
			throw new IllegalArgumentException(key + " must be a positive integer");
		}
		try {
			var value = params.get(key).getAsBigDecimal().intValueExact();
			if (value > 0) {
				return value;
			}
		} catch (ArithmeticException | NumberFormatException e) {
			throw new IllegalArgumentException(key + " must be a positive integer", e);
		}
		throw new IllegalArgumentException(key + " must be a positive integer");
	}
}
