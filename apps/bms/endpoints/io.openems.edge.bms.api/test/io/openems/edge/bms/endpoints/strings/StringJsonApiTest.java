package io.openems.edge.bms.endpoints.strings;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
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
import io.openems.edge.bms.service.strings.contracts.StringManagementOperations;
import io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal;
import io.openems.edge.bms.service.auth.model.PlatformRole;
import io.openems.edge.bms.service.monitoring.model.BmsCurrentDirectionMapping;
import io.openems.edge.bms.service.strings.model.BmsStringModels.CalculationStatus;
import io.openems.edge.bms.service.strings.model.BmsStringModels.CellData;
import io.openems.edge.bms.service.strings.model.BmsStringModels.Definition;
import io.openems.edge.bms.service.strings.model.BmsStringModels.Detail;
import io.openems.edge.bms.service.strings.model.BmsStringModels.StringData;
import io.openems.edge.bms.service.strings.model.SocCheckpointPolicy;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.EstimatorProvenance;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.EstimatorQuality;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.EstimatorReferenceIdentity;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.CurrentQuality;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.CellMeasurementQuality;
import io.openems.edge.common.jsonapi.Call;
import io.openems.edge.common.jsonapi.JsonApiBuilder;

public class StringJsonApiTest {

	@Test
	public void runtimeHealthIsIndependentFromLifecycleTraceAndRequiresAuthentication() throws Exception {
		var operations = new Operations();
		var routes = new JsonApiBuilder();
		api(Set.of(PlatformRole.BMS_VIEWER), operations).buildJsonApiRoutes(routes);
		var health = call(routes,"bms.strings.runtimeHealth",indexParams()).getAsJsonObject("result").getAsJsonObject("health");
		assertTrue(health.get("componentsReady").getAsBoolean());
		assertEquals(110,health.get("expectedCellCount").getAsInt());
		assertEquals(0,health.get("availableTaCount").getAsInt());
		assertEquals("UNAVAILABLE",health.get("tcDataState").getAsString());
		var denied = new JsonApiBuilder(); api(null, operations).buildJsonApiRoutes(denied);
		assertErrorContains(call(denied,"bms.strings.runtimeHealth",tokenParams()),"Session is invalid or expired");
	}

	@Test
	public void configurationVersionRoundTripsWithoutLosingPrecisionAndUsesTheAuthenticatedActor() throws Exception {
		var operations = new Operations();
		operations.version = 9_007_199_254_740_993L;
		var routes = new JsonApiBuilder();
		api(Set.of(PlatformRole.PLATFORM_ADMIN), operations).buildJsonApiRoutes(routes);
		var list = call(routes, StringJsonApi.LIST, tokenParams());
		var row = list.getAsJsonObject("result").getAsJsonArray("strings").get(0).getAsJsonObject();
		assertTrue(row.get("configVersionId").getAsJsonPrimitive().isString());
		assertEquals("9007199254740993", row.get("configVersionId").getAsString());

		var update = mutationParams(true);
		update.addProperty("expectedConfigVersionId", row.get("configVersionId").getAsString());
		update.addProperty("actor", UUID.randomUUID().toString());
		assertTrue(call(routes, StringJsonApi.UPDATE, update).has("result"));
		assertEquals(operations.version, operations.expectedVersion);
		assertEquals(Authentication.USER_ID, operations.actor);

		update.addProperty("expectedConfigVersionId", "1.5");
		assertErrorContains(call(routes, StringJsonApi.UPDATE, update), "positive whole number");
		assertEquals(1, operations.updates);
	}

