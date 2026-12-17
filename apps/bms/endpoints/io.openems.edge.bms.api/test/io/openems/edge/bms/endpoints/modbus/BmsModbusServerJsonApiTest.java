package io.openems.edge.bms.endpoints.modbus;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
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
import io.openems.edge.bms.service.modbus.contracts.BmsModbusServerService;
import io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.RuntimeState;
import io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.SerialPort;
import io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.ServerState;
import io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.Transport;
import io.openems.edge.common.jsonapi.Call;
import io.openems.edge.common.jsonapi.JsonApiBuilder;

public class BmsModbusServerJsonApiTest {
	@Test
	public void authenticatesBeforeParsingAndRequiresAdministratorForUpdate() throws Exception {
		var api = new BmsModbusServerJsonApi();
		var authentication = mock(PlatformAuthenticationService.class);
		var field = BmsModbusServerJsonApi.class.getDeclaredField("authentication");
		field.setAccessible(true);
		field.set(api, authentication);
		var params = new JsonObject();
		assertThrows(SecurityException.class, () -> api.authorize(params, false));
		params.addProperty("token", "token");
		when(authentication.authenticateToken("token")).thenReturn(Optional.of(principal(PlatformRole.BMS_VIEWER)));
		api.authorize(params, false);
		assertThrows(SecurityException.class, () -> api.authorize(params, true));
		when(authentication.authenticateToken("token")).thenReturn(Optional.of(principal(PlatformRole.PLATFORM_ADMIN)));
		api.authorize(params, true);
	}

	@Test
	public void tcpUpdateAcceptsOmittedBindAddress() throws Exception {
		var api = new BmsModbusServerJsonApi();
		var authentication = mock(PlatformAuthenticationService.class);
		when(authentication.authenticateToken("token"))
				.thenReturn(Optional.of(principal(PlatformRole.PLATFORM_ADMIN)));
		setReference(api, "authentication", authentication);
		var service = mock(BmsModbusServerService.class);
		setReference(api, "service", service);
		when(service.update(true, Transport.TCP, 1, null, 1502, ""))
				.thenReturn(new ServerState(true, Transport.TCP, 1, "127.0.0.1", 1502, "",
						RuntimeState.ACTIVE, null, List.of(), List.of()));

		var params = new JsonObject();
		params.addProperty("token", "token");
		params.addProperty("enabled", true);
		params.addProperty("transport", "TCP");
		params.addProperty("unitId", 1);
		params.addProperty("tcpPort", 1502);
		var builder = new JsonApiBuilder();
		api.buildJsonApiRoutes(builder);
		var call = new Call<JsonrpcRequest, JsonrpcResponse>(
				new GenericJsonrpcRequest(BmsModbusServerJsonApi.UPDATE, params));
		builder.handle(call);

		verify(service).update(true, Transport.TCP, 1, null, 1502, "");
		assertEquals("127.0.0.1", call.getResponse().toJsonObject().getAsJsonObject("result")
				.get("bindAddress").getAsString());
	}

	@Test
	public void serialResponseUsesLogicalPortsAndAuthoritativeRuntime() {
		var state = new ServerState(true, Transport.SERIAL_RTU, 7, "0.0.0.0", 1502, "modbus1", RuntimeState.ERROR,
				"Device is busy", List.of(new SerialPort("modbus1", "Port 2", "/dev/ttyS7", "9600 8N1",
						false, true, "MODBUS_SERVER", List.of())), List.of("LOW_SOC"));
		var json = BmsModbusServerJsonApi.json(state);
		assertEquals("SERIAL_RTU", json.get("transport").getAsString());
		assertEquals("ERROR", json.get("runtimeState").getAsString());
		assertEquals("0.0.0.0", json.get("bindAddress").getAsString());
		assertEquals("Device is busy", json.get("runtimeError").getAsString());
		var port = json.getAsJsonArray("ports").get(0).getAsJsonObject();
		assertEquals("Port 2", port.get("displayName").getAsString());
		assertEquals("/dev/ttyS7", port.get("portName").getAsString());
		assertTrue(port.get("selected").getAsBoolean());
		var map = json.getAsJsonObject("registerMap");
		assertEquals("LOW_SOC", json.getAsJsonArray("dataAlarmTypes").get(0).getAsString());
		assertEquals(9, map.get("version").getAsInt());
		assertEquals(4, map.get("functionCode").getAsInt());
		assertEquals(1000, map.get("stringStride").getAsInt());
		assertEquals(998, map.get("registersPerString").getAsInt());
		assertEquals(35, map.get("alarmActiveRelativeAddress").getAsInt());
		assertEquals(36, map.get("alarmValidityRelativeAddress").getAsInt());
		assertFalse(map.has("stringSiStateRelativeAddress"));
		assertFalse(map.has("stringSiValidityRelativeAddress"));
		assertEquals(39, map.get("configuredCellCountRelativeAddress").getAsInt());
		assertEquals(40, map.get("firstCellRelativeAddress").getAsInt());
		assertEquals("0x80000000", map.get("unavailableS32").getAsString());
		assertEquals(17, map.getAsJsonArray("measurements").size());
		assertEquals("Midpoint Voltage (Left)",map.getAsJsonArray("measurements").get(1).getAsJsonObject().get("label").getAsString());
		var voltage = map.getAsJsonArray("measurements").get(0).getAsJsonObject();
		assertEquals(1, voltage.get("relativeAddress").getAsInt());
		assertEquals(2, voltage.get("registerCount").getAsInt());
		assertEquals("SIGNED_32", voltage.get("type").getAsString());
		assertEquals("Battery Voltage", voltage.get("label").getAsString());
		assertEquals(100, voltage.get("scale").getAsInt());
		var current = map.getAsJsonArray("measurements").get(2).getAsJsonObject();
		assertEquals("Battery Current", current.get("label").getAsString());
		assertEquals(10, current.get("scale").getAsInt());
		assertEquals(14, map.getAsJsonArray("alarmBits").size());
		assertEquals("LOW_CELL_VOLTAGE", map.getAsJsonArray("alarmBits").get(0)
				.getAsJsonObject().get("alarmType").getAsString());
		assertFalse(map.getAsJsonArray("alarmBits").get(11).getAsJsonObject().has("alarmType"));
		assertEquals("Sensor/Module Failure", map.getAsJsonArray("alarmBits").get(11)
				.getAsJsonObject().get("label").getAsString());
		var collector = map.getAsJsonArray("alarmBits").get(12).getAsJsonObject();
		assertEquals(12, collector.get("bit").getAsInt());
		assertEquals("Collector Communication Loss", collector.get("label").getAsString());
		var selected = map.getAsJsonArray("alarmBits").get(13).getAsJsonObject();
		assertEquals(13, selected.get("bit").getAsInt());
		assertEquals("Selected Data Alarms", selected.get("label").getAsString());
	}

	private static void setReference(BmsModbusServerJsonApi api, String name, Object value) throws Exception {
		var field = BmsModbusServerJsonApi.class.getDeclaredField(name);
		field.setAccessible(true);
		field.set(api, value);
	}

	private static AuthenticatedPrincipal principal(PlatformRole role) {
		return new AuthenticatedPrincipal(UUID.randomUUID(), "user", "User", Set.of(role));
	}
}
