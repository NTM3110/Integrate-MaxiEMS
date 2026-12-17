package io.openems.edge.bms.service.modbus.implement;

import static io.openems.edge.bms.service.modbus.implement.BmsModbusServerServiceImpl.SERVER_FACTORY;
import static io.openems.edge.bms.service.modbus.implement.BmsModbusServerServiceImpl.SERVER_ID;
import static io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.LEGACY_FACTORY_PID;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Dictionary;
import java.util.Hashtable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;
import org.osgi.service.cm.Configuration;
import org.osgi.service.cm.ConfigurationAdmin;

import io.openems.edge.bms.service.modbus.contracts.BmsModbusServerRuntime;
import io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.RuntimeState;
import io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.Transport;
import io.openems.edge.bms.service.modbus.model.IpLiteral;
import io.openems.edge.bms.service.serial.implement.SerialResourceGate;

public class BmsModbusServerServiceImplTest {
	@Test
	public void startupMovesTypedSettingsForDefaultAndCustomComponentIds() throws Exception {
		var legacySettings = values("enabled", true, "transport", "SERIAL_RTU", "unitId", 17,
				"serialPortId", "modbus2", "portName", "/dev/ttyS9", "baudRate", 19200, "databits", 8,
				"parity", "EVEN", "stopbits", "ONE", "port", 2502, "dataAlarmMask", 64,
				"service.pid", LEGACY_FACTORY_PID + ".example", "service.factoryPid", LEGACY_FACTORY_PID,
				"service.bundleLocation", "old-location");
		var legacy = configuration(LEGACY_FACTORY_PID, legacySettings);
		var customLegacy = configuration(LEGACY_FACTORY_PID, values("id", "externalModbus", "enabled", false));
		var migrated = configuration(SERVER_FACTORY, null);
		var custom = configuration(SERVER_FACTORY, null);
		var fixture = fixture();
		when(fixture.admin.listConfigurations(factoryFilter(LEGACY_FACTORY_PID)))
				.thenReturn(new Configuration[] { legacy.configuration(), customLegacy.configuration() }, (Configuration[]) null);
		when(fixture.admin.listConfigurations(factoryFilter(SERVER_FACTORY)))
				.thenReturn(null);
		when(fixture.admin.getFactoryConfiguration(SERVER_FACTORY, SERVER_ID, "?")).thenReturn(migrated.configuration());
		when(fixture.admin.getFactoryConfiguration(SERVER_FACTORY, "externalModbus", "?")).thenReturn(custom.configuration());

		fixture.service.activate();

		var expected = copy(legacySettings);
		expected.remove("service.pid");
		expected.remove("service.factoryPid");
		expected.remove("service.bundleLocation");
		expected.put("id", SERVER_ID);
		assertEquals(expected, migrated.properties().get());
		assertEquals(customLegacy.properties().get(), custom.properties().get());
		var order = inOrder(migrated.configuration(), legacy.configuration(), custom.configuration(),
				customLegacy.configuration());
		order.verify(migrated.configuration()).update(any());
		order.verify(legacy.configuration()).delete();
		order.verify(custom.configuration()).update(any());
		order.verify(customLegacy.configuration()).delete();

		var newSettings = migrated.properties().get();
		newSettings.put("unitId", 27);
		fixture.service.activate();
		assertEquals(27, migrated.properties().get().get("unitId"));
	}

	@Test
	public void startupKeepsCurrentSettingsAndDeletesTheStaleLegacyCopy() throws Exception {
		var legacy = configuration(LEGACY_FACTORY_PID, values("id", SERVER_ID, "unitId", 17));
		var current = configuration(SERVER_FACTORY, values("id", SERVER_ID, "unitId", 27));
		var fixture = fixture();
		when(fixture.admin.listConfigurations(factoryFilter(LEGACY_FACTORY_PID)))
				.thenReturn(new Configuration[] { legacy.configuration() });
		when(fixture.admin.listConfigurations(factoryFilter(SERVER_FACTORY)))
				.thenReturn(new Configuration[] { current.configuration() });

		fixture.service.activate();

		verify(legacy.configuration()).delete();
		verify(current.configuration(), never()).update(any());
		assertEquals(27, current.properties().get().get("unitId"));
	}