	@Test
	public void voltageToleranceInputsRoundTripAndOldUpdatePreservesCustomTolerances() throws Exception {
		var operations = new Operations();
		var api = api(Set.of(PlatformRole.PLATFORM_ADMIN), operations);
		var routes = new JsonApiBuilder(); api.buildJsonApiRoutes(routes);
		var create = mutationParams(false);
		create.addProperty("floatVoltageToleranceV", 0.08);
		create.addProperty("boostVoltageToleranceV", 0.12);
		assertTrue(call(routes, StringJsonApi.CREATE, create).has("result"));
		assertEquals(0.08, operations.lastCreate.floatVoltageToleranceV(), 0);
		assertEquals(0.12, operations.lastCreate.boostVoltageToleranceV(), 0);
		operations.listed = operations.lastCreate;
		assertTrue(call(routes, StringJsonApi.UPDATE, mutationParams(true)).has("result"));
		assertEquals(0.08, operations.lastUpdate.floatVoltageToleranceV(), 0);
		assertEquals(0.12, operations.lastUpdate.boostVoltageToleranceV(), 0);
		var result = call(routes,StringJsonApi.LIST,tokenParams()).getAsJsonObject("result").getAsJsonArray("strings").get(0).getAsJsonObject();
		assertEquals(0.08,result.get("floatVoltageToleranceV").getAsDouble(),0);
		assertEquals(0.12,result.get("boostVoltageToleranceV").getAsDouble(),0);
		call(routes,StringJsonApi.CREATE,mutationParams(false));
		assertEquals(0.1, operations.lastCreate.floatVoltageToleranceV(),0);
	}

	@Test
	public void nominalVoltagesAndDerivedChargingLimitRoundTrip() throws Exception {
		var operations = new Operations();
		var routes = new JsonApiBuilder();
		api(Set.of(PlatformRole.PLATFORM_ADMIN), operations).buildJsonApiRoutes(routes);
		var request = mutationParams(false);
		request.addProperty("cellQty", 168);
		request.addProperty("nominalCellVoltageV", 1.2);
		request.addProperty("ratedVoltageV", 220);
		request.addProperty("ratedCapacity", 125);
		request.addProperty("chargeCurrentLimitA", 50);
		assertTrue(call(routes, StringJsonApi.CREATE, request).has("result"));
		assertEquals(168, operations.lastCreate.cellQty());
		assertEquals(1.2, operations.lastCreate.nominalCellVoltageV(), 0);
		assertEquals(Integer.valueOf(220), operations.lastCreate.ratedVoltageV());
		operations.listed = operations.lastCreate;
		var result = call(routes, StringJsonApi.LIST, tokenParams()).getAsJsonObject("result")
				.getAsJsonArray("strings").get(0).getAsJsonObject();
		assertEquals(168, result.get("cellQty").getAsInt());
		assertEquals(1.2, result.get("nominalCellVoltageV").getAsDouble(), 0);
		assertEquals(220, result.get("ratedVoltageV").getAsInt());
		assertEquals(12.5, result.get("chargeCurrentLimitA").getAsDouble(), 0);
	}

	@Test
	public void cellQuantityRejectsFractionalAndOverflowingInputsBeforeMutation() throws Exception {
		var operations = new Operations();
		var routes = new JsonApiBuilder();
		api(Set.of(PlatformRole.PLATFORM_ADMIN), operations).buildJsonApiRoutes(routes);
		for (var method : List.of(StringJsonApi.CREATE, StringJsonApi.UPDATE)) {
			var request = mutationParams(StringJsonApi.UPDATE.equals(method));
			request.addProperty("cellQty", 168.5);
			assertErrorContains(call(routes, method, request), "Cell quantity must be a whole number");
			request.addProperty("cellQty", 4_294_967_464L);
			assertErrorContains(call(routes, method, request), "Cell quantity must be a whole number");
		}
		assertEquals(0, operations.creates);
		assertEquals(0, operations.updates);

		var update = mutationParams(true);
		update.addProperty("cellQty", "168");
		assertTrue(call(routes, StringJsonApi.UPDATE, update).has("result"));
		assertEquals(168, operations.lastUpdate.cellQty());
	}

	@Test
	public void invalidOrPartialNominalVoltagePairIsRejectedBeforeMutation() throws Exception {
		var operations = new Operations();
		var routes = new JsonApiBuilder();
		api(Set.of(PlatformRole.PLATFORM_ADMIN), operations).buildJsonApiRoutes(routes);
		var request = mutationParams(false);
		request.addProperty("nominalCellVoltageV", 2);
		assertErrorContains(call(routes, StringJsonApi.CREATE, request), "Select both");
		request.addProperty("ratedVoltageV", 110.5);
		assertErrorContains(call(routes, StringJsonApi.CREATE, request), "110 or 220");
		request.addProperty("ratedVoltageV", 110);
		request.addProperty("nominalCellVoltageV", 1.3);
		assertErrorContains(call(routes, StringJsonApi.CREATE, request), "1.2 or 2");
		assertEquals(0, operations.creates);
	}

