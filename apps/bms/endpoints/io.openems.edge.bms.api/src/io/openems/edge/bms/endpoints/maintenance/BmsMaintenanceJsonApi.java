package io.openems.edge.bms.endpoints.maintenance;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import io.openems.common.jsonrpc.base.GenericJsonrpcResponseSuccess;
import io.openems.edge.bms.service.maintenance.contracts.BmsMaintenanceService;
import io.openems.edge.bms.service.auth.contracts.PlatformAuthenticationService;
import io.openems.edge.bms.service.auth.model.PlatformRole;
import io.openems.edge.common.jsonapi.JsonApi;
import io.openems.edge.common.jsonapi.JsonApiBuilder;

/** Administrator-only BMS maintenance operations. */
@Component(name = "io.openems.edge.bms.api.maintenance.BmsMaintenanceJsonApi", property = "entry=edge.websocket.root")
public class BmsMaintenanceJsonApi implements JsonApi {
	public static final String STATUS = "bms.tools.maintenance.status";
	public static final String IR_SCAN = "bms.tools.maintenance.irScan";
	public static final String IR_ACTIVATE = "bms.tools.maintenance.irActivate";
	public static final String TC = "bms.tools.maintenance.tc";
	public static final String TC_OFFSET_GET = "bms.tools.maintenance.tcOffset.get";
	public static final String TC_OFFSET_RESET_ALL = "bms.tools.maintenance.tcOffset.resetAll";
	public static final String ADDRESS_CHANGE = "bms.tools.maintenance.addressChange";
	public static final String STOP = "bms.tools.maintenance.stop";
	public static final String WIFI = "bms.tools.maintenance.wifi";
	public static final String GPIO = "bms.tools.maintenance.gpio";
	@Reference private PlatformAuthenticationService authentication;
	@Reference private BmsMaintenanceService maintenance;
	@Override public void buildJsonApiRoutes(JsonApiBuilder builder) {
		builder.handleRequest("bms.tools.maintenance.exports.get", call -> {
			this.authorize(call.getRequest().getParams());
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), exportsJson(this.maintenance.exportRetention()));
		});
		builder.handleRequest("bms.tools.maintenance.exports.save", call -> {
			var params = call.getRequest().getParams();
			this.authorize(params);
			if (!params.has("enabled") || params.get("enabled").isJsonNull()) {
				throw new IllegalArgumentException("enabled is required");
			}
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(),
					exportsJson(this.maintenance.saveExportRetention(optionalBoolean(params, "enabled"), integer(params, "days"))));
		});
		builder.handleRequest("bms.tools.maintenance.exports.deleteExpired", call -> {
			var params = call.getRequest().getParams();
			this.authorize(params);
			if (!optionalBoolean(params, "confirmed")) throw new IllegalArgumentException("Confirm deletion first");
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), exportsJson(this.maintenance.deleteExpiredExports()));
		});
		builder.handleRequest("bms.tools.maintenance.historyRetention.get", call -> {
			this.authorize(call.getRequest().getParams());
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), historyJson(this.maintenance.historyRetention()));
		});
		builder.handleRequest("bms.tools.maintenance.historyRetention.save", call -> {
			var params = call.getRequest().getParams();
			this.authorize(params);
			if (!params.has("enabled") || params.get("enabled").isJsonNull()) {
				throw new IllegalArgumentException("enabled is required");
			}
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), historyJson(
					this.maintenance.saveHistoryRetention(optionalBoolean(params, "enabled"), integer(params, "days"))));
		});
		builder.handleRequest("bms.tools.maintenance.historyRetention.deleteExpired", call -> {
			var params = call.getRequest().getParams();
			this.authorize(params);
			if (!optionalBoolean(params, "confirmed")) throw new IllegalArgumentException("Confirm deletion first");
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(),
					historyJson(this.maintenance.deleteExpiredHistory()));
		});
		builder.handleRequest("bms.tools.maintenance.idleReturn.get", call -> {
			authenticate(call.getRequest().getParams());
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(),
					idleReturnJson(this.maintenance.idleReturnSettings()));
		});
		builder.handleRequest("bms.tools.maintenance.idleReturn.save", call -> {
			var params = call.getRequest().getParams();
			this.authorize(params);
			if (!params.has("enabled") || params.get("enabled").isJsonNull()) {
				throw new IllegalArgumentException("enabled is required");
			}
			int minutes = integer(params, "minutes");
			var settings = new BmsMaintenanceService.IdleReturnSettings(optionalBoolean(params, "enabled"), minutes);
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(),
					idleReturnJson(this.maintenance.saveIdleReturnSettings(settings)));
		});
		builder.handleRequest(STATUS, c -> { var p=c.getRequest().getParams(); this.authorize(p); return new GenericJsonrpcResponseSuccess(c.getRequest().getId(), json(p.has("session") ? this.maintenance.status(integer(p, "session")) : this.maintenance.status())); });
		builder.handleRequest(IR_SCAN, c -> { var p=c.getRequest().getParams(); this.authorize(p); return new GenericJsonrpcResponseSuccess(c.getRequest().getId(), json(this.maintenance.scanIr(p.has("session") ? integer(p, "session") : 1, required(p, "bridgeId"), integer(p, "startId"), integer(p, "endId"), p.has("loops") ? integer(p, "loops") : 1, p.has("moduleRestMs") ? integer(p, "moduleRestMs") : 0, p.has("responseTimeoutMs") ? integer(p, "responseTimeoutMs") : 200))); });
		builder.handleRequest(IR_ACTIVATE, c -> { var p=c.getRequest().getParams(); this.authorize(p); return new GenericJsonrpcResponseSuccess(c.getRequest().getId(), json(this.maintenance.activateIr(p.has("session") ? integer(p, "session") : 1, required(p, "bridgeId"), integer(p, "startId"), integer(p, "endId")))); });
		builder.handleRequest(TC, c -> { var p=c.getRequest().getParams(); this.authorize(p); return new GenericJsonrpcResponseSuccess(c.getRequest().getId(), json(this.maintenance.tcTask(required(p,"bridgeId"), required(p,"action"), p.has("value")&&!p.get("value").isJsonNull()?integer(p,"value"):null))); });
		builder.handleRequest(TC_OFFSET_GET, call -> {
			var params = call.getRequest().getParams();
			this.authorize(params);
			var result = new JsonObject();
			result.addProperty("offsetRaw", this.maintenance.tcOffsetRaw(required(params, "bridgeId")));
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), result);
		});
		builder.handleRequest(TC_OFFSET_RESET_ALL, call -> {
			var params = call.getRequest().getParams();
			this.authorize(params);
			if (!optionalBoolean(params, "confirmed")) {
				throw new IllegalArgumentException("Confirm resetting all TC current offsets first");
			}
			this.maintenance.resetAllTcOffsets();
			var result = new JsonObject();
			result.addProperty("offsetRaw", 0);
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), result);
		});
		builder.handleRequest(ADDRESS_CHANGE, c -> { var p=c.getRequest().getParams(); this.authorize(p); return new GenericJsonrpcResponseSuccess(c.getRequest().getId(), json(this.maintenance.addressChange(required(p,"bridgeId"), required(p,"moduleType"), integer(p,"oldId"), integer(p,"newId")))); });
		builder.handleRequest(STOP, c -> { var p=c.getRequest().getParams(); this.authorize(p); return new GenericJsonrpcResponseSuccess(c.getRequest().getId(), json(p.has("session") ? this.maintenance.stop(integer(p, "session")) : this.maintenance.stop())); });
		builder.handleRequest(WIFI, c -> { var p=c.getRequest().getParams(); this.authorize(p); return new GenericJsonrpcResponseSuccess(c.getRequest().getId(), parse(this.maintenance.wifi(required(p,"action"), optional(p,"ssid"), optional(p,"bssid"), optional(p,"password")))); });
		builder.handleRequest(GPIO, c -> {
			var p = c.getRequest().getParams();
			this.authorize(p);
			// The helper receives only GPIO settings. Never pass the bearer token to a
			// privileged process or echo it back in the JSON-RPC response.
			var settings = p.deepCopy();
			settings.remove("token");
			return new GenericJsonrpcResponseSuccess(c.getRequest().getId(),
					parse(this.maintenance.gpio(required(p, "action"), settings.toString())));
		});
	}
	private io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal authenticate(JsonObject params) {
		return this.authentication.authenticateToken(required(params, "token"))
				.orElseThrow(() -> new SecurityException("BMS session is invalid or expired"));
	}

	private void authorize(JsonObject params) {
		if (!authenticate(params).hasRole(PlatformRole.PLATFORM_ADMIN)) {
			throw new SecurityException("Administrator permission is required");
		}
	}

	private static JsonObject historyJson(BmsMaintenanceService.HistoryRetention settings) {
		var result = new JsonObject();
		result.addProperty("enabled", settings.enabled());
		result.addProperty("days", settings.days());
		result.addProperty("expiredCount", settings.expiredCount());
		result.addProperty("deleted", settings.deleted());
		add(result, "nextRunAt", settings.nextRunAt() == null ? null : settings.nextRunAt().toString());
		add(result, "lastRunAt", settings.lastRunAt() == null ? null : settings.lastRunAt().toString());
		return result;
	}

	private static JsonObject exportsJson(BmsMaintenanceService.ExportRetention settings) {
		var result = new JsonObject();
		result.addProperty("enabled", settings.enabled());
		result.addProperty("days", settings.days());
		result.addProperty("expiredCount", settings.expiredCount());
		add(result, "nextRunAt", settings.nextRunAt() == null ? null : settings.nextRunAt().toString());
		add(result, "lastRunAt", settings.lastRunAt() == null ? null : settings.lastRunAt().toString());
		result.addProperty("deleted", settings.deleted());
		result.addProperty("skipped", settings.skipped());
		result.addProperty("failed", settings.failed());
		var files = new JsonArray();
		for (var file : settings.files()) {
			var entry = new JsonObject();
			entry.addProperty("filename", file.filename());
			entry.addProperty("stringIndex", file.stringIndex());
			entry.addProperty("format", file.format());
			entry.addProperty("createdAt", file.createdAt().toString());
			entry.addProperty("bytes", file.bytes());
			entry.addProperty("expired", file.expired());
			files.add(entry);
		}
		result.add("files", files);
		return result;
	}

	private static JsonObject idleReturnJson(BmsMaintenanceService.IdleReturnSettings settings) {
		var result = new JsonObject();
		result.addProperty("enabled", settings.enabled());
		result.addProperty("minutes", settings.minutes());
		return result;
	}
	private static int integer(JsonObject p,String n){
		if (!p.has(n) || p.get(n).isJsonNull()) throw new IllegalArgumentException("Missing " + n);
		try {
			return p.get(n).getAsBigDecimal().intValueExact();
		} catch (RuntimeException e) {
			throw new IllegalArgumentException(n + " must be a whole number in the supported range");
		}
	}
	private static String required(JsonObject p,String n){if(!p.has(n)||p.get(n).isJsonNull()||p.get(n).getAsString().isBlank())throw new IllegalArgumentException("Missing "+n);return p.get(n).getAsString();}
	private static String optional(JsonObject p,String n){return p.has(n)&&!p.get(n).isJsonNull()?p.get(n).getAsString():null;}
	private static boolean optionalBoolean(JsonObject p, String n) {
		if (!p.has(n) || p.get(n).isJsonNull()) return false;
		if (!p.get(n).isJsonPrimitive() || !p.get(n).getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException(n + " must be a boolean");
		return p.get(n).getAsBoolean();
	}
	private static JsonObject parse(String value){try{return com.google.gson.JsonParser.parseString(value).getAsJsonObject();}catch(Exception e){var o=new JsonObject();o.addProperty("output", value);return o;}}
	private static JsonObject json(BmsMaintenanceService.TaskStatus s){var o=new JsonObject();o.addProperty("type",s.type());o.addProperty("state",s.state());o.addProperty("running",s.running());add(o,"stringIndex",s.stringIndex());add(o,"bridgeId",s.bridgeId());add(o,"serialPort",s.serialPort());add(o,"startId",s.startId());add(o,"endId",s.endId());add(o,"currentId",s.currentId());add(o,"nextId",s.nextId());add(o,"transformerRange",s.transformerRange());add(o,"transformerRangeAmps",s.transformerRangeAmps());add(o,"calibrationSigned",s.calibrationSigned());add(o,"calibrationRaw",s.calibrationRaw());add(o,"firstCurrentSignedRaw",s.firstCurrentSignedRaw());add(o,"latestCurrentRaw",s.latestCurrentRaw());add(o,"latestCurrentSignedRaw",s.latestCurrentSignedRaw());add(o,"latestCurrentAmps",s.latestCurrentAmps());add(o,"currentSampleIndex",s.currentSampleIndex());add(o,"successfulCurrentSamples",s.successfulCurrentSamples());o.addProperty("currentChanged",Boolean.TRUE.equals(s.currentChanged()));add(o,"error",s.error());add(o,"moduleType",s.moduleType());add(o,"oldId",s.oldId());add(o,"newId",s.newId());add(o,"phase",s.phase());add(o,"verification",s.verification());o.add("activeIds",array(s.activeIds()));o.add("missingIds",array(s.missingIds()));o.add("activatedIds",array(s.activatedIds()));o.add("notActivatedIds",array(s.notActivatedIds()));o.add("output",array(s.output()));add(o,"scanLoops",s.scanLoops());add(o,"currentLoop",s.currentLoop());o.add("intermittentIds",array(s.intermittentIds()));o.add("scanResults",scanResults(s.scanResults()));return o;}
	private static JsonArray scanResults(Iterable<BmsMaintenanceService.IrScanLoop> results){var array=new JsonArray();for(var result:results){var item=new JsonObject();item.addProperty("loop",result.loop());item.add("activeIds",array(result.activeIds()));item.add("missingIds",array(result.missingIds()));array.add(item);}return array;}
	private static JsonArray array(Iterable<?> v){var a=new JsonArray();for(var x:v)if(x instanceof Number n)a.add(n);else a.add(String.valueOf(x));return a;}
	private static void add(JsonObject o,String n,Number v){if(v==null)o.add(n,com.google.gson.JsonNull.INSTANCE);else o.addProperty(n,v);}
	private static void add(JsonObject o,String n,String v){if(v==null)o.add(n,com.google.gson.JsonNull.INSTANCE);else o.addProperty(n,v);}
}
