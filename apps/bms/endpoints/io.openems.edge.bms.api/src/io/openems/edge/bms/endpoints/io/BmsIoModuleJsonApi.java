package io.openems.edge.bms.endpoints.io;

import java.util.ArrayList;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import com.google.gson.*;
import io.openems.common.jsonrpc.base.GenericJsonrpcResponseSuccess;
import io.openems.edge.common.jsonapi.JsonApi;
import io.openems.edge.common.jsonapi.JsonApiBuilder;
import io.openems.edge.bms.service.auth.contracts.PlatformAuthenticationService;
import io.openems.edge.bms.service.auth.model.PlatformRole;
import io.openems.edge.bms.service.io.contracts.BmsIoModuleService;
import io.openems.edge.bms.service.io.model.IoModuleModels.*;

/** Typed authenticated surface; physical register addresses are never accepted from clients. */
@Component(name="io.openems.edge.bms.api.io.BmsIoModuleJsonApi",property="entry=edge.websocket.root")
public class BmsIoModuleJsonApi implements JsonApi {
	private static final Gson JSON=new GsonBuilder().serializeNulls().create();
	@Reference private PlatformAuthenticationService authentication;
	@Reference private BmsIoModuleService service;
	@Override public void buildJsonApiRoutes(JsonApiBuilder builder) {
		for(var action:new String[]{"get","save","setMode","setOutput","testConnection","saveConnection","saveControl","saveSerial"}) {
			builder.handleRequest("bms.ioModule."+action,call->new GenericJsonrpcResponseSuccess(call.getRequest().getId(),
					handle(action,call.getRequest().getParams())));
		}
	}
	JsonObject handle(String action,JsonObject params) throws Exception {
		authorize(params,!"get".equals(action));
		Envelope result;
		switch(action) {
		case "get" -> result=service.get();
		case "testConnection" -> result=service.testConnection(integer(params,"expectedVersion"));
		case "saveConnection" -> {
			if(!params.has("connection")||!params.get("connection").isJsonObject())throw new IllegalArgumentException("Connection settings are required");
			var c=params.getAsJsonObject("connection");result=service.saveConnection(integer(params,"expectedVersion"),new Connection(bool(c,"enabled"),string(c,"portName"),(int)integer(c,"unitId")));
		}
		case "saveControl" -> result=service.saveControl(integer(params,"expectedVersion"),Mode.valueOf(string(params,"mode")),integer(params,"expectedModeVersion"),slots(params));
		case "saveSerial" -> result=service.saveSerial(integer(params,"expectedVersion"),new SerialSettings(string(params,"portId"),(int)integer(params,"baudRate"),(int)integer(params,"dataBits"),string(params,"parity"),string(params,"stopBits")));
		case "save" -> {
			long version=integer(params,"expectedVersion");
			boolean hasMode=params.has("mode"),hasModeVersion=params.has("expectedModeVersion");
			if(hasMode!=hasModeVersion)throw new IllegalArgumentException("Mode and expectedModeVersion must be supplied together");
			Mode mode=hasMode?Mode.valueOf(string(params,"mode")):null;
			long modeVersion=hasMode?integer(params,"expectedModeVersion"):0;
			if(!params.has("config")||!params.get("config").isJsonObject())throw new IllegalArgumentException("Configuration is required");
			var c=params.getAsJsonObject("config");var slots=slots(c);
			var config=new Config(version,bool(c,"enabled"),string(c,"portName"),(int)integer(c,"baudRate"),
					(int)integer(c,"dataBits"),string(c,"parity"),string(c,"stopBits"),(int)integer(c,"unitId"),slots);
			result=hasMode?service.save(version,config,mode,modeVersion):service.save(version,config);
		}
		case "setMode" -> result=service.setMode(Mode.valueOf(string(params,"mode")),integer(params,"expectedModeVersion"));
		case "setOutput" -> result=service.setOutput((int)integer(params,"channel"),bool(params,"value"),integer(params,"expectedModeVersion"));
		default -> throw new IllegalArgumentException("Unknown I/O module operation");
		}
		var response=JSON.toJsonTree(result).getAsJsonObject();
		if("setOutput".equals(action))response.addProperty("accepted",true);
		return response;
	}
	private static java.util.List<Slot> slots(JsonObject c) {
		var result=new ArrayList<Slot>();if(!c.has("slots")||!c.get("slots").isJsonArray())throw new IllegalArgumentException("String slots are required");
		for(var value:c.getAsJsonArray("slots")) {
			if(!value.isJsonObject())throw new IllegalArgumentException("Invalid string slot");var s=value.getAsJsonObject();
			String key=!s.has("stringKey")||s.get("stringKey").isJsonNull()?null:string(s,"stringKey");var alarms=new ArrayList<String>();
			if(!s.has("dataAlarmTypes")||!s.get("dataAlarmTypes").isJsonArray())throw new IllegalArgumentException("Data alarm selection is required");
			for(var a:s.getAsJsonArray("dataAlarmTypes")){if(!a.isJsonPrimitive()||!a.getAsJsonPrimitive().isString())throw new IllegalArgumentException("Invalid alarm type");alarms.add(a.getAsString());}
			result.add(new Slot(key,alarms));
		}return java.util.List.copyOf(result);
	}
	private void authorize(JsonObject p,boolean admin) {
		var principal=authentication.authenticateToken(stringToken(p)).orElseThrow(()->new SecurityException("BMS session is invalid or expired"));
		if(admin&&!principal.hasRole(PlatformRole.PLATFORM_ADMIN))throw new SecurityException("Administrator permission is required");
	}
	private static String stringToken(JsonObject p) {try{return string(p,"token");}catch(IllegalArgumentException e){throw new SecurityException("BMS session is invalid or expired");}}
	private static String string(JsonObject p,String name) {
		if(!p.has(name)||!p.get(name).isJsonPrimitive()||!p.getAsJsonPrimitive(name).isString())throw new IllegalArgumentException("Invalid "+name);
		return p.get(name).getAsString();
	}
	private static boolean bool(JsonObject p,String name) {
		if(!p.has(name)||!p.get(name).isJsonPrimitive()||!p.getAsJsonPrimitive(name).isBoolean())throw new IllegalArgumentException("Invalid "+name);
		return p.get(name).getAsBoolean();
	}
	private static long integer(JsonObject p,String name) {
		try {
			if(!p.has(name)||!p.get(name).isJsonPrimitive()||!p.getAsJsonPrimitive(name).isNumber())throw new IllegalArgumentException("Invalid "+name);
			long n=p.get(name).getAsBigDecimal().longValueExact();
			if(n<0||n>Integer.MAX_VALUE)throw new IllegalArgumentException("Invalid "+name);return n;
		}catch(ArithmeticException e){throw new IllegalArgumentException("Invalid "+name);}
	}
}