	@Test
	public void invalidVoltageTolerancesAreRejectedBeforeMutation() throws Exception {
		var operations = new Operations();
		var routes = new JsonApiBuilder();
		api(Set.of(PlatformRole.PLATFORM_ADMIN), operations).buildJsonApiRoutes(routes);
		for (double invalid : new double[] {-0.1, Double.NaN, Double.POSITIVE_INFINITY}) {
			var params = mutationParams(false);
			params.addProperty("floatVoltageToleranceV", invalid);
			assertErrorContains(call(routes,StringJsonApi.CREATE,params),"finite non-negative");
		}
		assertEquals(0,operations.creates);
	}

	@Test
	public void viewerCanReadButOnlyOperatorCanMutate() throws Exception {
		var viewerOperations = new Operations();
		var viewer = api(Set.of(PlatformRole.BMS_VIEWER), viewerOperations);
		invokeAuthorize(viewer, PlatformRole.BMS_VIEWER);
		assertDenied(viewer, PlatformRole.PLATFORM_ADMIN);
		var viewerRoutes = new JsonApiBuilder();
		viewer.buildJsonApiRoutes(viewerRoutes);
		assertTrue(call(viewerRoutes, StringJsonApi.LIST, tokenParams()).has("result"));
		assertTrue(call(viewerRoutes, StringJsonApi.GET_DATA, indexParams()).has("result"));
		assertTrue(call(viewerRoutes, StringJsonApi.READINESS, indexParams()).has("result"));
		assertInsufficientRole(call(viewerRoutes, StringJsonApi.CREATE, mutationParams(false)));
		assertInsufficientRole(call(viewerRoutes, StringJsonApi.UPDATE, mutationParams(true)));
		assertInsufficientRole(call(viewerRoutes, StringJsonApi.DELETE, indexParams()));
		assertEquals(0, viewerOperations.creates);
		assertEquals(0, viewerOperations.updates);
		assertEquals(0, viewerOperations.deletes);

		var operator = api(Set.of(PlatformRole.BMS_OPERATOR), new Operations());
		invokeAuthorize(operator, PlatformRole.BMS_VIEWER);
		assertDenied(operator, PlatformRole.PLATFORM_ADMIN);
		invokeAuthorize(api(Set.of(PlatformRole.PLATFORM_ADMIN), new Operations()), PlatformRole.PLATFORM_ADMIN);
		assertDenied(api(null, new Operations()), PlatformRole.BMS_VIEWER);
	}

	private static void assertInsufficientRole(JsonObject response) {
		assertTrue(response.getAsJsonObject("error").get("message").getAsString().contains("Insufficient role"));
	}

	@Test
	public void deleteUsesTheAuthenticatedActor() throws Exception {
		var operations = new Operations();
		var routes = new JsonApiBuilder();
		api(Set.of(PlatformRole.PLATFORM_ADMIN), operations).buildJsonApiRoutes(routes);
		var params = indexParams();
		params.addProperty("actor", UUID.randomUUID().toString());

		assertTrue(call(routes, StringJsonApi.DELETE, params).has("result"));
		assertEquals(1, operations.deletes);
		assertEquals(Authentication.USER_ID, operations.deleteActor);
	}

