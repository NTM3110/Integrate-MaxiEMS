package io.openems.edge.bms.endpoints.monitoring;

import static org.junit.Assert.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verifyZeroInteractions;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.Test;

import com.google.gson.JsonObject;

import io.openems.common.jsonrpc.base.GenericJsonrpcRequest;
import io.openems.common.jsonrpc.base.JsonrpcRequest;
import io.openems.common.jsonrpc.base.JsonrpcResponse;
import io.openems.edge.bms.service.auth.contracts.PlatformAuthenticationService;
import io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal;
import io.openems.edge.bms.service.auth.model.PlatformRole;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Detail;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Filter;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Page;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Row;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.AggregateFilter;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.AggregatePage;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.AggregateRow;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Aggregation;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Period;
import io.openems.edge.bms.service.history.model.Section14Selection.Code;
import io.openems.edge.bms.service.history.model.Section14Selection.Reason;
import io.openems.edge.bms.service.measurement.model.CanonicalMeasurement;
import io.openems.edge.common.jsonapi.Call;
import io.openems.edge.common.jsonapi.JsonApiBuilder;

public class Section14HistoryJsonApiTest {
    @Test
    public void aggregateRoutesAuthenticateBeforeParsingAndKeepComputedValuesAndCounts() throws Exception {
        var history = mock(Section14HistoryService.class);
        var auth = mock(PlatformAuthenticationService.class);
        when(auth.authenticateToken("viewer")).thenReturn(Optional.of(new AuthenticatedPrincipal(
                UUID.randomUUID(), "viewer", "Viewer", Set.of(PlatformRole.BMS_VIEWER))));
        var api = new Section14HistoryJsonApi();
        set(api, "history", history);
        set(api, "authentication", auth);
        var routes = new JsonApiBuilder();
        api.buildJsonApiRoutes(routes);
        var query = new JsonObject();
        query.addProperty("period", "invalid");
        var denied = call(routes, Section14HistoryJsonApi.AGGREGATE, query);
        assertTrue(denied.has("error"));
        assertTrue(denied.getAsJsonObject("error").get("message").getAsString().contains("session"));
		verifyZeroInteractions(history);
        query.addProperty("token", "viewer");
        query.addProperty("period", "MONTH");
        query.addProperty("aggregation", "AVERAGE");
        query.addProperty("stringKey", "str1");
        query.addProperty("quality", "FRESH");
        query.addProperty("limit", 1);
        var filter = new AggregateFilter(new Filter("str1", null, null, null, "FRESH", null, 1, null), Period.MONTH, Aggregation.AVERAGE);
        var values = new java.util.LinkedHashMap<String, Double>();
        var counts = new java.util.LinkedHashMap<String, Long>();
        for (var key : Section14HistoryService.AGGREGATE_FIELDS) {
            values.put(key, null);
            counts.put(key, 0L);
        }
        values.put("batteryVoltageV", 0.0);
        counts.put("batteryVoltageV", 2L);
        var row = new AggregateRow(Instant.parse("2026-10-31T17:00:00Z"), "11/2026", "str1", values, counts);
        when(history.aggregate(filter)).thenReturn(new AggregatePage(List.of(row), "next-group"));
        var result = call(routes, Section14HistoryJsonApi.AGGREGATE, query).getAsJsonObject("result");
        var record = result.getAsJsonArray("rows").get(0).getAsJsonObject();
        assertEquals("2026-10-31T17:00:00Z", record.get("periodStart").getAsString());
        assertEquals(17, record.getAsJsonObject("values").size());
        assertEquals(0, record.getAsJsonObject("values").get("batteryVoltageV").getAsDouble(), 0);
        assertTrue(record.getAsJsonObject("values").get("batteryCurrentA").isJsonNull());
        assertEquals(2, record.getAsJsonObject("counts").get("batteryVoltageV").getAsLong());
        assertEquals("next-group", result.get("nextCursor").getAsString());
        var exported = call(routes, Section14HistoryJsonApi.EXPORT, query).getAsJsonObject("result");
        assertEquals("section14-aggregate-measurements.csv", exported.get("filename").getAsString());
        assertTrue(exported.get("content").getAsString().contains("\"11/2026\",\"str1\",\"AVERAGE\",\"0.0\",\"2\""));
        assertEquals("next-group", exported.get("nextCursor").getAsString());
        query.addProperty("period", "WEEK");
        assertTrue(call(routes, Section14HistoryJsonApi.AGGREGATE, query).has("error"));
        query.addProperty("period", "MONTH");
        query.addProperty("aggregation", "SUM");
        assertTrue(call(routes, Section14HistoryJsonApi.EXPORT, query).has("error"));
        query.remove("aggregation");
        assertTrue(call(routes, Section14HistoryJsonApi.EXPORT, query).has("error"));
    }

