package io.openems.edge.bms.service.maintenance.implement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import io.openems.common.exceptions.OpenemsException;
import io.openems.edge.bms.service.modbus.contracts.BmsModbusServerService;
import io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.RuntimeState;
import io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.ServerState;
import io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.Transport;
import io.openems.edge.bridge.modbus.api.BridgeModbusSerial;
import io.openems.edge.common.component.ComponentManager;
import io.openems.edge.common.startstop.StartStop;

public class IrScanResultsTest {
	@Test
	public void separatesIntermittentTaFromTaMissingInEveryLoop() {
		var results = new IrScanResults(1, 3, 2);
		results.success(1);
		results.success(2);
		results.failure(3);
		results.finishLoop(1, List.of(1, 2), List.of(3));
		assertEquals(List.of(), results.missingIds());

		results.failure(1);
		results.success(2);
		results.failure(3);
		results.finishLoop(2, List.of(2), List.of(1, 3));

		assertEquals(List.of(1, 2), results.activeIds());
		assertEquals(List.of(1), results.intermittentIds());
		assertEquals(List.of(3), results.missingIds());
		assertEquals(List.of(1, 3), results.results().get(1).missingIds());
	}

	@Test
	public void repeatedScanReadsEveryTaInEveryLoopAndKeepsPassFailures() {
		var service = new BmsMaintenanceServiceImpl();
		var reads = new AtomicInteger();
		service.scanRepeated(1, 2, 2, id -> {
			int call = reads.incrementAndGet();
			if (id == 2 || call == 3) throw new IOException("timeout");
			return 1;
		});
		var status = service.status();
		assertEquals(4, reads.get());
		assertEquals(List.of(1), status.activeIds());
		assertEquals(List.of(2), status.missingIds());
		assertEquals(List.of(1), status.intermittentIds());
		assertEquals(List.of(1, 2), status.scanResults().get(1).missingIds());
	}

	@Test
	public void rejectsScanLoopCountOutsideBoundedRange() {
		var service = new BmsMaintenanceServiceImpl();
		assertThrows(OpenemsException.class, () -> service.scanIr(1, 1, 2, 0));
		assertThrows(OpenemsException.class, () -> service.scanIr(1, 1, 2, 11));
		assertThrows(OpenemsException.class, () -> service.scanIr("modbus3", 1, 2, 1));
		assertThrows(OpenemsException.class, () -> service.scanIr("modbus0", 1, 2, 1, 20_001, 100));
		assertThrows(OpenemsException.class, () -> service.scanIr("modbus0", 1, 2, 1, 20, 9));
	}

	@Test
	public void stopsOneSessionAndRestoresOnlyItsBridge() throws Exception {
		var service = new BmsMaintenanceServiceImpl();
		var firstPaused = new CountDownLatch(1);
		var secondPaused = new CountDownLatch(1);
		var firstRelease = new CountDownLatch(1);
		var secondRelease = new CountDownLatch(1);
		var firstRestored = new CountDownLatch(1);
		var secondRestored = new CountDownLatch(1);
		var first = bridge("/dev/maintenance-test-1", firstPaused, firstRelease, firstRestored);
		var second = bridge("/dev/maintenance-test-2", secondPaused, secondRelease, secondRestored);
		var manager = proxy(ComponentManager.class, (self, method, args) ->
				"modbus1".equals(args[0]) ? second : first);
		var server = proxy(BmsModbusServerService.class, (self, method, args) ->
				new ServerState(false, Transport.TCP, 1, "0.0.0.0", 1502, null,
						RuntimeState.DISABLED, null, List.of()));
		setReference(service, "componentManager", manager);
		setReference(service, "modbusServer", server);
		try {
			service.scanIr(1, "modbus0", 1, 1, 1, 0, 100);
			assertTrue(firstPaused.await(3, TimeUnit.SECONDS));
			assertThrows(OpenemsException.class, () -> service.activateIr(2, "modbus0", 1, 1));
			assertThrows(OpenemsException.class, () -> service.activateIr(2, "modbus2", 1, 1));
			service.activateIr(2, "modbus1", 1, 1);
			assertTrue(secondPaused.await(3, TimeUnit.SECONDS));
			assertEquals("stopping", service.stop(1).state());
			assertThrows(OpenemsException.class, () -> service.activateIr(1, "modbus0", 1, 1));
			firstRelease.countDown();
			assertTrue(firstRestored.await(3, TimeUnit.SECONDS));
			assertTrue(service.status(2).running());
			assertEquals("running", service.status(2).state());
			assertEquals(1L, secondRestored.getCount());
			service.stop(2);
			secondRelease.countDown();
			assertTrue(secondRestored.await(3, TimeUnit.SECONDS));

			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
			while ((service.status(1).running() || service.status(2).running()) && System.nanoTime() < deadline) {
				Thread.sleep(5);
			}
			assertFalse(service.status(1).running());
			assertFalse(service.status(2).running());
			assertEquals("stopped", service.status(1).state());
			assertEquals("stopped", service.status(2).state());
		} finally {
			service.stop(1);
			service.stop(2);
			firstRelease.countDown();
			secondRelease.countDown();
			var deactivate = BmsMaintenanceServiceImpl.class.getDeclaredMethod("deactivate");
			deactivate.setAccessible(true);
			deactivate.invoke(service);
		}
	}

	private static BridgeModbusSerial bridge(String port, CountDownLatch paused, CountDownLatch release,
			CountDownLatch restored) {
		return proxy(BridgeModbusSerial.class, (self, method, args) -> switch (method.getName()) {
		case "getPortName" -> port;
		case "getStartStop" -> StartStop.START;
		case "setStartStop" -> {
			if (args[0] == StartStop.STOP) {
				paused.countDown();
				assertTrue(release.await(5, TimeUnit.SECONDS));
			} else {
				restored.countDown();
			}
			yield null;
		}
		default -> throw new UnsupportedOperationException(method.getName());
		});
	}

	private static <T> T proxy(Class<T> type, InvocationHandler handler) {
		return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, handler));
	}

	private static void setReference(BmsMaintenanceServiceImpl service, String name, Object value) throws Exception {
		var field = BmsMaintenanceServiceImpl.class.getDeclaredField(name);
		field.setAccessible(true);
		field.set(service, value);
	}

	@Test
	public void moduleRestIsAddedAfterFailureInScanLoop() {
		var service = new BmsMaintenanceServiceImpl();
		var firstStarted = new AtomicLong();
		var secondStarted = new AtomicLong();
		service.scanRepeated(1, 2, 1, id -> {
			if (id == 1) {
				firstStarted.set(System.nanoTime());
				Thread.sleep(50);
				throw new IOException("timeout");
			}
			secondStarted.set(System.nanoTime());
			return 1;
		}, 100);
		assertTrue(TimeUnit.NANOSECONDS.toMillis(secondStarted.get() - firstStarted.get()) >= 135);
	}
}