	@Test
	public void failedTargetWriteLeavesTheLegacySettingsAvailableForRetry() throws Exception {
		var legacy = configuration(LEGACY_FACTORY_PID, values("id", SERVER_ID, "enabled", true));
		var migrated = configuration(SERVER_FACTORY, null);
		var fixture = fixture();
		when(fixture.admin.listConfigurations(factoryFilter(LEGACY_FACTORY_PID)))
				.thenReturn(new Configuration[] { legacy.configuration() });
		when(fixture.admin.listConfigurations(factoryFilter(SERVER_FACTORY))).thenReturn(null);
		when(fixture.admin.getFactoryConfiguration(SERVER_FACTORY, SERVER_ID, "?")).thenReturn(migrated.configuration());
		doThrow(new IOException("Cannot persist target config")).when(migrated.configuration()).update(any());

		assertThrows(IOException.class, fixture.service::activate);
		verify(legacy.configuration(), never()).delete();
	}

	@Test
	public void startupRejectsDuplicateLegacyComponentIdsBeforeCreatingAnything() throws Exception {
		var legacy = configuration(LEGACY_FACTORY_PID, values("id", SERVER_ID, "enabled", true));
		var duplicate = configuration(LEGACY_FACTORY_PID, values("enabled", false));
		var fixture = fixture();
		when(fixture.admin.listConfigurations(factoryFilter(LEGACY_FACTORY_PID)))
				.thenReturn(new Configuration[] { legacy.configuration(), duplicate.configuration() });

		assertThrows(IllegalStateException.class, fixture.service::activate);
		verify(fixture.admin, never()).getFactoryConfiguration(SERVER_FACTORY, SERVER_ID, "?");
	}

	@Test
	public void startupDoesNotOverwriteANamedConfigurationWithADifferentComponentId() throws Exception {
		var legacy = configuration(LEGACY_FACTORY_PID, values("id", SERVER_ID));
		var current = configuration(SERVER_FACTORY, values("id", "externalModbus"));
		var fixture = fixture();
		when(fixture.admin.listConfigurations(factoryFilter(LEGACY_FACTORY_PID)))
				.thenReturn(new Configuration[] { legacy.configuration() });
		when(fixture.admin.listConfigurations(factoryFilter(SERVER_FACTORY)))
				.thenReturn(new Configuration[] { current.configuration() });
		when(fixture.admin.getFactoryConfiguration(SERVER_FACTORY, SERVER_ID, "?")).thenReturn(current.configuration());

		assertThrows(IllegalStateException.class, fixture.service::activate);
		verify(current.configuration(), never()).update(any());
		verify(legacy.configuration(), never()).delete();
	}

	private static String factoryFilter(String factory) {
		return "(" + ConfigurationAdmin.SERVICE_FACTORYPID + "=" + factory + ")";
	}

	@Test
	public void persistedIoReservationIsUnavailableEvenBeforeIoDriverActivates() throws Exception {
		var server = configuration(BmsModbusServerServiceImpl.SERVER_FACTORY, values(
				"id", BmsModbusServerServiceImpl.SERVER_ID, "enabled", false, "port", 1502, "unitId", 1));
		var port = configuration(BmsModbusServerServiceImpl.BMS_SERIAL_FACTORY, bridge("modbus2", "/dev/ttyS9"));
		port.properties.get().put("enabled", false);
		port.properties.get().put(SerialResourceGate.IO_RESERVED_BY, "ioLonhand0");
		var admin = mock(ConfigurationAdmin.class);
		when(admin.listConfigurations(any())).thenAnswer(call -> {
			String filter = call.getArgument(0);
			if(filter==null)return new Configuration[]{server.configuration,port.configuration};
			if (filter.contains(BmsModbusServerServiceImpl.SERVER_FACTORY)) return new Configuration[] { server.configuration };
			if (filter.contains(BmsModbusServerServiceImpl.SERIAL_FACTORY)) return new Configuration[] { port.configuration };
			return null;
		});
		var service = new BmsModbusServerServiceImpl();
		var field = BmsModbusServerServiceImpl.class.getDeclaredField("configurationAdmin");
		field.setAccessible(true); field.set(service, admin);
		var state = service.get();
		assertFalse(state.ports().get(0).available());
		assertEquals("IO_MODULE", state.ports().get(0).owner());
		assertEquals(java.util.List.of("ioLonhand0"), state.ports().get(0).ownerIds());
		var error = assertThrows(IllegalStateException.class,
				() -> service.update(true, Transport.SERIAL_RTU, 1, "0.0.0.0", 1502, "modbus2"));
		assertTrue(error.getMessage().contains("reserved by I/O Module"));
		assertFalse(bool(server.properties.get(), "enabled"));
		assertEquals("ioLonhand0", port.properties.get().get(SerialResourceGate.IO_RESERVED_BY));
	}