    @Test
    public void historyRoutesKeepTheAppliedFiltersAndReportTheSettingsUsed() throws Exception {
        var measuredAt = Instant.parse("2026-11-13T02:30:00Z");
        var values = new CanonicalMeasurement.Values(45., 22.5, 20., 900., null, 1.875, 1.875, 1.875,
                1000., 1000., 25., 25., 25., 70., 20., null, null, 1, 1, 1, 1, null, 24);
        var row = new Row(7, "str1", measuredAt, values, "FRESH", 24, 24, "CURRENT_INFERRED", List.of(
                new Reason(Code.PERIODIC_30M, 1, measuredAt, null, null, null, null),
                new Reason(Code.VOLTAGE_OUTSIDE_FLOAT_BAND, 1, measuredAt, 45.9, 45., 54., null)));
        var history = mock(Section14HistoryService.class);
        var filter = new Filter("str1", measuredAt.minusSeconds(60), measuredAt, "VOLTAGE_OUTSIDE_FLOAT_BAND",
                "FRESH", null, 50, null);
        when(history.list(filter)).thenReturn(new Page(List.of(row), null));
        when(history.get(7)).thenReturn(new Detail(row, List.of(), Map.of("rated_resistance_uohm", 500)));
        var auth = mock(PlatformAuthenticationService.class);
        when(auth.authenticateToken("viewer")).thenReturn(Optional.of(new AuthenticatedPrincipal(
                UUID.randomUUID(), "viewer", "Viewer", Set.of(PlatformRole.BMS_VIEWER))));
        var api = new Section14HistoryJsonApi();
        set(api, "history", history);
        set(api, "authentication", auth);
        var routes = new JsonApiBuilder();
        api.buildJsonApiRoutes(routes);

        var query = new JsonObject();
        query.addProperty("stringKey", filter.stringKey());
        query.addProperty("from", filter.from().toString());
        query.addProperty("to", filter.to().toString());
        query.addProperty("reason", filter.reason());
        query.addProperty("quality", filter.quality());
        query.addProperty("limit", filter.limit());
        assertTrue(call(routes, Section14HistoryJsonApi.EXPORT, query).has("error"));
        query.addProperty("token", "viewer");
        var listed = call(routes, Section14HistoryJsonApi.LIST, query).getAsJsonObject("result")
                .getAsJsonArray("records");
        assertEquals(1, listed.size());
        var entry = listed.get(0).getAsJsonObject();
        assertEquals(7, entry.get("id").getAsLong());
        assertEquals(2, entry.getAsJsonArray("reasons").size());
        var download = call(routes, Section14HistoryJsonApi.EXPORT, query).getAsJsonObject("result");
        var csv = download.get("content").getAsString();
        assertTrue(csv.contains("\"7\",\"str1\",\"2026-11-13T02:30:00Z\""));
        assertTrue(csv.contains("\"PERIODIC_30M\""));
        assertTrue(csv.contains("\"VOLTAGE_OUTSIDE_FLOAT_BAND\""));

        var selected = new JsonObject();
        selected.addProperty("token", "viewer");
        selected.addProperty("recordId", 7);
        var details = call(routes, Section14HistoryJsonApi.GET, selected).getAsJsonObject("result");
        assertEquals(entry, details.getAsJsonObject("record"));
        assertEquals(500, details.getAsJsonObject("usedConfig").get("rated_resistance_uohm").getAsInt());
        assertEquals(0, details.getAsJsonArray("cells").size());
    }

