package io.openems.edge.bms.endpoints.iec104;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import io.openems.common.jsonrpc.base.GenericJsonrpcResponseSuccess;
import io.openems.edge.bms.service.auth.contracts.PlatformAuthenticationService;
import io.openems.edge.bms.service.auth.model.PlatformRole;
import io.openems.edge.bms.service.iec104.contracts.BmsIec104ServerService;
import io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.Settings;
import io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.State;
import io.openems.edge.common.jsonapi.JsonApi;
import io.openems.edge.common.jsonapi.JsonApiBuilder;

/** Authenticated configuration API for the read-only IEC 104 server. */
@Component(property = "entry=edge.websocket.root")
public class BmsIec104ServerJsonApi implements JsonApi {

	public static final String GET = "bms.tools.iec104Server.get";
	public static final String UPDATE = "bms.tools.iec104Server.update";

	@Reference
	private PlatformAuthenticationService authentication;
	@Reference
	private BmsIec104ServerService service;

	@Override
	public void buildJsonApiRoutes(JsonApiBuilder builder) {
		builder.handleRequest(GET, call -> {
			var request = call.getRequest();
			this.authorize(request.getParams(), false);
			return new GenericJsonrpcResponseSuccess(request.getId(), json(this.service.get()));
		});
		builder.handleRequest(UPDATE, call -> {
			var request = call.getRequest();
			var params = request.getParams();
			this.authorize(params, true);
			var settings = settings(params);
			return new GenericJsonrpcResponseSuccess(request.getId(), json(this.service.update(settings)));
		});
	}

	private void authorize(JsonObject params, boolean administrator) {
		var token = params.get("token");
		if (token == null || !token.isJsonPrimitive() || !token.getAsJsonPrimitive().isString()) {
			throw new SecurityException("BMS session is invalid or expired");
		}
		var principal = this.authentication.authenticateToken(token.getAsString())
				.orElseThrow(() -> new SecurityException("BMS session is invalid or expired"));
		if (administrator && !principal.hasRole(PlatformRole.PLATFORM_ADMIN)) {
			throw new SecurityException("Administrator permission is required");
		}
	}

	static Settings settings(JsonObject params) {
		var enabled = params.get("enabled");
		var address = params.get("bindAddress");
		var port = params.get("tcpPort");
		if (enabled == null || !enabled.isJsonPrimitive() || !enabled.getAsJsonPrimitive().isBoolean()) {
			throw new IllegalArgumentException("enabled must be a boolean");
		}
		if (address != null && (!address.isJsonPrimitive() || !address.getAsJsonPrimitive().isString())) {
			throw new IllegalArgumentException("bindAddress must be an IP literal");
		}
		if (port == null || !port.isJsonPrimitive() || !port.getAsJsonPrimitive().isNumber()) {
			throw new IllegalArgumentException("tcpPort must be an integer");
		}
		try {
			return new Settings(enabled.getAsBoolean(), address == null ? null : address.getAsString(),
					port.getAsBigDecimal().intValueExact());
		} catch (ArithmeticException | NumberFormatException e) {
			throw new IllegalArgumentException("tcpPort must be an integer", e);
		}
	}

	static JsonObject json(State state) {
		var result = new JsonObject();
		result.addProperty("enabled", state.settings().enabled());
		result.addProperty("bindAddress", state.settings().bindAddress());
		result.addProperty("tcpPort", state.settings().tcpPort());
		result.addProperty("status", state.status().name());
		if (state.error() != null) {
			result.addProperty("error", state.error());
		}
		result.addProperty("clientCount", state.clientCount());
		var points = new JsonArray();
		for (var point : state.pointMap()) {
			var item = new JsonObject();
			item.addProperty("commonAddress", point.commonAddress());
			item.addProperty("stringKey", point.stringKey());
			item.addProperty("ioa", point.ioa());
			item.addProperty("typeId", point.typeId());
			item.addProperty("label", point.label());
			item.addProperty("unit", point.unit());
			if (point.cellIndex() != null) {
				item.addProperty("cellIndex", point.cellIndex());
			}
			points.add(item);
		}
		result.add("pointMap", points);
		return result;
	}
}
