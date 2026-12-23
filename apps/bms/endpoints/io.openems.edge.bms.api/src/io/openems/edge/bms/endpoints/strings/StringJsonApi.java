package io.openems.edge.bms.endpoints.strings;

import java.util.Base64;
import java.util.Objects;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import io.openems.common.jsonrpc.base.GenericJsonrpcResponseSuccess;
import io.openems.edge.bms.service.auth.contracts.PlatformAuthenticationService;
import io.openems.edge.bms.service.strings.contracts.StringManagementOperations;
import io.openems.edge.bms.service.strings.contracts.StringManagementOperations.Readiness;
import io.openems.edge.bms.endpoints.monitoring.BmsMonitoringJsonApi;
import io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal;
import io.openems.edge.bms.service.auth.model.PlatformRole;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.CellMeasurementQuality;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.CellMeasurements;
import io.openems.edge.bms.service.strings.model.BmsStringModels.CalculationStatus;
import io.openems.edge.bms.service.strings.model.BmsStringModels.CellData;
import io.openems.edge.bms.service.strings.model.BmsStringModels.Definition;
import io.openems.edge.bms.service.strings.model.BmsStringModels.Detail;
import io.openems.edge.bms.service.strings.model.BmsStringModels.StringData;
import io.openems.edge.common.jsonapi.JsonApi;
import io.openems.edge.common.jsonapi.JsonApiBuilder;

/** Canonical authenticated API for string lifecycle, readiness and live data. */
@Component(name = "io.openems.edge.bms.platform.strings.StringJsonApi", property = "entry=edge.websocket.root")
public class StringJsonApi implements JsonApi {
	public static final String CREATE = "bms.strings.create";
	public static final String UPDATE = "bms.strings.update";
	public static final String LIST = "bms.strings.list";
	public static final String GET_DATA = "bms.strings.getData";
	public static final String DELETE = "bms.strings.delete";
	public static final String READINESS = "bms.strings.readiness";

	@Reference
	private PlatformAuthenticationService authentication;
	@Reference
	private StringManagementOperations strings;