	@Test
	public void canonicalRoutesPreserveLiveAndReadinessShape() throws Exception {
		var operations = new Operations();
		var api = api(Set.of(PlatformRole.PLATFORM_ADMIN), operations);
		var builder = new JsonApiBuilder();
		api.buildJsonApiRoutes(builder);

		var detail = call(builder, StringJsonApi.GET_DATA, indexParams()).getAsJsonObject("result");
		assertEquals("str1", detail.get("id").getAsString());
		assertEquals("DISABLED", detail.get("socCheckpointPolicy").getAsString());
		assertEquals("NEGATIVE", detail.get("dischargeCurrentDirection").getAsString());
		assertEquals(0.1, detail.getAsJsonObject("stringData").get("stringCurrent").getAsDouble(), 0d);
		assertEquals(-0.1, detail.getAsJsonObject("stringData").get("tcCurrentA").getAsDouble(), 0d);
		assertEquals(126.2, detail.getAsJsonObject("stringData").get("midpointVoltage").getAsDouble(), 0.001);
		assertEquals(126.2, detail.getAsJsonObject("stringData").get("midpointLeftVoltage").getAsDouble(), 0.001);
		assertEquals(126.8, detail.getAsJsonObject("stringData").get("midpointRightVoltage").getAsDouble(), 0.001);
		assertEquals(7, detail.getAsJsonObject("calculationStatus").get("snapshotSequence").getAsLong());
		assertTrue(detail.get("monitoring").isJsonNull());
		assertDashboardMeasurementsUnavailable(detail.getAsJsonObject("stringData"));
		assertEquals("TA warning", detail.getAsJsonArray("cellsData").get(0).getAsJsonObject()
				.get("availabilityWarning").getAsString());
		assertEquals("RETAINED", detail.getAsJsonArray("cellsData").get(0).getAsJsonObject()
				.get("quality").getAsString());
		assertEquals(9L, detail.getAsJsonArray("cellsData").get(0).getAsJsonObject()
				.get("measuredAtEpochMs").getAsLong());
		assertEquals(1L, detail.getAsJsonArray("cellsData").get(0).getAsJsonObject().get("ageMs").getAsLong());
		assertEquals("AUTHORITATIVE_BASELINE", detail.getAsJsonObject("stringData")
				.getAsJsonObject("sohEstimator").get("method").getAsString());
		assertFalse(detail.getAsJsonArray("cellsData").get(0).getAsJsonObject().getAsJsonObject("sohEstimator").has("reference"));

		var readiness = call(builder, StringJsonApi.READINESS, indexParams()).getAsJsonObject("result")
				.getAsJsonObject("trace");
		assertTrue(readiness.get("complete").getAsBoolean());
		assertEquals("UPDATE", readiness.get("operation").getAsString());

		call(builder, StringJsonApi.CREATE, mutationParams(false));
		var update = mutationParams(true);
		update.addProperty("socCheckpointPolicy", "PERSIST_DATABASE");
		update.addProperty("dischargeCurrentDirection", "NEGATIVE");
		call(builder, StringJsonApi.UPDATE, update);
		call(builder, StringJsonApi.LIST, tokenParams());
		call(builder, StringJsonApi.DELETE, indexParams());
		assertEquals(1, operations.creates);
		assertEquals(1, operations.lastCreate.stringIndex());
		assertEquals("str1", operations.lastCreate.stringName());
		assertEquals(null, operations.lastCreate.dischargeCurrentDirection());
		assertEquals(io.openems.edge.bms.service.discharge.model.DischargeCurrentDirection.NEGATIVE, operations.lastUpdate.dischargeCurrentDirection());
		assertEquals(1, operations.updates);
		assertEquals(SocCheckpointPolicy.PERSIST_DATABASE, operations.lastUpdate.socCheckpointPolicy());
		assertEquals(1, operations.deletes);
	}

	@Test
	public void createRequiresExplicitPositiveStringIndexAndIgnoresOperatorDisplayName() throws Exception {
		var operations = new Operations();
		var api = api(Set.of(PlatformRole.PLATFORM_ADMIN), operations);
		var builder = new JsonApiBuilder();
		api.buildJsonApiRoutes(builder);

		var missing = mutationParams(false);
		missing.remove("stringIndex");
		assertErrorContains(call(builder, StringJsonApi.CREATE, missing), "Missing stringIndex");

		var zero = mutationParams(false);
		zero.addProperty("stringIndex", 0);
		assertErrorContains(call(builder, StringJsonApi.CREATE, zero), "positive whole number");

		var fractional = mutationParams(false);
		fractional.addProperty("stringIndex", 1.5);
		assertErrorContains(call(builder, StringJsonApi.CREATE, fractional), "positive whole number");

		var valid = mutationParams(false);
		valid.addProperty("stringIndex", 7);
		valid.addProperty("stringName", "operator supplied name");
		call(builder, StringJsonApi.CREATE, valid);
		assertEquals(7, operations.lastCreate.stringIndex());
		assertEquals("str7", operations.lastCreate.stringName());
	}

