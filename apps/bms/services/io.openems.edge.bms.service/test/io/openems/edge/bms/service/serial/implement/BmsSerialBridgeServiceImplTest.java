package io.openems.edge.bms.service.serial.implement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Dictionary;
import java.util.Hashtable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;
import org.osgi.service.cm.Configuration;
import org.osgi.service.cm.ConfigurationAdmin;

public class BmsSerialBridgeServiceImplTest {
	@Test
	public void activeIoBindingRejectsUnsupportedFormatButNativeSerialCanUpdateSupportedFormat() throws Exception {
		var admin = mock(ConfigurationAdmin.class);
		var base = configuration("Bridge.BmsModbus.Serial", "modbus2");
		var io = configuration("BMS.IoModule.Device", "ioLonhand0");
		io.getProperties().put(SerialResourceGate.IO_OWNER, "ioLonhand0");
		io.getProperties().put("modbus.id", "modbus2");
		when(admin.listConfigurations(any())).thenAnswer(call -> {
			String filter = call.getArgument(0);
			return filter != null && filter.contains("(id=modbus2)")
					? new Configuration[] {base} : new Configuration[] {base, io};
		});
		var service = service(admin);
		assertThrows(IllegalArgumentException.class,
				() -> service.update("modbus2", "PORT3", 115200, 7, "MARK", "ONE_POINT_FIVE", null, null, null));
		org.mockito.Mockito.verify(base, org.mockito.Mockito.never()).update(any());
		var changed = service.update("modbus2", "PORT3", 19200, 8, "EVEN", "TWO", null, null, null);
		assertEquals(19200, changed.baudRate());
		assertEquals("EVEN", changed.parity());
		assertEquals("TWO", changed.stopbits());
		assertEquals(true, base.getProperties().get("enabled"));
		assertFalse(base.getProperties().get(SerialResourceGate.IO_RESERVED_BY) != null);
	}

	@Test
	public void reservedOnboardPortRemainsVisibleButRejectsSingleAndBulkTimingChanges() throws Exception {
		var admin = mock(ConfigurationAdmin.class);
		var bridges = new Configuration[] { configuration("Bridge.BmsModbus.Serial", "modbus0"),
				configuration("Bridge.BmsModbus.Serial", "modbus1"), configuration("Bridge.BmsModbus.Serial", "modbus2") };
		bridges[2].getProperties().put(SerialResourceGate.IO_RESERVED_BY, "ioLonhand0");
		bridges[2].getProperties().put("enabled", false);
		when(admin.listConfigurations(anyString())).thenAnswer(call -> {
			String filter = call.getArgument(0);
			for (int i = 0; i < bridges.length; i++) if (filter.contains("(id=modbus" + i + ")"))
				return new Configuration[] { bridges[i] };
			return bridges;
		});
		var service = service(admin);
		assertEquals(3, service.list().size());
		var single = assertThrows(IllegalStateException.class,
				() -> service.update("modbus2", "reserved", 19200, 8, "NONE", "ONE", null, null, null));
		assertTrue(single.getMessage().contains("reserved by I/O Module"));
		assertThrows(IllegalStateException.class, () -> service.updateBatchTiming(500, 20, null));
		for (var bridge : bridges) org.mockito.Mockito.verify(bridge, org.mockito.Mockito.never()).update(any());
	}

	@Test
	public void ioOwnedBridgeIsHiddenAndCannotBeEditedThroughLegacySerialApi() throws Exception {
		var admin = mock(ConfigurationAdmin.class);
		var io = configuration("Bridge.Modbus.Serial", "modbusIo0");
		io.getProperties().put(SerialResourceGate.IO_OWNER, "ioLonhand0");
		var battery = configuration("Bridge.BmsModbus.Serial", "modbus0");
		when(admin.listConfigurations(anyString())).thenAnswer(call ->
				((String) call.getArgument(0)).contains("(id=modbusIo0)")
						? new Configuration[] { io } : new Configuration[] { io, battery });
		var service = service(admin);
		assertEquals(java.util.List.of("modbus0"), service.list().stream().map(value -> value.id()).toList());
		assertThrows(IllegalStateException.class,
				() -> service.update("modbusIo0", "bypass", 19200, 8, "NONE", "ONE", null, null, null));
		org.mockito.Mockito.verify(io, org.mockito.Mockito.never()).update(any());
	}

