package io.openems.edge.bms.endpoints.journal;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;

import com.google.gson.JsonObject;

import io.openems.common.jsonrpc.base.GenericJsonrpcResponseSuccess;
import io.openems.edge.bms.service.auth.contracts.PlatformAuthenticationService;
import io.openems.edge.bms.service.auth.model.PlatformRole;
import io.openems.edge.bms.service.journal.contracts.BmsJournalService;
import io.openems.edge.bms.service.journal.model.BmsJournalLimits;
import io.openems.edge.common.jsonapi.JsonApi;
import io.openems.edge.common.jsonapi.JsonApiBuilder;

@Component(name = "io.openems.edge.bms.api.journal.BmsJournalJsonApi", property = "entry=edge.websocket.root")
public class BmsJournalJsonApi implements JsonApi {
	public static final String STATUS = "bms.tools.journal.status";
	public static final String CONFIGURE = "bms.tools.journal.configure";

	@Reference
	private PlatformAuthenticationService authentication;
	@Reference
	private BmsJournalService journal;

	@Override
	public void buildJsonApiRoutes(JsonApiBuilder builder) {
		builder.handleRequest(STATUS, call -> {
			this.authorize(call.getRequest().getParams(), false);
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), json(this.journal.status()));
		});
		builder.handleRequest(CONFIGURE, call -> {
			var params = call.getRequest().getParams();
			this.authorize(params, true);
			var request = new BmsJournalLimits(integer(params, "maximumUseMiB"), integer(params, "keepFreeMiB"),
					integer(params, "maximumFileSizeMiB"), integer(params, "maximumFiles"),
					integer(params, "retentionDays"), integer(params, "rateLimitIntervalSeconds"),
					integer(params, "rateLimitBurst"));
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), json(this.journal.configure(request)));
		});
	}

	void authorize(JsonObject params, boolean administrator) {
		if (!params.has("token") || !params.get("token").isJsonPrimitive()
				|| !params.getAsJsonPrimitive("token").isString()) {
			throw new SecurityException("BMS session is invalid or expired");
		}
		var principal = this.authentication.authenticateToken(params.get("token").getAsString())
				.orElseThrow(() -> new SecurityException("BMS session is invalid or expired"));
		if (administrator && !principal.hasRole(PlatformRole.PLATFORM_ADMIN)) {
			throw new SecurityException("Administrator permission is required");
		}
	}

	private static int integer(JsonObject params, String property) {
		if (!params.has(property) || !params.get(property).isJsonPrimitive()
				|| !params.getAsJsonPrimitive(property).isNumber()) {
			throw new IllegalArgumentException(property + " must be an integer");
		}
		try {
			return params.get(property).getAsBigDecimal().intValueExact();
		} catch (ArithmeticException | NumberFormatException e) {
			throw new IllegalArgumentException(property + " must be an integer", e);
		}
	}

	static JsonObject json(BmsJournalLimits limits) {
		var json = new JsonObject();
		json.addProperty("maximumUseMiB", limits.maximumUseMiB());
		json.addProperty("keepFreeMiB", limits.keepFreeMiB());
		json.addProperty("maximumFileSizeMiB", limits.maximumFileSizeMiB());
		json.addProperty("maximumFiles", limits.maximumFiles());
		json.addProperty("retentionDays", limits.retentionDays());
		json.addProperty("rateLimitIntervalSeconds", limits.rateLimitIntervalSeconds());
		json.addProperty("rateLimitBurst", limits.rateLimitBurst());
		return json;
	}
}