	@Test
	public void directionRejectsInvalidInputAndKeepsOmittedUpdateUnspecified() throws Exception {
		var operations = new Operations();
		var builder = new JsonApiBuilder();
		api(Set.of(PlatformRole.PLATFORM_ADMIN), operations).buildJsonApiRoutes(builder);
		var update = mutationParams(true);
		update.addProperty("dischargeCurrentDirection", "BACKWARDS");
		assertErrorContains(call(builder, StringJsonApi.UPDATE, update), "must be POSITIVE or NEGATIVE");
		assertEquals(0, operations.updates);
		update.remove("dischargeCurrentDirection");
		call(builder, StringJsonApi.UPDATE, update);
		assertEquals(null, operations.lastUpdate.dischargeCurrentDirection());
		update.addProperty("dischargeCurrentDirection", "POSITIVE");
		call(builder, StringJsonApi.UPDATE, update);
		assertEquals(io.openems.edge.bms.service.discharge.model.DischargeCurrentDirection.POSITIVE,
				operations.lastUpdate.dischargeCurrentDirection());
	}

	@Test
	public void stringOffsetAcceptsOnlySignedDeciampSteps() throws Exception {
		var operations = new Operations();
		var builder = new JsonApiBuilder();
		api(Set.of(PlatformRole.PLATFORM_ADMIN), operations).buildJsonApiRoutes(builder);
		var update = mutationParams(true);

		update.addProperty("tcCurrentOffsetA", -0.5);
		call(builder, StringJsonApi.UPDATE, update);
		assertEquals(Integer.valueOf(-5), operations.lastUpdate.tcCurrentOffsetRaw());

		update.addProperty("tcCurrentOffsetA", 0);
		call(builder, StringJsonApi.UPDATE, update);
		assertEquals(Integer.valueOf(0), operations.lastUpdate.tcCurrentOffsetRaw());

		update.addProperty("tcCurrentOffsetA", 0.05);
		assertErrorContains(call(builder, StringJsonApi.UPDATE, update), "0.1 A steps");
		update.addProperty("tcCurrentOffsetA", 3276.8);
		assertErrorContains(call(builder, StringJsonApi.UPDATE, update), "between -3276.7 and 3276.7 A");
		assertEquals(2, operations.updates);
	}

	private static void assertErrorContains(JsonObject response, String expected) {
		assertTrue(response.getAsJsonObject("error").get("message").getAsString().contains(expected));
	}

	@Test
	public void getDataMonitoringProjectionKeepsTheCapturedFrameIdentity() throws Exception {
		var source = detail();
		var frame = monitoringFrame("str1", 7, false);
		var operations = new Operations();
		operations.data = withMonitoringFrame(source, source.calculationStatus(), frame);
		var routes = new JsonApiBuilder();
		api(Set.of(PlatformRole.BMS_VIEWER), operations).buildJsonApiRoutes(routes);
		var json = call(routes, StringJsonApi.GET_DATA, indexParams()).getAsJsonObject("result");
		var monitoring = json.getAsJsonObject("monitoring");
		assertEquals(7L, monitoring.get("sourceSequence").getAsLong());
		assertEquals(frame.sourceGeneration().toString(), monitoring.get("sourceGeneration").getAsString());
		assertEquals(7L, json.getAsJsonObject("calculationStatus").get("snapshotSequence").getAsLong());
		var stringData = json.getAsJsonObject("stringData");
		assertEquals(253d, stringData.get("stringVoltage").getAsDouble(), 0.001);
		assertEquals(-101.2, stringData.get("batteryPowerW").getAsDouble(), 0d);
		assertEquals(1.5, stringData.get("remainingDischargeHours").getAsDouble(), 0d);
		assertEquals(90d, stringData.get("stringSoH").getAsDouble(), 0d);
		assertEquals(87d, stringData.get("averageCellSohPct").getAsDouble(), 0d);
		assertEquals(82.5, stringData.get("minimumCellSohPct").getAsDouble(), 0d);
		assertTrue(!monitoring.has("measurements"));
		assertTrue(!monitoring.has("cells"));
		assertTrue(!monitoring.has("calculationSnapshot"));
		var evaluations = monitoring.getAsJsonObject("cellResistanceEvaluations");
		assertEquals("AVAILABLE", monitoring.getAsJsonObject("alarmEvaluations").get("CELL_RESISTANCE").getAsString());
		assertEquals("AVAILABLE", evaluations.get("1").getAsString());
		assertEquals("INVALID", evaluations.get("2").getAsString());
	}