	@Test
	public void enabledIoDeviceBindingIsUnavailableWithoutLegacyBaseReservation() throws Exception {
		var server=configuration(BmsModbusServerServiceImpl.SERVER_FACTORY,values("id",BmsModbusServerServiceImpl.SERVER_ID,"enabled",false,"port",1502,"unitId",1));
		var port=configuration(BmsModbusServerServiceImpl.BMS_SERIAL_FACTORY,bridge("modbus2","/dev/ttyS9"));
		var io=configuration("BMS.IoModule.Device",values("id","ioLonhand0",SerialResourceGate.IO_OWNER,"ioLonhand0","enabled",true,"modbus.id","modbus2"));
		var admin=mock(ConfigurationAdmin.class);
		when(admin.listConfigurations(any())).thenAnswer(call->{String filter=call.getArgument(0);
			if(filter==null)return new Configuration[]{server.configuration,port.configuration,io.configuration};
			if(filter.contains(BmsModbusServerServiceImpl.SERVER_FACTORY))return new Configuration[]{server.configuration};
			if(filter.contains(BmsModbusServerServiceImpl.SERIAL_FACTORY))return new Configuration[]{port.configuration};
			return null;
		});
		var service=new BmsModbusServerServiceImpl();var field=BmsModbusServerServiceImpl.class.getDeclaredField("configurationAdmin");field.setAccessible(true);field.set(service,admin);
		var state=service.get().ports().getFirst();assertFalse(state.available());assertEquals("IO_MODULE",state.owner());assertEquals(java.util.List.of("ioLonhand0"),state.ownerIds());
		assertThrows(IllegalStateException.class,()->service.update(true,Transport.SERIAL_RTU,1,"0.0.0.0",1502,"modbus2"));assertNull(port.properties.get().get(BmsModbusServerServiceImpl.RESERVED_BY));
		io.properties.get().put("enabled",false);assertTrue(service.get().ports().getFirst().available());assertEquals("NONE",service.get().ports().getFirst().owner());
	}

	@Test
	public void ioOwnerThroughSerialAliasIsUnavailableAndCannotBeReserved() throws Exception {
		var directory = Files.createTempDirectory("bms-serial-alias-");
		try {
			var actual = Files.createFile(directory.resolve("ttyUSB0"));
			var alias = Files.createSymbolicLink(directory.resolve("module-by-id"), actual);
			var server = configuration(BmsModbusServerServiceImpl.SERVER_FACTORY, values(
					"id", BmsModbusServerServiceImpl.SERVER_ID, "enabled", false, "port", 1502, "unitId", 1));
			var port = configuration(BmsModbusServerServiceImpl.SERIAL_FACTORY, bridge("modbus0", alias.toString()));
			var io = configuration(BmsModbusServerServiceImpl.SERIAL_FACTORY,
					bridge(SerialResourceGate.IO_BRIDGE_ID, actual.toString()));
			io.properties.get().put(SerialResourceGate.IO_OWNER, "ioLonhand0");
			var admin = mock(ConfigurationAdmin.class);
			when(admin.listConfigurations(any())).thenAnswer(call -> {
				String filter = call.getArgument(0);
				if(filter==null)return new Configuration[]{server.configuration,port.configuration,io.configuration};
				if (filter.contains(BmsModbusServerServiceImpl.SERVER_FACTORY)) return new Configuration[] { server.configuration };
				if (filter.contains(BmsModbusServerServiceImpl.SERIAL_FACTORY) || filter.equals("(portName=*)"))
					return new Configuration[] { port.configuration, io.configuration };
				return null;
			});
			var service = new BmsModbusServerServiceImpl();
			var field = BmsModbusServerServiceImpl.class.getDeclaredField("configurationAdmin");
			field.setAccessible(true);
			field.set(service, admin);
			var state = service.get();
			assertFalse(state.ports().get(0).available());
			assertEquals(java.util.List.of("modbusIo0"), state.ports().get(0).ownerIds());
			var failure = assertThrows(IllegalStateException.class,
					() -> service.update(true, Transport.SERIAL_RTU, 1, "0.0.0.0", 1502, "modbus0"));
			assertTrue(failure.getMessage().contains("modbusIo0"));
			assertNull(port.properties.get().get(BmsModbusServerServiceImpl.RESERVED_BY));
			assertFalse(bool(server.properties.get(), "enabled"));

			// Disabling I/O releases its physical claim but not ownership of its settings.
			io.properties.get().put("enabled", false);
			assertTrue(service.get().ports().get(0).available());
			assertEquals(Transport.SERIAL_RTU,
					service.update(true, Transport.SERIAL_RTU, 1, "0.0.0.0", 1502, "modbus0").transport());
		} finally {
			Files.deleteIfExists(directory.resolve("module-by-id"));
			Files.deleteIfExists(directory.resolve("ttyUSB0"));
			Files.deleteIfExists(directory);
		}
	}