	@Test
	public void legacyUpdateRechecksOwnershipAfterAnotherManagedClaimCompletes() throws Exception {
		var admin = mock(ConfigurationAdmin.class);
		var port = configuration("Bridge.Modbus.Serial", "modbus0");
		when(admin.listConfigurations(anyString())).thenReturn(new Configuration[] { port });
		var service = service(admin);
		var started = new CountDownLatch(1);
		var failure = new AtomicReference<Throwable>();
		var worker = new Thread(() -> {
			started.countDown();
			try {
				service.update("modbus0", "race", 19200, 8, "NONE", "ONE", null, null, null);
			} catch (Throwable error) {
				failure.set(error);
			}
		});
		synchronized (SerialResourceGate.LOCK) {
			worker.start();
			assertTrue(started.await(1, TimeUnit.SECONDS));
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
			while (worker.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.onSpinWait();
			assertEquals(Thread.State.BLOCKED, worker.getState());
			port.getProperties().put(SerialResourceGate.IO_OWNER, "ioLonhand0");
		}
		worker.join(2000);
		assertFalse(worker.isAlive());
		assertTrue(failure.get() instanceof IllegalStateException);
		org.mockito.Mockito.verify(port, org.mockito.Mockito.never()).update(any());
	}

	private static BmsSerialBridgeServiceImpl service(ConfigurationAdmin admin) throws Exception {
		var service = new BmsSerialBridgeServiceImpl();
		var field = BmsSerialBridgeServiceImpl.class.getDeclaredField("configurationAdmin");
		field.setAccessible(true);
		field.set(service, admin);
		return service;
	}

	@Test
	public void batchBridgeTimeoutRoundTripsAndLegacyBridgeRejectsIt() throws Exception {
		var admin = mock(ConfigurationAdmin.class);
		var batch = configuration("Bridge.BmsModbus.Serial", "modbus0");
		var legacy = configuration("Bridge.Modbus.Serial", "modbus1");
		when(admin.listConfigurations(anyString())).thenAnswer(call -> {
			String filter = call.getArgument(0);
			if (filter.contains("(id=modbus0)")) return new Configuration[] {batch};
			if (filter.contains("(id=modbus1)")) return new Configuration[] {legacy};
			return new Configuration[] {batch, legacy};
		});
		var service = new BmsSerialBridgeServiceImpl();
		var field = BmsSerialBridgeServiceImpl.class.getDeclaredField("configurationAdmin");
		field.setAccessible(true);
		field.set(service, admin);

		assertTrue(service.list().get(0).batchAcquisition());
		assertEquals(100, service.list().get(0).responseTimeoutMs());
		assertEquals(0, service.list().get(0).moduleRestMs());
		assertFalse(service.list().get(1).batchAcquisition());
		assertEquals("SUMMARY_AND_FAILURES", service.list().get(0).batchLogMode());
		assertEquals(750, service.update("modbus0", "BMS", 9600, 8, "NONE", "ONE", 750, 200, "ALL_CELL_RESULTS")
				.responseTimeoutMs());
		assertEquals(750, service.list().get(0).responseTimeoutMs());
		assertEquals(200, service.list().get(0).moduleRestMs());
		assertEquals("ALL_CELL_RESULTS", service.list().get(0).batchLogMode());
		assertThrows(IllegalArgumentException.class,
				() -> service.update("modbus0", "BMS", 9600, 8, "NONE", "ONE", 10_001, null, null));
		assertThrows(IllegalArgumentException.class,
				() -> service.update("modbus1", "Legacy", 9600, 8, "NONE", "ONE", 100, null, null));
		assertThrows(IllegalArgumentException.class,
				() -> service.update("modbus0", "BMS", 9600, 8, "NONE", "ONE", null, 20_001, null));
		assertEquals(20_000, service.update("modbus0", "BMS", 9600, 8, "NONE", "ONE", null, 20_000, null)
				.moduleRestMs());
		assertThrows(IllegalArgumentException.class,
				() -> service.update("modbus0", "BMS", 9600, 8, "NONE", "ONE", null, null, "VERBOSE"));
	}

	@Test
	public void batchTimingUpdatesAllThreeBridges() throws Exception {
		var admin = mock(ConfigurationAdmin.class);
		var bridges = new Configuration[] {
				configuration("Bridge.BmsModbus.Serial", "modbus0"),
				configuration("Bridge.BmsModbus.Serial", "modbus1"),
				configuration("Bridge.BmsModbus.Serial", "modbus2") };
		when(admin.listConfigurations(anyString())).thenAnswer(call -> {
			String filter = call.getArgument(0);
			for (int i = 0; i < bridges.length; i++) {
				if (filter.contains("(id=modbus" + i + ")")) return new Configuration[] {bridges[i]};
			}
			return bridges;
		});
		var service = new BmsSerialBridgeServiceImpl();
		var field = BmsSerialBridgeServiceImpl.class.getDeclaredField("configurationAdmin");
		field.setAccessible(true);
		field.set(service, admin);

		var updated = service.updateBatchTiming(100, 200, "SUMMARY_AND_FAILURES");
		assertEquals(3, updated.size());
		for (var bridge : updated) {
			assertEquals(100, bridge.responseTimeoutMs());
				assertEquals(200, bridge.moduleRestMs());
			assertEquals("SUMMARY_AND_FAILURES", bridge.batchLogMode());
		}
		assertEquals(updated, service.list());
	}

	@Test
	public void legacyBatchTimingClientWithoutLogModePreservesEachBridgeMode() throws Exception {
		var admin = mock(ConfigurationAdmin.class);
		var bridges = new Configuration[] {
				configuration("Bridge.BmsModbus.Serial", "modbus0"),
				configuration("Bridge.BmsModbus.Serial", "modbus1"),
				configuration("Bridge.BmsModbus.Serial", "modbus2") };
		when(admin.listConfigurations(anyString())).thenAnswer(call -> {
			String filter = call.getArgument(0);
			for (int i = 0; i < bridges.length; i++) {
				if (filter.contains("(id=modbus" + i + ")")) return new Configuration[] { bridges[i] };
			}
			return bridges;
		});
		var service = new BmsSerialBridgeServiceImpl();
		var field = BmsSerialBridgeServiceImpl.class.getDeclaredField("configurationAdmin");
		field.setAccessible(true);
		field.set(service, admin);

		service.update("modbus0", "modbus0", 9600, 8, "NONE", "ONE", null, null,
				"ALL_CELL_RESULTS");
		var updated = service.updateBatchTiming(250, 10, null);
		assertEquals("ALL_CELL_RESULTS", updated.get(0).batchLogMode());
		assertEquals("SUMMARY_AND_FAILURES", updated.get(1).batchLogMode());
		assertEquals("SUMMARY_AND_FAILURES", updated.get(2).batchLogMode());
	}

	@Test
	public void bulkUpdateRollsBackTimingAndLogModeWhenLaterBridgeFails() throws Exception {
		var admin = mock(ConfigurationAdmin.class);
		var bridges = new Configuration[] {
				configuration("Bridge.BmsModbus.Serial", "modbus0"),
				configuration("Bridge.BmsModbus.Serial", "modbus1"),
				configuration("Bridge.BmsModbus.Serial", "modbus2") };
		var secondUpdates = new java.util.concurrent.atomic.AtomicInteger();
		doAnswer(call -> {
			if (secondUpdates.getAndIncrement() == 0) throw new IllegalStateException("write failed");
			return null;
		}).when(bridges[1]).update(any());
		when(admin.listConfigurations(anyString())).thenAnswer(call -> {
			String filter = call.getArgument(0);
			for (int i = 0; i < bridges.length; i++) {
				if (filter.contains("(id=modbus" + i + ")")) return new Configuration[] { bridges[i] };
			}
			return bridges;
		});
		var service = new BmsSerialBridgeServiceImpl();
		var field = BmsSerialBridgeServiceImpl.class.getDeclaredField("configurationAdmin");
		field.setAccessible(true);
		field.set(service, admin);

		assertThrows(IllegalStateException.class,
				() -> service.updateBatchTiming(500, 20, "ALL_CELL_RESULTS"));
		var restored = service.list().get(0);
		assertEquals(100, restored.responseTimeoutMs());
		assertEquals(0, restored.moduleRestMs());
		assertEquals("SUMMARY_AND_FAILURES", restored.batchLogMode());
	}

	private static Configuration configuration(String factory, String id) throws Exception {
		var configuration = mock(Configuration.class);
		var values = new AtomicReference<Dictionary<String, Object>>();
		var initial = new Hashtable<String, Object>();
		initial.put("id", id);
		initial.put("alias", id);
		initial.put("enabled", true);
		initial.put("portName", "/dev/ttyS1");
		initial.put("baudRate", 9600);
		initial.put("databits", 8);
		initial.put("parity", "NONE");
		initial.put("stopbits", "ONE");
		values.set(initial);
		when(configuration.getFactoryPid()).thenReturn(factory);
		when(configuration.getProperties()).thenAnswer(call -> values.get());
		doAnswer(call -> {
			values.set(call.getArgument(0));
			return null;
		}).when(configuration).update(any());
		return configuration;
	}
}