	@Test
	public void getDataSuppressesMeasurementsFromStaleOrUnmatchedMonitoringFrames() throws Exception {
		var source = detail();
		var operations = new Operations();
		var routes = new JsonApiBuilder();
		api(Set.of(PlatformRole.BMS_VIEWER), operations).buildJsonApiRoutes(routes);

		for (var frame : List.of(monitoringFrame("str1", 7, true),
				monitoringFrame("str2", 7, false), monitoringFrame("str1", 6, false))) {
			operations.data = withMonitoringFrame(source, source.calculationStatus(), frame);
			var json = call(routes, StringJsonApi.GET_DATA, indexParams()).getAsJsonObject("result");
			assertDashboardMeasurementsUnavailable(json.getAsJsonObject("stringData"));
		}

		var frame = monitoringFrame("str1", 7, false);
		for (var status : List.of(
				new CalculationStatus(true, 0, 0, null, null, null, null, 7L, 10L, 0, true, 60_000L, List.of(), null),
				new CalculationStatus(true, 0, 0, null, null, null, null, 7L, 11L, 0, false, 0L, List.of(), null),
				new CalculationStatus(false, 0, 0, null, null, null, null, null, null, 0, false, null, List.of(), null))) {
			operations.data = withMonitoringFrame(source, status, frame);
			var json = call(routes, StringJsonApi.GET_DATA, indexParams()).getAsJsonObject("result");
			assertDashboardMeasurementsUnavailable(json.getAsJsonObject("stringData"));
		}
	}

	private static void assertDashboardMeasurementsUnavailable(JsonObject stringData) {
		for (var field : List.of("batteryPowerW", "remainingDischargeHours",
				"averageCellSohPct", "minimumCellSohPct")) {
			assertTrue(field, stringData.has(field) && stringData.get(field).isJsonNull());
		}
	}

	private static BmsMonitoringSnapshot monitoringFrame(String key, long sequence, boolean stale) {
		return new BmsMonitoringSnapshot(key, UUID.randomUUID(), sequence, Instant.ofEpochMilli(10), 10L,
				CurrentQuality.FRESH, stale, null,
				new BmsMonitoringSnapshot.StringMeasurements(253d, 126.2, -0.4, -101.2, 0.4, null,
						null, null, null, null, null, null, null, null, 1.5, null, 82.5),
				Map.of(1, new BmsMonitoringSnapshot.CellMeasurements(1, 2.3, 500., 25., null, 82.5, null, 600.),
						2, new BmsMonitoringSnapshot.CellMeasurements(2, 2.3, 500., 25., null, 91.5, null),
						3, new BmsMonitoringSnapshot.CellMeasurements(3, 2.3, 500., 25., null, 60d,
								null, null, null, null, 9L, 1L, CellMeasurementQuality.RETAINED),
						4, new BmsMonitoringSnapshot.CellMeasurements(4, 2.3, 500., 25., null, Double.NaN, null)),
				null, null, null, BmsCurrentDirectionMapping.POSITIVE, Set.of(), 0, List.of(), null);
	}

	private static Detail withMonitoringFrame(Detail source, CalculationStatus status, BmsMonitoringSnapshot frame) {
		return new Detail(source.definition(), source.active(), source.statusMessage(),
				source.stringData(), source.cellsData(), status, frame);
	}

	private static JsonObject call(JsonApiBuilder builder, String method, JsonObject params) throws Exception {
		var call = new Call<JsonrpcRequest, JsonrpcResponse>(new GenericJsonrpcRequest(method, params));
		builder.handle(call);
		return call.getResponse().toJsonObject();
	}

	private static StringJsonApi api(Set<PlatformRole> roles, StringManagementOperations operations) throws Exception {
		var api = new StringJsonApi();
		set(api, "authentication", new Authentication(roles));
		set(api, "strings", operations);
		return api;
	}