    @Test public void csvPreservesMultipleMilestonesAndReasonFactsWithoutJsonCells(){
        var values=new CanonicalMeasurement.Values(240.,120.,10.,2400.,null,2.1,2.3,2.2,1800.,1700.,25.,27.,26.,70.,10.,90.,80.,1,2,2,2,1,2);
        var reasons=List.of(new Reason(Code.DISCHARGE_10AH,1,Instant.EPOCH,15.,16.,150.,10.),
                new Reason(Code.DISCHARGE_10AH,2,Instant.EPOCH.plusSeconds(1),15.,17.,150.,20.));
        var row=new Section14HistoryService.Row(1,"str1",Instant.EPOCH,values,"FRESH",2,2,"CURRENT_INFERRED",reasons);
        var csv=Section14HistoryJsonApi.csv(new Section14HistoryService.Page(List.of(row),null));
        var lines=csv.split("\\r?\\n");assertEquals(3,lines.length);
        assertTrue(lines[0].contains("reasonOccurrenceNumber"));assertTrue(lines[0].contains("reasonMilestoneAh"));
        assertTrue(lines[1].contains("\"DISCHARGE_10AH\",\"1\",\"1970-01-01T00:00:00Z\",\"15.0\",\"16.0\",\"150.0\",\"10.0\""));
        assertTrue(lines[2].contains("\"DISCHARGE_10AH\",\"2\",\"1970-01-01T00:00:01Z\",\"15.0\",\"17.0\",\"150.0\",\"20.0\""));
        assertFalse(csv.contains("{\""));
    }
    @Test public void historySerializesActualAvailabilityAndComputationMethodsInRowsAndCsv(){
        var values=new CanonicalMeasurement.Values(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,0);
        var reasons=List.of(new Reason(Code.DISCHARGE_TEST_RESULT,1,null,null,null,null,null));
        var record=new Section14HistoryService.Row(1,"str1",Instant.EPOCH,values,"PARTIAL",0,110,null,reasons,
                "SECTION14_TEST_SOH_UNAVAILABLE",null,"DISCHARGE_TEST_CAPACITY");
        var json=Section14HistoryJsonApi.row(record);
        assertEquals("SECTION14_TEST_SOH_UNAVAILABLE",json.get("availabilityWarning").getAsString());
        assertEquals("DISCHARGE_TEST_CAPACITY",json.get("sohMethod").getAsString());assertTrue(json.get("socMethod").isJsonNull());
        var csv=Section14HistoryJsonApi.csv(new Section14HistoryService.Page(List.of(record),null));
        assertTrue(csv.contains("availabilityWarning,socMethod,sohMethod"));
        assertTrue(csv.contains("SECTION14_TEST_SOH_UNAVAILABLE"));assertTrue(csv.contains("DISCHARGE_TEST_CAPACITY"));
        assertTrue(json.get("minimumCellSohPct").isJsonNull());
    }

    private static JsonObject call(JsonApiBuilder routes, String method, JsonObject params) throws Exception {
        var call = new Call<JsonrpcRequest, JsonrpcResponse>(new GenericJsonrpcRequest(method, params));
        routes.handle(call);
        return call.getResponse().toJsonObject();
    }

    private static void set(Section14HistoryJsonApi api, String name, Object value) throws Exception {
        var field = Section14HistoryJsonApi.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(api, value);
    }
}
