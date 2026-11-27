package io.openems.edge.bms.endpoints.monitoring;

import java.time.Instant;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.openems.common.jsonrpc.base.GenericJsonrpcResponseSuccess;
import io.openems.edge.bms.service.auth.contracts.PlatformAuthenticationService;
import io.openems.edge.bms.service.auth.model.PlatformRole;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Filter;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Page;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Row;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.AggregateFilter;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.AggregatePage;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Aggregation;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Period;
import io.openems.edge.common.jsonapi.JsonApi;
import io.openems.edge.common.jsonapi.JsonApiBuilder;

/** Authenticated history query/detail/CSV use exactly the same selected-record source. */
@Component(property="entry=edge.websocket.root")
public final class Section14HistoryJsonApi implements JsonApi {
	public static final String LIST="bms.monitoring.measurementHistory.list",GET="bms.monitoring.measurementHistory.get",EXPORT="bms.monitoring.measurementHistory.export";
	public static final String AGGREGATE = "bms.monitoring.measurementHistory.aggregate";
	private static final Gson GSON=new GsonBuilder().serializeNulls().create();
	@Reference private PlatformAuthenticationService authentication;
	@Reference private Section14HistoryService history;
	@Override public void buildJsonApiRoutes(JsonApiBuilder builder){
		builder.handleRequest(LIST,call->{var p=call.getRequest().getParams();authorize(p);var page=this.history.list(filter(p));
			var result=new JsonObject();var values=new JsonArray();page.records().forEach(row->values.add(row(row)));result.add("records",values);result.addProperty("nextCursor",page.nextCursor());
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(),result);});
		builder.handleRequest(GET,call->{var p=call.getRequest().getParams();authorize(p);long id=positiveLong(p,"recordId");var detail=this.history.get(id);
			var result=new JsonObject();result.add("record",row(detail.record()));result.add("cells",GSON.toJsonTree(detail.cells()));result.add("usedConfig",GSON.toJsonTree(detail.usedConfig()));return new GenericJsonrpcResponseSuccess(call.getRequest().getId(),result);});
		builder.handleRequest(AGGREGATE, call -> {
			var params = call.getRequest().getParams();
			authorize(params);
			var page = this.history.aggregate(aggregateFilter(params));
			var result = new JsonObject();
			var rows = new JsonArray();
			for (var value : page.rows()) {
				var row = new JsonObject();
				row.addProperty("periodStart", value.periodStart().toString());
				row.addProperty("periodLabel", value.periodLabel());
				row.addProperty("stringKey", value.stringKey());
				row.add("values", GSON.toJsonTree(value.values()));
				row.add("counts", GSON.toJsonTree(value.counts()));
				rows.add(row);
			}
			result.add("rows", rows);
			result.addProperty("nextCursor", page.nextCursor());
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), result);
		});
		builder.handleRequest(EXPORT,call->{var p=call.getRequest().getParams();authorize(p);
			if (p.has("period") || p.has("aggregation")) {
				var request = aggregateFilter(p);
				var page = this.history.aggregate(request);
				var result = new JsonObject();
				result.addProperty("filename", "section14-aggregate-measurements.csv");
				result.addProperty("contentType", "text/csv");
				result.addProperty("content", aggregateCsv(page, request.aggregation()));
				result.addProperty("nextCursor", page.nextCursor());
				return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), result);
			}
			var page=this.history.list(filter(p));
			var result=new JsonObject();result.addProperty("filename","section14-measurements.csv");result.addProperty("contentType","text/csv");result.addProperty("content",csv(page));result.addProperty("nextCursor",page.nextCursor());
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(),result);});
	}
	private void authorize(JsonObject p){
		String token;try{token=text(p,"token");}catch(RuntimeException e){throw new SecurityException("BMS session token required");}
		if(token==null)throw new SecurityException("BMS session token required");
		var user=this.authentication.authenticateToken(token).orElseThrow(()->new SecurityException("BMS session invalid"));
		if(!(user.hasRole(PlatformRole.BMS_VIEWER)||user.hasRole(PlatformRole.BMS_OPERATOR)||user.hasRole(PlatformRole.PLATFORM_ADMIN)))throw new SecurityException("Insufficient role for history");
	}
	private static Filter filter(JsonObject p) {
		long requested=p.has("limit")?positiveLong(p,"limit"):100;
		if(requested>500)throw new IllegalArgumentException("History limit must be 1..500");
		return new Filter(text(p,"stringKey"),time(p,"from"),time(p,"to"),text(p,"reason"),text(p,"quality"),
				p.has("eventId")&&!p.get("eventId").isJsonNull()?positiveLong(p,"eventId"):null,(int)requested,text(p,"cursor"));
	}
	private static AggregateFilter aggregateFilter(JsonObject params) {
		var period = text(params, "period");
		var aggregation = text(params, "aggregation");
		if (period == null || aggregation == null) {
			throw new IllegalArgumentException("Aggregate history requires period and aggregation");
		}
		return new AggregateFilter(filter(params), Period.valueOf(period), Aggregation.valueOf(aggregation));
	}

	static String aggregateCsv(AggregatePage page, Aggregation aggregation) {
		var fields = new java.util.ArrayList<String>();
		fields.addAll(java.util.List.of("periodStart", "periodLabel", "stringKey", "aggregation"));
		for (var metric : Section14HistoryService.AGGREGATE_FIELDS) {
			fields.add(metric);
			fields.add(metric + "Count");
		}
		var output = new StringBuilder(String.join(",", fields)).append("\r\n");
		for (var row : page.rows()) {
			var values = new java.util.ArrayList<String>();
			values.add(row.periodStart().toString());
			values.add(row.periodLabel());
			values.add(row.stringKey());
			values.add(aggregation.name());
			for (var metric : Section14HistoryService.AGGREGATE_FIELDS) {
				var value = row.values().get(metric);
				values.add(value == null ? "" : value.toString());
				values.add(Long.toString(row.counts().getOrDefault(metric, 0L)));
			}
			output.append(values.stream().map(value -> {
				var safe = value.startsWith("=") || value.startsWith("+") || value.startsWith("@") ? "'" + value : value;
				return "\"" + safe.replace("\"", "\"\"") + "\"";
			}).collect(java.util.stream.Collectors.joining(","))).append("\r\n");
		}
		return output.toString();
	}

	public static JsonObject row(Row value){
		var json=GSON.toJsonTree(value.measurements()).getAsJsonObject();json.addProperty("id",value.id());json.addProperty("stringKey",value.stringKey());json.addProperty("measuredAt",value.measuredAt().toString());
		json.addProperty("availabilityWarning",value.availabilityWarning());json.addProperty("socMethod",value.socMethod());json.addProperty("sohMethod",value.sohMethod());
		json.addProperty("qualityCode",value.qualityCode());json.addProperty("coverageCount",value.coverageCount());json.addProperty("configuredCellCount",value.configuredCellCount());json.addProperty("eligibilitySource",value.eligibilitySource());
		var reasons=new JsonArray();for(var r:value.reasons()){var reason=new JsonObject();reason.addProperty("code",r.code().name());reason.addProperty("occurrenceNumber",r.occurrenceNumber());reason.addProperty("dueAt",r.dueAt()==null?null:r.dueAt().toString());reason.addProperty("thresholdValue",r.thresholdValue());reason.addProperty("observedValue",r.observedValue());reason.addProperty("referenceValue",r.referenceValue());reason.addProperty("milestoneAh",r.milestoneAh());reasons.add(reason);}json.add("reasons",reasons);return json;
	}
	static String csv(Page page) {
		var fields=new java.util.ArrayList<String>();fields.addAll(java.util.List.of("id","stringKey","measuredAt"));
		for(var component:io.openems.edge.bms.service.measurement.model.CanonicalMeasurement.Values.class.getRecordComponents())fields.add(component.getName());
		fields.addAll(java.util.List.of("qualityCode","coverageCount","configuredCellCount","eligibilitySource","availabilityWarning","socMethod","sohMethod",
				"reasonCode","reasonOccurrenceNumber","reasonDueAt","reasonThresholdValue","reasonObservedValue","reasonReferenceValue","reasonMilestoneAh"));
		var out=new StringBuilder(String.join(",",fields)).append("\r\n");
		// A relational CSV row per reason preserves distinct 10-Ah milestones on the same real observation.
		for(var value:page.records()) {
			if(value.reasons().isEmpty())throw new IllegalStateException("History record has no selection reason");
			var record=row(value);
			for(var reason:value.reasons()) {
				var reasonFields=new JsonObject();reasonFields.addProperty("reasonCode",reason.code().name());
				reasonFields.addProperty("reasonOccurrenceNumber",reason.occurrenceNumber());reasonFields.addProperty("reasonDueAt",reason.dueAt()==null?null:reason.dueAt().toString());
				reasonFields.addProperty("reasonThresholdValue",reason.thresholdValue());reasonFields.addProperty("reasonObservedValue",reason.observedValue());
				reasonFields.addProperty("reasonReferenceValue",reason.referenceValue());reasonFields.addProperty("reasonMilestoneAh",reason.milestoneAh());
				var line=new java.util.ArrayList<String>();
				for(var field:fields) {
					var item=reasonFields.has(field)?reasonFields.get(field):record.get(field);
					String text=item==null||item.isJsonNull()?"":item.getAsString();
					if(text.startsWith("=")||text.startsWith("+")||text.startsWith("@"))text="'"+text;
					line.add("\""+text.replace("\"","\"\"")+"\"");
				}
				out.append(String.join(",",line)).append("\r\n");
			}
		}
		return out.toString();
	}

	private static String text(JsonObject p,String key){if(p==null||!p.has(key)||p.get(key).isJsonNull())return null;if(!p.get(key).isJsonPrimitive()||!p.getAsJsonPrimitive(key).isString())throw new IllegalArgumentException("Invalid "+key);var v=p.get(key).getAsString().trim();if(v.isBlank())throw new IllegalArgumentException("Invalid "+key);return v;}
	private static Instant time(JsonObject p,String key){var text=text(p,key);return text==null?null:Instant.parse(text);}
	private static long positiveLong(JsonObject p,String key){if(p==null||!p.has(key)||!p.get(key).isJsonPrimitive()||!p.getAsJsonPrimitive(key).isNumber())throw new IllegalArgumentException("Invalid "+key);try{long n=p.get(key).getAsBigDecimal().longValueExact();if(n<1)throw new ArithmeticException();return n;}catch(ArithmeticException e){throw new IllegalArgumentException("Invalid "+key);}}
}