	private static void assertDenied(StringJsonApi api, PlatformRole role) throws Exception {
		var exception = assertThrows(InvocationTargetException.class, () -> invokeAuthorize(api, role));
		assertTrue(exception.getCause() instanceof SecurityException);
	}

	private static void invokeAuthorize(StringJsonApi api, PlatformRole role) throws Exception {
		Method method = StringJsonApi.class.getDeclaredMethod("authorize", JsonObject.class, PlatformRole.class);
		method.setAccessible(true);
		method.invoke(api, tokenParams(), role);
	}

	private static void set(Object target, String name, Object value) throws Exception {
		Field field = target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		field.set(target, value);
	}

	private static JsonObject tokenParams() {
		var params = new JsonObject();
		params.addProperty("token", "valid");
		return params;
	}

	private static JsonObject indexParams() {
		var params = tokenParams();
		params.addProperty("stringIndex", 1);
		return params;
	}

	private static JsonObject mutationParams(boolean update) {
		var params = indexParams();
		if (update) params.addProperty("stringName", "String 1");
		params.addProperty("cellQty", 1);
		params.addProperty("serialPortId", "modbus0");
		return params;
	}

	private static Definition definition() {
		return new Definition(1, "String 1", 1, "Huasu", "TA", 200, 1.8, 2.3, 2.45, 1800,
				2200, 40, 1.8, 2.5, "modbus0", 1);
	}

	private static Detail detail() {
		var reference = new EstimatorReferenceIdentity(42L, 2L, 100L, 1, "curve-hash");
		var soc = new EstimatorProvenance("COULOMB_COUNT", "PUBLISHED_BASELINE",
				EstimatorQuality.AUTHORITATIVE, "published", reference);
		var soh = new EstimatorProvenance("AUTHORITATIVE_BASELINE", "PUBLISHED_BASELINE",
				EstimatorQuality.AUTHORITATIVE, "published", reference);
		return new Detail(definition(), true, "ACTIVE",
				new StringData(25d, 0.1, 99d, 90d, 253d, 126.2, 2.3, 25d, 1800d, 2.3, 1,
						2.3, 1, 25d, 1, 25d, 1, 1800, 1, 1800, 1, soc, soh, -0.1),
				List.of(new CellData(1, 2.3, 25d, 1800, 99d, 90d, 0.004, "TA warning", soc, soh,
						9L, 1L, "RETAINED")),
				new CalculationStatus(true, 1, 1, 1.8, 2.3, 1800, null, 7L, 10L, 0, false,
						5L, List.of(), null));
	}