	@Test
	public void stateListsOnlyConfiguredManagedPorts() throws Exception {
		var state = fixture(0, 1).service.get();
		assertEquals(java.util.List.of("modbus0", "modbus1"), state.ports().stream().map(port -> port.id()).toList());
	}

	@Test
	public void stateStillRejectsDuplicateConfiguredPortIds() throws Exception {
		var error = assertThrows(IllegalStateException.class, () -> fixture(0, 0).service.get());
		assertTrue(error.getMessage().contains("exactly one managed serial bridge modbus0"));
	}

	@Test
	public void duplicatePortValidationDoesNotCreateServerConfiguration() throws Exception {
		var fixture = fixture(0, 0);
		when(fixture.admin.listConfigurations("(" + ConfigurationAdmin.SERVICE_FACTORYPID + "="
				+ BmsModbusServerServiceImpl.SERVER_FACTORY + ")")).thenReturn(null);
		assertThrows(IllegalStateException.class,
				() -> fixture.service.update(true, Transport.TCP, 1, "0.0.0.0", 1502, ""));
		org.mockito.Mockito.verify(fixture.admin, org.mockito.Mockito.never()).createFactoryConfiguration(any(), any());
	}

	@Test
	public void selectingMissingSerialPortFailsAndRestoresPreviousServerState() throws Exception {
		var service = fixture(0, 1).service;
		var before = service.get();
		var error = assertThrows(IllegalStateException.class,
				() -> service.update(true, Transport.SERIAL_RTU, 1, "0.0.0.0", 1502, "modbus2"));
		assertTrue(error.getMessage().contains("exactly one managed serial bridge modbus2"));
		assertEquals(before, service.get());
	}

	@Test
	public void serialReservationIsReleasedWhenReturningToTcp() throws Exception {
		var server = configuration(BmsModbusServerServiceImpl.SERVER_FACTORY, values(
				"id", BmsModbusServerServiceImpl.SERVER_ID, "enabled", false, "port", 1502, "unitId", 1));
		var port0 = configuration(BmsModbusServerServiceImpl.SERIAL_FACTORY, bridge("modbus0", "/dev/ttyS1"));
		var port1 = configuration(BmsModbusServerServiceImpl.SERIAL_FACTORY, bridge("modbus1", "/dev/ttyS7"));
		var port2 = configuration(BmsModbusServerServiceImpl.SERIAL_FACTORY, bridge("modbus2", "/dev/ttyS9"));
		var admin = mock(ConfigurationAdmin.class);
		when(admin.listConfigurations(any())).thenAnswer(invocation -> {
			var filter = (String) invocation.getArgument(0);
			if(filter==null)return new Configuration[]{server.configuration,port0.configuration,port1.configuration,port2.configuration};
			if (filter.contains(BmsModbusServerServiceImpl.SERVER_FACTORY)) return new Configuration[] { server.configuration };
			if (filter.contains(BmsModbusServerServiceImpl.SERIAL_FACTORY)) return new Configuration[] { port0.configuration, port1.configuration, port2.configuration };
			if (filter.equals("(modbusId=*)")) return null;
			return null;
		});
		var service = new BmsModbusServerServiceImpl();
		var field = BmsModbusServerServiceImpl.class.getDeclaredField("configurationAdmin");
		field.setAccessible(true);
		field.set(service, admin);

		var serial = service.update(true, Transport.SERIAL_RTU, 7, "0.0.0.0", 1502, "modbus1");
		assertEquals(Transport.SERIAL_RTU, serial.transport());
		assertEquals("modbus1", serial.serialPortId());
		assertFalse(bool(port1.properties.get(), "enabled"));
		assertEquals(BmsModbusServerServiceImpl.SERVER_ID,
				port1.properties.get().get(BmsModbusServerServiceImpl.RESERVED_BY));
		assertTrue(bool(port1.properties.get(), BmsModbusServerServiceImpl.PREVIOUS_ENABLED));
		assertEquals(1502, ((Number) server.properties.get().get("port")).intValue());
		assertEquals("/dev/ttyS7", server.properties.get().get("portName"));

		var tcp = service.update(true, Transport.TCP, 3, "192.168.4.127", 2502, "");
		assertEquals(Transport.TCP, tcp.transport());
		assertTrue(bool(port1.properties.get(), "enabled"));
		assertNull(port1.properties.get().get(BmsModbusServerServiceImpl.RESERVED_BY));
		assertNull(port1.properties.get().get(BmsModbusServerServiceImpl.PREVIOUS_ENABLED));
		assertEquals(2502, tcp.tcpPort());
		assertEquals("192.168.4.127", tcp.bindAddress());
	}