	@Override
	public void buildJsonApiRoutes(JsonApiBuilder builder) {
		builder.handleRequest(CREATE, call -> {
			var principal = this.authorize(call.getRequest().getParams(), PlatformRole.PLATFORM_ADMIN);
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(),
					detail(this.strings.create(createRequest(call.getRequest().getParams()), principal.id())));
		});
		builder.handleRequest(UPDATE, call -> {
			var params = call.getRequest().getParams();
			var principal = this.authorize(params, PlatformRole.PLATFORM_ADMIN);
			var version = expectedConfigVersion(params);
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(),
					detail(this.strings.update(updateRequest(params), version, principal.id())));
		});
		builder.handleRequest(LIST, call -> {
			this.authorize(call.getRequest().getParams(), PlatformRole.BMS_VIEWER);
			var array = new JsonArray();
			for (var value : this.strings.listVersioned()) {
				var json = definition(value.definition());
				if (value.configVersionId() != null) {
					json.addProperty("configVersionId", value.configVersionId().toString());
				}
				array.add(json);
			}
			var response = new JsonObject();
			response.add("strings", array);
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), response);
		});
		builder.handleRequest(GET_DATA, call -> {
			this.authorize(call.getRequest().getParams(), PlatformRole.BMS_VIEWER);
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(),
					detail(this.strings.getData(requiredInt(call.getRequest().getParams(), "stringIndex"))));
		});
		builder.handleRequest("bms.strings.exportCurrent", call -> {
			var params = call.getRequest().getParams();
			this.authorize(params, PlatformRole.BMS_VIEWER);
			var format = LiveMeasurementExport.Format.valueOf(required(params, "format"));
			var file = LiveMeasurementExport.create(this.strings.getData(requiredInt(params, "stringIndex")), format);
			var result = new JsonObject();
			result.addProperty("filename", file.filename());
			result.addProperty("mediaType", file.mediaType());
			result.addProperty("contentBase64", Base64.getEncoder().encodeToString(file.content()));
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), result);
		});
		builder.handleRequest(DELETE, call -> {
			var params = call.getRequest().getParams();
			var principal = this.authorize(params, PlatformRole.PLATFORM_ADMIN);
			this.strings.delete(requiredInt(params, "stringIndex"), principal.id());
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId());
		});
		builder.handleRequest("bms.strings.runtimeHealth", call -> {
			var params = call.getRequest().getParams();
			this.authorize(params, PlatformRole.BMS_VIEWER);
			var health = this.strings.runtimeHealth(requiredInt(params, "stringIndex"));
			var response = new JsonObject();
			response.add("health", new com.google.gson.GsonBuilder().serializeNulls().create().toJsonTree(health));
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), response);
		});
		builder.handleRequest(READINESS, call -> {
			this.authorize(call.getRequest().getParams(), PlatformRole.BMS_VIEWER);
			var trace = this.strings.readiness(requiredInt(call.getRequest().getParams(), "stringIndex"));
			var response = new JsonObject();
			response.add("trace", trace == null ? JsonNull.INSTANCE : readiness(trace));
			return new GenericJsonrpcResponseSuccess(call.getRequest().getId(), response);
		});
	}

	private AuthenticatedPrincipal authorize(JsonObject params, PlatformRole role) {
		var principal = this.authentication.authenticateToken(required(params, "token"))
				.orElseThrow(() -> new SecurityException("Session is invalid or expired"));
		if (!principal.hasRole(role)) throw new SecurityException("Insufficient role for BMS operation");
		return principal;
	}

	private static Long expectedConfigVersion(JsonObject params) {
		var version = params.get("expectedConfigVersionId");
		if (version == null || version.isJsonNull()) {
			return null;
		}
		try {
			if (version.isJsonPrimitive() && version.getAsString().matches("[1-9][0-9]*")) {
				return Long.parseLong(version.getAsString());
			}
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("expectedConfigVersionId is outside the supported range", e);
		}
		throw new IllegalArgumentException("expectedConfigVersionId must be a positive whole number");
	}

	private static Definition createRequest(JsonObject params) {
		var stringIndex = requiredPositiveStringIndex(params);
		return request(params, stringIndex, "str" + stringIndex);
	}

	private Definition updateRequest(JsonObject params) throws Exception {
		int index = requiredPositiveStringIndex(params);
		var resolved = params.deepCopy();
		if (!params.has("floatVoltageToleranceV") || !params.has("boostVoltageToleranceV")) {
			var previous = this.strings.list().stream().filter(value -> value.stringIndex() == index).findFirst()
					.orElseThrow(() -> new IllegalArgumentException("Unknown string index " + index));
			if (!params.has("floatVoltageToleranceV")) resolved.addProperty("floatVoltageToleranceV", previous.floatVoltageToleranceV());
			if (!params.has("boostVoltageToleranceV")) resolved.addProperty("boostVoltageToleranceV", previous.boostVoltageToleranceV());
		}
		return request(resolved, index, required(params, "stringName"));
	}

	private static Definition request(JsonObject params, int stringIndex, String stringName) {
		return new Definition(stringIndex, stringName,
				requiredCellQuantity(params), optional(params, "cellBrand"), optional(params, "cellModel"),
				number(params, "ratedCapacity", 0), number(params, "cutoffVoltage", 0),
				number(params, "floatVoltage", 0), number(params, "boostVoltage", 0), number(params, "rNew", 1450),
				0, 0, 0, 0,
				required(params, "serialPortId"), optionalInt(params, "startTaUnitId", 1),
				io.openems.edge.bms.service.strings.model.SocCheckpointPolicy.parse(optional(params, "socCheckpointPolicy")),
				params.has("dischargeCurrentDirection")
						? io.openems.edge.bms.service.discharge.model.DischargeCurrentDirection.parse(required(params, "dischargeCurrentDirection")) : null,
				voltageTolerance(params, "floatVoltageToleranceV"), voltageTolerance(params, "boostVoltageToleranceV"),
				optionalNominalCellVoltage(params), optionalRatedVoltage(params), optionalTcCurrentOffsetRaw(params));
	}

	private static JsonObject detail(Detail value) {
		var json = definition(value.definition());
		json.addProperty("active", value.active());
		json.addProperty("statusMessage", value.statusMessage());
		var frame = value.monitoring();
		var status = value.calculationStatus();
		var sourceSequence = status.snapshotSequence();
		var sourceTimestamp = status.snapshotTimestamp();
		var measurementFrame = frame != null && value.definition().id().equals(frame.stringKey())
				&& sourceSequence != null && sourceSequence == frame.sourceSequence()
				&& sourceTimestamp != null && frame.capturedAt() != null
				&& sourceTimestamp == frame.capturedAt().toEpochMilli()
				&& !frame.stale() && !status.snapshotStale() ? frame : null;
		json.add("stringData", stringData(value.stringData(), measurementFrame));
		var cells = new JsonArray();
		value.cellsData().forEach(cell -> cells.add(cell(cell)));
		json.add("cellsData", cells);
		json.add("calculationStatus", calculationStatus(status));
		if (frame == null) {
			json.add("monitoring", JsonNull.INSTANCE);
		} else {
			// getData already exposes every cell and string measurement above. Keep the
			// operational metadata without serializing 110 cell rows twice.
			var monitoring = BmsMonitoringJsonApi.frame(frame);
			monitoring.remove("measurements");
			monitoring.remove("cells");
			json.add("monitoring", monitoring);
		}
		return json;
	}

	private static JsonObject definition(Definition value) {
		var json = new JsonObject();
		json.addProperty("id", value.id());
		json.addProperty("stringIndex", value.stringIndex());
		json.addProperty("stringName", value.stringName());
		json.addProperty("cellQty", value.cellQty());
		json.addProperty("cellBrand", value.cellBrand());
		json.addProperty("cellModel", value.cellModel());
		json.addProperty("ratedCapacity", value.ratedCapacity());
		add(json, "nominalCellVoltageV", value.nominalCellVoltageV());
		add(json, "ratedVoltageV", value.ratedVoltageV());
		add(json, "chargeCurrentLimitA", value.chargeCurrentLimitA());
		json.addProperty("cutoffVoltage", value.cutoffVoltage());
		json.addProperty("floatVoltage", value.floatVoltage());
		json.addProperty("boostVoltage", value.boostVoltage());
		json.addProperty("floatVoltageToleranceV", value.floatVoltageToleranceV());
		json.addProperty("boostVoltageToleranceV", value.boostVoltageToleranceV());
		json.addProperty("rNew", value.rNew());
		json.addProperty("serialPortId", value.bridgeId());
		json.addProperty("startTaUnitId", value.startTaUnitId());
		json.addProperty("socCheckpointPolicy", value.socCheckpointPolicy().name());
		json.addProperty("dischargeCurrentDirection", "NEGATIVE");
		add(json, "tcCurrentOffsetA", value.tcCurrentOffsetRaw() == null
				? null : java.math.BigDecimal.valueOf(value.tcCurrentOffsetRaw(), 1));
		return json;
	}

	private static JsonObject stringData(StringData value, BmsMonitoringSnapshot frame) {
		var json = new JsonObject();
		var measurements = frame == null ? null : frame.string();
		add(json, "ambientTemperature", value.ambientTemperature()); add(json, "stringCurrent", value.stringCurrent());
		add(json, "tcCurrentA", value.tcCurrentA());
		add(json, "batteryPowerW", measurements == null ? null : measurements.batteryPowerW());
		add(json, "remainingDischargeHours", measurements == null ? null : measurements.remainingDischargeHours());
		add(json, "averageCellSohPct", frame == null ? null : averageCellSoh(frame));
		add(json, "minimumCellSohPct", measurements == null ? null : measurements.minimumCellSohPct());
		add(json, "stringSoC", value.stringSoC()); add(json, "stringSoH", value.stringSoH());
		add(json, "stringVoltage", value.stringVoltage()); add(json, "midpointVoltage", value.midpointVoltage());
		add(json, "midpointLeftVoltage", value.midpointVoltage());
		add(json, "midpointRightVoltage", difference(value.stringVoltage(), value.midpointVoltage()));
		add(json, "avgVoltage", value.avgVoltage()); add(json, "avgTemperature", value.avgTemperature());
		add(json, "avgResistance", value.avgResistance()); add(json, "maxVoltage", value.maxVoltage());
		add(json, "maxVoltageCellIndex", value.maxVoltageCellIndex()); add(json, "minVoltage", value.minVoltage());
		add(json, "minVoltageCellIndex", value.minVoltageCellIndex()); add(json, "maxTemperature", value.maxTemperature());
		add(json, "maxTemperatureCellIndex", value.maxTemperatureCellIndex()); add(json, "minTemperature", value.minTemperature());
		add(json, "minTemperatureCellIndex", value.minTemperatureCellIndex()); add(json, "maxResistance", value.maxResistance());
		add(json, "maxResistanceCellIndex", value.maxResistanceCellIndex()); add(json, "minResistance", value.minResistance());
		add(json, "minResistanceCellIndex", value.minResistanceCellIndex());
		json.add("socEstimator", estimator(value.socEstimator()));
		json.add("sohEstimator", estimator(value.sohEstimator()));
		return json;
	}

	private static Double averageCellSoh(BmsMonitoringSnapshot frame) {
		var average = frame.cells().values().stream()
				.filter(cell -> cell.quality() == CellMeasurementQuality.FRESH)
				.map(CellMeasurements::sohPct)
				.filter(Objects::nonNull)
				.mapToDouble(Double::doubleValue)
				.filter(Double::isFinite)
				.average();
		return average.isPresent() ? average.getAsDouble() : null;
	}

	private static Double difference(Double total, Double left) {
		if (total == null || left == null || !Double.isFinite(total) || !Double.isFinite(left)) return null;
		var right = total - left;
		return Double.isFinite(right) ? right : null;
	}

	private static JsonObject calculationStatus(CalculationStatus value) {
		var json = new JsonObject();
		json.addProperty("calculatorAvailable", value.calculatorAvailable());
		json.addProperty("calculatedSocCellCount", value.calculatedSocCellCount());
		json.addProperty("calculatedSohCellCount", value.calculatedSohCellCount());
		add(json, "cutoffVoltage", value.cutoffVoltage()); add(json, "floatVoltage", value.floatVoltage());
		add(json, "ratedResistanceUohm", value.ratedResistanceUohm()); add(json, "snapshotSequence", value.snapshotSequence());
		add(json, "snapshotTimestamp", value.snapshotTimestamp()); add(json, "snapshotAgeMs", value.snapshotAgeMs());
		json.addProperty("consecutiveSnapshotFailures", value.consecutiveSnapshotFailures());
		json.addProperty("snapshotStale", value.snapshotStale());
		json.add("unavailableTaCellIds", integers(value.unavailableTaCellIds()));
		if (value.error() == null) json.add("error", JsonNull.INSTANCE); else json.addProperty("error", value.error());
		if (value.stringWarning() == null) json.add("stringWarning", JsonNull.INSTANCE); else json.addProperty("stringWarning", value.stringWarning());
		return json;
	}

	private static JsonObject cell(CellData value) {
		var json = new JsonObject();
		json.addProperty("cellId", value.cellId()); add(json, "voltage", value.voltage());
		add(json, "temperature", value.temperature()); add(json, "internalResistance", value.internalResistance());
		add(json, "soc", value.soc()); add(json, "soh", value.soh()); add(json, "ir", value.ir());
		if (value.availabilityWarning() == null) json.add("availabilityWarning", JsonNull.INSTANCE); else json.addProperty("availabilityWarning", value.availabilityWarning());
		add(json, "measuredAtEpochMs", value.measuredAtEpochMs());
		add(json, "ageMs", value.ageMs());
		json.addProperty("quality", value.quality());
		json.add("socEstimator", estimator(value.socEstimator()));
		json.add("sohEstimator", estimator(value.sohEstimator()));
		return json;
	}

	private static JsonObject estimator(io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.EstimatorProvenance value) {
		if (value == null) return null;
		var json = new JsonObject();
		add(json, "method", value.method());
		add(json, "state", value.state());
		json.addProperty("quality", value.quality().name());
		add(json, "note", value.note());
		return json;
	}

	private static JsonObject readiness(Readiness value) {
		var json = new JsonObject();
		json.addProperty("operationId", value.operationId()); json.addProperty("stringIndex", value.stringIndex());
		json.addProperty("generation", value.generation()); json.addProperty("operation", value.operation());
		json.addProperty("expectedCellCount", value.expectedCellCount()); json.addProperty("bridgeId", value.bridgeId());
		json.addProperty("startedAt", value.startedAt()); add(json, "configAdminCompletedAt", value.configAdminCompletedAt());
		add(json, "componentsAvailableAt", value.componentsAvailableAt()); add(json, "firstTaReadAt", value.firstTaReadAt());
		add(json, "firstTcReadAt", value.firstTcReadAt()); add(json, "completeReadAt", value.completeReadAt());
		add(json, "calculatorSnapshotAt", value.calculatorSnapshotAt()); json.addProperty("complete", value.complete());
		json.addProperty("tcState", value.tcState()); json.addProperty("calculatorFailureCount", value.calculatorFailureCount());
		json.addProperty("observedFailureCount", value.observedFailureCount()); json.addProperty("restartCount", value.restartCount());
		json.add("successfulTaIds", integers(value.successfulTaIds())); json.add("pendingTaIds", integers(value.pendingTaIds()));
		json.add("failedTaIds", integers(value.failedTaIds()));
		return json;
	}

	private static JsonArray integers(java.util.List<Integer> values) {
		var json = new JsonArray();
		values.forEach(json::add);
		return json;
	}

	private static void add(JsonObject object, String property, Number value) {
		if (value == null) object.add(property, JsonNull.INSTANCE); else object.addProperty(property, value);
	}
	private static void add(JsonObject object, String property, String value) {
		if (value == null) object.add(property, JsonNull.INSTANCE); else object.addProperty(property, value);
	}
	private static String required(JsonObject params, String property) {
		var value = optional(params, property);
		if (value.isBlank()) throw new IllegalArgumentException("Missing " + property);
		return value;
	}
	private static String optional(JsonObject params, String property) {
		return !params.has(property) || params.get(property).isJsonNull() ? "" : params.get(property).getAsString();
	}
	private static int requiredInt(JsonObject params, String property) {
		if (!params.has(property)) throw new IllegalArgumentException("Missing " + property);
		return params.get(property).getAsInt();
	}
	private static int requiredCellQuantity(JsonObject params) {
		var value = params.get("cellQty");
		if (value == null || value.isJsonNull()) {
			throw new IllegalArgumentException("Missing cellQty");
		}
		if (!value.isJsonPrimitive()) {
			throw new IllegalArgumentException("Cell quantity must be a whole number");
		}
		try {
			return value.getAsBigDecimal().intValueExact();
		} catch (ArithmeticException | NumberFormatException e) {
			throw new IllegalArgumentException("Cell quantity must be a whole number", e);
		}
	}
	private static int requiredPositiveStringIndex(JsonObject params) {
		if (!params.has("stringIndex") || params.get("stringIndex").isJsonNull()) {
			throw new IllegalArgumentException("Missing stringIndex");
		}
		try {
			var value = params.get("stringIndex").getAsBigDecimal().intValueExact();
			if (value < 1) throw new IllegalArgumentException("stringIndex must be a positive whole number");
			return value;
		} catch (ArithmeticException | NumberFormatException | UnsupportedOperationException e) {
			throw new IllegalArgumentException("stringIndex must be a positive whole number", e);
		}
	}
	private static int optionalInt(JsonObject params, String property, int fallback) {
		return !params.has(property) || params.get(property).isJsonNull() ? fallback : params.get(property).getAsInt();
	}
	private static Integer optionalTcCurrentOffsetRaw(JsonObject params) {
		var field = params.get("tcCurrentOffsetA");
		if (field == null) {
			return null;
		}
		try {
			if (field.isJsonPrimitive() && field.getAsJsonPrimitive().isNumber()) {
				return field.getAsBigDecimal().movePointRight(1).intValueExact();
			}
		} catch (ArithmeticException | NumberFormatException ignored) {
			// Reject values that cannot be represented as whole deciamperes.
		}
		throw new IllegalArgumentException("tcCurrentOffsetA must be a number in 0.1 A steps");
	}

	private static Double optionalNominalCellVoltage(JsonObject params) {
		var field = params.get("nominalCellVoltageV");
		if (field == null || field.isJsonNull()) return null;
		try {
			if (field.isJsonPrimitive() && field.getAsJsonPrimitive().isNumber()) {
				var value = field.getAsBigDecimal();
				if (value.compareTo(java.math.BigDecimal.valueOf(1.2)) == 0
						|| value.compareTo(java.math.BigDecimal.valueOf(2)) == 0) {
					return value.doubleValue();
				}
			}
		} catch (NumberFormatException ignored) {
			// A nominal voltage must be an exact numeric choice.
		}
		throw new IllegalArgumentException("nominalCellVoltageV must be 1.2 or 2 V");
	}

	private static Integer optionalRatedVoltage(JsonObject params) {
		var field = params.get("ratedVoltageV");
		if (field == null || field.isJsonNull()) return null;
		try {
			if (field.isJsonPrimitive() && field.getAsJsonPrimitive().isNumber()) {
				return field.getAsBigDecimal().intValueExact();
			}
		} catch (ArithmeticException | NumberFormatException ignored) {
			// Reject fractional and out-of-range values instead of truncating.
		}
		throw new IllegalArgumentException("ratedVoltageV must be 110 or 220 V");
	}

	private static double voltageTolerance(JsonObject params, String property) {
		if (!params.has(property)) return 0.10;
		if (params.get(property).isJsonNull()) throw new IllegalArgumentException(property + " must be a finite non-negative number");
		double value = params.get(property).getAsDouble();
		if (!Double.isFinite(value) || value < 0) throw new IllegalArgumentException(property + " must be a finite non-negative number");
		return value;
	}

	private static double number(JsonObject params, String property, double fallback) {
		return !params.has(property) || params.get(property).isJsonNull() ? fallback : params.get(property).getAsDouble();
	}
}
