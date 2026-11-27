package io.openems.edge.bms.bridge.modbus;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.withSettings;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.CompletedBatch;
import io.openems.edge.bms.bridge.modbus.api.BmsModbusAuxiliaryComponent;
import io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.WorkerMode;
import io.openems.edge.bridge.modbus.api.AbstractOpenemsModbusComponent;
import io.openems.edge.bridge.modbus.api.AbstractModbusBridge;
import io.openems.edge.bridge.modbus.api.ModbusProtocol;
import io.openems.edge.bridge.modbus.api.element.CoilElement;
import io.openems.edge.bridge.modbus.api.task.FC1ReadCoilsTask;
import io.openems.edge.bridge.modbus.api.task.Task.ExecuteState;
import io.openems.edge.common.taskmanager.Priority;
import io.openems.edge.common.test.DummyComponentContext;
import io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.Outcome;
import io.openems.edge.common.startstop.StartStop;

public class BridgeBmsModbusSerialImplTest {
	@Test
	public void markerIsVisibleOnlyAfterTheFollowingProcessImageSwitch() {
		var bridge = new BridgeBmsModbusSerialImpl();
		var batch = new CompletedBatch("generation", 1, 1000, 2000, Map.of("ta1", Outcome.SUCCESS));
		bridge.beforeProcessImage();
		bridge.acceptCompletedBatch(batch);
		bridge.afterProcessImage();
		assertNull(bridge.getCompletedBatch());
		assertFalse(bridge.acknowledgeProcessed("generation", 1));
		bridge.beforeProcessImage();
		bridge.afterProcessImage();
		assertEquals(batch, bridge.getCompletedBatch());
		assertFalse(bridge.acknowledgeProcessed("other", 1));
		assertTrue(bridge.acknowledgeProcessed("generation", 1));
	}

	@Test
	public void roleChangeClearsOldPendingAndVisibleBatteryMarkers() throws Exception {
		var bridge = new BridgeBmsModbusSerialImpl();
		lifecycle(bridge, "activate", false);
		var old = new CompletedBatch("old", 1, 1000, 1100, Map.of("ta", Outcome.SUCCESS));
		bridge.acceptCompletedBatch(old); bridge.beforeProcessImage();
		var parent = mock(AbstractOpenemsModbusComponent.class,
				withSettings().extraInterfaces(BmsModbusAuxiliaryComponent.class));
		var io = new ModbusProtocol(parent, new FC1ReadCoilsTask(0, Priority.HIGH, new CoilElement(0)));
		bridge.addProtocol("io", io); bridge.afterProcessImage();
		assertEquals(WorkerMode.IO, bridge.getWorkerMode()); assertNull(bridge.getCompletedBatch());
		assertFalse(bridge.acknowledgeProcessed("old", 1));
		bridge.removeAuxiliaryProtocol("io", io);
		var next = new CompletedBatch("new", 1, 2000, 2100, Map.of("ta", Outcome.SUCCESS));
		bridge.acceptCompletedBatch(next); bridge.beforeProcessImage(); bridge.afterProcessImage();
		assertEquals(next, bridge.getCompletedBatch()); assertTrue(bridge.acknowledgeProcessed("new", 1));
		bridge.deactivate();
	}

	@Test
	public void existingBmsBridgeResumesIoAfterLegacyDisabledReservationIsRestored() throws Exception {
		var bridge = new BridgeBmsModbusSerialImpl();
		lifecycle(bridge, "activate", true);
		var reads = new AtomicInteger();
		var parent = mock(AbstractOpenemsModbusComponent.class,
				withSettings().extraInterfaces(BmsModbusAuxiliaryComponent.class));
		var task = new FC1ReadCoilsTask(0, Priority.HIGH, new CoilElement(0)) {
			@Override public ExecuteState execute(AbstractModbusBridge ignored) {
				reads.incrementAndGet(); return ExecuteState.OK;
			}
		};
		var io = new ModbusProtocol(parent, task);
		try {
			bridge.addProtocol("io", io); await(() -> reads.get() > 0);
			modify(bridge, false); int stoppedAt = reads.get();
			Thread.sleep(50); assertEquals(stoppedAt, reads.get());
			modify(bridge, true); await(() -> reads.get() > stoppedAt);
			assertEquals(WorkerMode.IO, bridge.getWorkerMode());
		} finally { bridge.deactivate(); }
	}

	private static void modify(BridgeBmsModbusSerialImpl bridge, boolean enabled) throws Exception {
		lifecycle(bridge, "modified", enabled);
	}

	private static void lifecycle(BridgeBmsModbusSerialImpl bridge, String action, boolean enabled) throws Exception {
		var config = config(enabled);
		var context = new DummyComponentContext().addProperty("service.pid", "Bridge.BmsModbus.Serial.fixture")
				.addProperty("id", "modbus2").addProperty("enabled", enabled);
		var method = BridgeBmsModbusSerialImpl.class.getDeclaredMethod(action,
				org.osgi.service.component.ComponentContext.class, ConfigBmsSerial.class);
		method.setAccessible(true); method.invoke(bridge, context, config);
	}

	private static ConfigBmsSerial config(boolean enabled) {
		return (ConfigBmsSerial) java.lang.reflect.Proxy.newProxyInstance(ConfigBmsSerial.class.getClassLoader(),
				new Class<?>[] { ConfigBmsSerial.class }, (proxy, method, args) -> switch (method.getName()) {
				case "id" -> "modbus2";
				case "portName" -> "/dev/never-opened-by-this-test";
				case "enabled" -> enabled;
				case "annotationType" -> ConfigBmsSerial.class;
				default -> method.getDefaultValue();
				});
	}

	private static void await(java.util.function.BooleanSupplier condition) throws Exception {
		long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
		while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(1);
		assertTrue(condition.getAsBoolean());
	}

	@Test
	public void pollingCannotAcquireSerialPortAfterStopWinsTheHandoff() throws Exception {
		var bridge = new BridgeBmsModbusSerialImpl();
		var transaction = new FutureTask<>(bridge::getNewModbusTransaction);
		var polling = Thread.ofVirtual().unstarted(transaction);
		synchronized (bridge) {
			polling.start();
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
			while (polling.getState() != Thread.State.BLOCKED && !transaction.isDone()
					&& System.nanoTime() < deadline) {
				Thread.sleep(1);
			}
			assertEquals(Thread.State.BLOCKED, polling.getState());
			bridge.setStartStop(StartStop.STOP);
		}
		assertNull(transaction.get(3, TimeUnit.SECONDS));
	}
}