	@Test
	public void disablesSerialWithoutPortSelectionAfterListenerStops() throws Exception {
		var service = fixture().service;
		service.update(true, Transport.SERIAL_RTU, 1, "", 0, "modbus2");
		var runtime = mock(BmsModbusServerRuntime.class);
		var closeStarted = new AtomicReference<Long>();
		when(runtime.runtimeState()).thenAnswer(ignored -> {
			var now = System.nanoTime();
			closeStarted.compareAndSet(null, now);
			return now - closeStarted.get() < TimeUnit.MILLISECONDS.toNanos(3250)
					? RuntimeState.ACTIVE : RuntimeState.DISABLED;
		});
		service.setRuntime(runtime);

		var disabled = service.update(false, Transport.SERIAL_RTU, 1, "", 0, null);
		assertFalse(disabled.enabled());
		assertEquals("", disabled.serialPortId());
		assertEquals(RuntimeState.DISABLED, disabled.runtimeState());
		assertEquals("NONE", disabled.ports().get(2).owner());
	}

	@Test
	public void alarmMappingSavePreservesSerialOwnershipAndSurvivesConnectionSave() throws Exception {
		var service = fixture().service;
		var initial = service.update(true, Transport.SERIAL_RTU, 7, "", 0, "modbus2");
		assertEquals(11, initial.dataAlarmTypes().size());

		var selection = java.util.List.of("LOW_SOC");
		var updated = service.updateAlarmMapping(selection);
		assertEquals(initial.ports(), updated.ports());
		assertEquals(initial.serialPortId(), updated.serialPortId());
		assertEquals(initial.unitId(), updated.unitId());
		assertEquals(selection, service.get().dataAlarmTypes());
		assertEquals(selection, service.update(true, Transport.TCP, 7, "0.0.0.0", 1502, "").dataAlarmTypes());
		assertThrows(IllegalArgumentException.class, () -> service.updateAlarmMapping(java.util.List.of("SENSOR_MODULE_FAILURE")));
		assertThrows(IllegalArgumentException.class, () -> service.updateAlarmMapping(java.util.List.of("LOW_SOC", "LOW_SOC")));
		assertEquals(selection, service.get().dataAlarmTypes());
		assertTrue(service.updateAlarmMapping(java.util.List.of()).dataAlarmTypes().isEmpty());
		assertTrue(service.get().dataAlarmTypes().isEmpty());
	}

	@Test
	public void enabledSerialStillRequiresPortSelection() throws Exception {
		var service = fixture().service;
		assertThrows(IllegalArgumentException.class,
				() -> service.update(true, Transport.SERIAL_RTU, 1, "", 0, null));
	}

	@Test
	public void serialRtuDoesNotRequireHiddenTcpFields() throws Exception {
		var fixture = fixture();
		var serial = fixture.service.update(true, Transport.SERIAL_RTU, 1, "", 0, "modbus0");
		assertEquals("0.0.0.0", serial.bindAddress());
		assertEquals(1502, serial.tcpPort());
		assertEquals(Transport.SERIAL_RTU, serial.transport());
	}

	@Test
	public void omittedBindAddressUsesWildcardAndPreservesExplicitAddressAcrossTransportChanges() throws Exception {
		var service = fixture().service;
		assertEquals("0.0.0.0", service.get().bindAddress());
		assertEquals("0.0.0.0", service.update(true, Transport.TCP, 1, null, 1502, "").bindAddress());

		service.update(true, Transport.TCP, 1, "127.0.0.1", 1502, "");
		assertEquals("127.0.0.1", service.update(true, Transport.SERIAL_RTU, 1, null, 1502, "modbus0").bindAddress());
		assertEquals("127.0.0.1", service.update(true, Transport.TCP, 1, null, 2502, "").bindAddress());
		assertThrows(IllegalArgumentException.class,
				() -> service.update(true, Transport.TCP, 1, "localhost", 1502, ""));
		assertEquals("127.0.0.1", service.get().bindAddress());
	}