	@Test
	public void currentExportShowsEachConfiguredCellAndKeepsTwoWorksheets() throws Exception {
		var tables = LiveMeasurementExport.tables(detail());
		assertEquals(detail().definition().cellQty() + 1, tables.cells().size());
		assertEquals(90d, tables.cells().get(1)[5]);
		assertTrue(tables.overview().stream().anyMatch(row -> "SoH (%)".equals(row[0])
				&& "90 / Cell 1".equals(row[3])));
		var workbook = new java.util.HashMap<String, String>();
		try (var zip = new java.util.zip.ZipInputStream(
				new java.io.ByteArrayInputStream(LiveMeasurementExport.spreadsheet(tables)))) {
			for (var part = zip.getNextEntry(); part != null; part = zip.getNextEntry()) {
				workbook.put(part.getName(), new String(zip.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
			}
		}
		assertTrue(workbook.get("xl/workbook.xml").contains("Tổng quan giàn"));
		assertTrue(workbook.get("xl/workbook.xml").contains("Chi tiết cell"));
		assertTrue(workbook.get("xl/worksheets/sheet2.xml").contains("SoH (%)"));
		var pdf = new String(LiveMeasurementExport.pdf(tables), java.nio.charset.StandardCharsets.US_ASCII);
		assertTrue(pdf.startsWith("%PDF-1.4"));
		assertTrue(pdf.contains("/Count 2"));
		assertTrue(pdf.contains("Resistance"));
	}

	@Test
	public void currentExportKeepsMissingCellsAndChoosesLowestCellIdForEqualMaximumSoh() {
		var base = detail();
		var config = new Definition(1, "str1", 4, "Huasu", "TA", 200, 1.8, 2.3, 2.45, 1800,
				2200, 40, 1.8, 2.5, "modbus0", 1);
		var data = new Detail(config, base.active(), base.statusMessage(), base.stringData(),
				List.of(exportCell(3, 94d, "FRESH"), exportCell(2, 99d, "UNAVAILABLE"),
						exportCell(1, 94d, "FRESH")), base.calculationStatus());
		var tables = LiveMeasurementExport.tables(data);

		assertEquals(5, tables.cells().size());
		assertEquals(2, tables.cells().get(2)[0]);
		assertNull(tables.cells().get(2)[5]);
		assertEquals("UNAVAILABLE", tables.cells().get(2)[6]);
		assertEquals(4, tables.cells().get(4)[0]);
		assertEquals("UNAVAILABLE", tables.cells().get(4)[6]);
		assertTrue(tables.overview().stream().anyMatch(row -> "SoH (%)".equals(row[0])
				&& "94 / Cell 1".equals(row[3])));
		assertTrue(tables.overview().stream().anyMatch(row -> "Quality".equals(row[0])
				&& "PARTIAL".equals(row[1])));
	}

	private static CellData exportCell(int cellId, Double soh, String quality) {
		return new CellData(cellId, 2.3, 25d, 1800, 99d, soh, null, null, null, null, 9L, 1L, quality);
	}

	private static final class Operations implements StringManagementOperations {
		private int creates;
		private int updates;
		private int deletes;
		private Definition lastUpdate;
		private Definition lastCreate;
		private Definition listed = definition();
		private Detail data = detail();
		private Long version;
		private Long expectedVersion;
		private UUID actor;
		private UUID deleteActor;

		@Override public List<VersionedDefinition> listVersioned() {
			return List.of(new VersionedDefinition(this.listed, this.version));
		}

		@Override public Detail update(Definition request, Long expectedVersion, UUID actor) {
			this.expectedVersion = expectedVersion;
			this.actor = actor;
			return this.update(request);
		}

		@Override public Detail create(Definition request) { this.creates++; this.lastCreate = request; return detail(); }
		@Override public Detail update(Definition request) { this.updates++; this.lastUpdate = request; return detail(); }
		@Override public List<Definition> list() { return List.of(this.listed); }
		@Override public Detail getData(int stringIndex) { return this.data; }
		@Override public RuntimeHealth runtimeHealth(int stringIndex) {
			return new RuntimeHealth(110,true,java.util.stream.IntStream.rangeClosed(1,110).boxed().toList(),true,0,"UNAVAILABLE",1L,100L);
		}
		@Override public Readiness readiness(int stringIndex) {
			return new Readiness("op", 1, 2, "UPDATE", 1, "modbus0", 1, 2L, 3L, 4L, 5L, 6L, 7L,
					true, List.of(1), List.of(), List.of(), "SUCCESS", 0, 0, 0);
		}
		@Override public void reconcile() { }
		@Override public void delete(int stringIndex) { this.deletes++; }

		@Override
		public void delete(int stringIndex, UUID actor) {
			this.deleteActor = actor;
			this.delete(stringIndex);
		}
	}

	private static final class Authentication implements PlatformAuthenticationService {
		private static final UUID USER_ID = UUID.fromString("3b04f795-d3b0-499b-8329-4e5728c828d3");
		private final Set<PlatformRole> roles;
		private Authentication(Set<PlatformRole> roles) { this.roles = roles; }
		@Override public Optional<Login> authenticate(String username, char[] password) { return Optional.empty(); }
		@Override public boolean isAvailable() { return true; }
		@Override public Optional<AuthenticatedPrincipal> authenticateToken(String token) {
			return this.roles == null ? Optional.empty()
					: Optional.of(new AuthenticatedPrincipal(USER_ID, "user", "BMS User", this.roles));
		}
		@Override public boolean logout(String token) { return false; }
		@Override public boolean changePassword(AuthenticatedPrincipal principal, char[] oldPassword, char[] newPassword) { return false; }
		@Override public Optional<AuthenticatedPrincipal> updateName(AuthenticatedPrincipal principal, String name) { return Optional.empty(); }
	}
}