	@Test
	public void bindAddressAcceptsIpLiteralsAndRejectsHostnames() {
		assertEquals("0.0.0.0", IpLiteral.parse("0.0.0.0").getHostAddress());
		assertTrue(IpLiteral.parse("2001:db8::1").getHostAddress().contains("2001:db8"));
		assertThrows(IllegalArgumentException.class, () -> IpLiteral.parse("localhost"));
		assertThrows(IllegalArgumentException.class, () -> IpLiteral.parse("192.168.4.999"));
	}

	private static Fixture fixture() throws Exception { return fixture(0, 1, 2); }

	private static Fixture fixture(int... configuredPorts) throws Exception {
		var server = configuration(BmsModbusServerServiceImpl.SERVER_FACTORY, values(
				"id", BmsModbusServerServiceImpl.SERVER_ID, "enabled", false, "port", 1502, "unitId", 1));
		var port0 = configuration(BmsModbusServerServiceImpl.SERIAL_FACTORY, bridge("modbus0", "/dev/ttyS1"));
		var port1 = configuration(BmsModbusServerServiceImpl.SERIAL_FACTORY, bridge("modbus1", "/dev/ttyS7"));
		var port2 = configuration(BmsModbusServerServiceImpl.SERIAL_FACTORY, bridge("modbus2", "/dev/ttyS9"));
		var allPorts = new Configuration[] {port0.configuration, port1.configuration, port2.configuration};
		var selectedPorts = java.util.Arrays.stream(configuredPorts).mapToObj(index -> allPorts[index]).toArray(Configuration[]::new);
		var admin = mock(ConfigurationAdmin.class);
		when(admin.listConfigurations(any())).thenAnswer(invocation -> {
			var filter = (String) invocation.getArgument(0);
			if(filter==null)return selectedPorts;
			if (filter.contains(BmsModbusServerServiceImpl.SERVER_FACTORY)) return new Configuration[] { server.configuration };
			if (filter.contains(BmsModbusServerServiceImpl.SERIAL_FACTORY)) return selectedPorts;
			return null;
		});
		var service = new BmsModbusServerServiceImpl();
		var field = BmsModbusServerServiceImpl.class.getDeclaredField("configurationAdmin");
		field.setAccessible(true);
		field.set(service, admin);
		return new Fixture(service, admin);
	}

	private static Entry configuration(String factory, Dictionary<String, Object> initial) throws Exception {
		var configuration = mock(Configuration.class);
		var properties = new AtomicReference<>(copy(initial));
		when(configuration.getFactoryPid()).thenReturn(factory);
		when(configuration.getProperties()).thenAnswer(ignored -> copy(properties.get()));
		doAnswer(invocation -> { properties.set(copy(invocation.getArgument(0))); return null; }).when(configuration).update(any());
		return new Entry(configuration, properties);
	}

	private static Dictionary<String, Object> bridge(String id, String path) {
		return values("id", id, "enabled", true, "portName", path, "baudRate", 9600, "databits", 8,
				"parity", "NONE", "stopbits", "ONE");
	}

	private static Dictionary<String, Object> values(Object... values) {
		Dictionary<String, Object> result = new Hashtable<>();
		for (var i = 0; i < values.length; i += 2) result.put((String) values[i], values[i + 1]);
		return result;
	}

	private static Dictionary<String, Object> copy(Dictionary<String, Object> source) {
		if (source == null) return null;
		Dictionary<String, Object> result = new Hashtable<>();
		for (var keys = source.keys(); keys.hasMoreElements();) { var key = keys.nextElement(); result.put(key, source.get(key)); }
		return result;
	}

	private static boolean bool(Dictionary<String, Object> properties, String key) {
		var value = properties.get(key);
		return value instanceof Boolean bool ? bool : Boolean.parseBoolean(String.valueOf(value));
	}

	private record Entry(Configuration configuration, AtomicReference<Dictionary<String, Object>> properties) {}
	private record Fixture(BmsModbusServerServiceImpl service, ConfigurationAdmin admin) {}
}
