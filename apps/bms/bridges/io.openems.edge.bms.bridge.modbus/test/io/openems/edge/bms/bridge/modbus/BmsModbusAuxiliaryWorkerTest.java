package io.openems.edge.bms.bridge.modbus;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.FutureTask;

import org.junit.Test;

import io.openems.edge.bms.bridge.modbus.api.BmsModbusAuxiliaryComponent;
import io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.WorkerMode;
import io.openems.edge.bridge.modbus.api.task.FC3ReadRegistersTask;
import io.openems.edge.bridge.modbus.api.element.UnsignedWordElement;
import io.openems.edge.bridge.modbus.api.AbstractOpenemsModbusComponent;
import io.openems.edge.bridge.modbus.api.ModbusProtocol;
import io.openems.edge.bridge.modbus.api.element.CoilElement;
import io.openems.edge.bridge.modbus.api.task.FC1ReadCoilsTask;
import io.openems.edge.bridge.modbus.api.task.FC2ReadInputsTask;
import io.openems.edge.bridge.modbus.api.task.FC5WriteCoilTask;
import io.openems.edge.bridge.modbus.api.task.Task.ExecuteState;
import io.openems.edge.common.taskmanager.Priority;

public class BmsModbusAuxiliaryWorkerTest {
	@Test
	public void auxiliaryReadsAndWriteRunWithoutPublishingBatteryBatch() {
		var seen = new ArrayList<String>();
		var worker = new BmsModbusBatchWorker(task -> {
			seen.add(task.getClass().getSimpleName());
			return ExecuteState.OK;
		}, elements -> fail("Healthy auxiliary traffic must not invalidate battery channels"), () -> 1,
				new AtomicLong(1000)::get, batch -> fail("Auxiliary traffic is not a battery batch"), batch -> false);
		worker.addProtocol("aux", auxiliary("aux"));
		assertNull(worker.executeBatch());
		assertEquals(List.of("FC1ReadCoilsTask", "FC2ReadInputsTask", "FC5WriteCoilTask"), seen);
	}

	@Test
	public void normalWriteProtocolStillRequiresExplicitIoMarker() {
		var parent = mock(AbstractOpenemsModbusComponent.class);
		var protocol = new ModbusProtocol(parent, new FC5WriteCoilTask(0, new CoilElement(0)));
		assertThrows(IllegalArgumentException.class, () -> worker(task -> ExecuteState.OK).addProtocol("battery", protocol));
	}

	@Test
	public void oneBridgeHasOnlyOneRoleAndReturnsToBatteryAfterIoDetaches() {
		var worker = worker(task -> ExecuteState.OK);
		worker.addProtocol("ta", battery("ta"));
		assertThrows(IllegalStateException.class, () -> worker.addProtocol("io", auxiliary("io")));
		assertEquals(WorkerMode.BATTERY, worker.mode());
		assertEquals(List.of("ta"), List.copyOf(worker.executeBatch().outcomes().keySet()));
		worker.removeProtocol("ta");
		worker.addProtocol("io", auxiliary("io"));
		assertEquals(WorkerMode.IO, worker.mode());
		assertThrows(IllegalStateException.class, () -> worker.addProtocol("ta", battery("ta")));
		assertNull(worker.executeBatch());
		worker.removeProtocol("io");
		worker.addProtocol("ta2", battery("ta2"));
		assertEquals(WorkerMode.BATTERY, worker.mode());
		assertEquals(List.of("ta2"), List.copyOf(worker.executeBatch().outcomes().keySet()));
	}

	@Test
	public void simultaneousRoleRegistrationsHaveExactlyOneWinner() throws Exception {
		for (int n = 0; n < 25; n++) {
			var worker = worker(task -> ExecuteState.OK);
			var start = new CountDownLatch(1);
			var accepted = new AtomicInteger();
			var rejected = new AtomicInteger();
			var first = new FutureTask<Void>(() -> {
				start.await();
				try { worker.addProtocol("ta", battery("ta")); accepted.incrementAndGet(); }
				catch (IllegalStateException expected) { rejected.incrementAndGet(); }
				return null;
			});
			var second = new FutureTask<Void>(() -> {
				start.await();
				try { worker.addProtocol("io", auxiliary("io")); accepted.incrementAndGet(); }
				catch (IllegalStateException expected) { rejected.incrementAndGet(); }
				return null;
			});
			Thread.ofVirtual().start(first); Thread.ofVirtual().start(second); start.countDown();
			first.get(3, TimeUnit.SECONDS); second.get(3, TimeUnit.SECONDS);
			assertEquals(1, accepted.get()); assertEquals(1, rejected.get());
		}
	}

	@Test
	public void retiredProtocolTokenCannotRemoveNewIoIncarnation() {
		var seen = new ArrayList<Object>();
		var worker = worker(task -> { seen.add(task.getParent()); return ExecuteState.OK; });
		var old = auxiliary("io"); var current = auxiliary("io");
		worker.addProtocol("io", old);
		worker.addProtocol("io", current);
		worker.removeAuxiliaryProtocol("io", old);
		assertEquals(WorkerMode.IO, worker.mode());
		worker.executeBatch();
		assertEquals(3, seen.size());
		assertTrue(seen.stream().allMatch(parent -> parent == current.getTaskManager().getTasks().getFirst().getParent()));
		worker.removeAuxiliaryProtocol("io", current);
		assertEquals(WorkerMode.BATTERY, worker.mode());
	}

	@Test
	public void ioProgressesAfterBatteryDetachEvenWhileOldBatchWaitsForCalculator() throws Exception {
		var batteryReads = new AtomicInteger(); var ioReads = new AtomicInteger();
		var threads = java.util.concurrent.ConcurrentHashMap.<Long>newKeySet();
		var published = new CountDownLatch(1);
		var returnedBattery = new CountDownLatch(1);
		var worker = new BmsModbusBatchWorker(task -> {
			threads.add(Thread.currentThread().threadId());
			if (task.getParent() instanceof BmsModbusAuxiliaryComponent) ioReads.incrementAndGet();
			else batteryReads.incrementAndGet();
			return ExecuteState.OK;
		}, elements -> {}, () -> 1, System::currentTimeMillis, batch -> {
			if (batteryReads.get() == 1) published.countDown(); else returnedBattery.countDown();
		}, batch -> false);
		worker.setResponseTiming(0, 0);
		worker.addProtocol("ta", battery("ta")); worker.start("exclusive-test");
		try {
			assertTrue(published.await(2, TimeUnit.SECONDS));
			worker.removeProtocol("ta"); worker.addProtocol("io", auxiliary("io"));
			await(() -> ioReads.get() >= 3);
			assertEquals(1, batteryReads.get()); assertNull(worker.failure());
			worker.removeProtocol("io"); worker.addProtocol("ta2", battery("ta2"));
			assertTrue(returnedBattery.await(2, TimeUnit.SECONDS));
			assertEquals(2, batteryReads.get()); assertNull(worker.failure());
			int firstIoReads = ioReads.get();
			worker.removeProtocol("ta2"); worker.addProtocol("io2", auxiliary("io2"));
			await(() -> ioReads.get() >= firstIoReads + 3);
			assertEquals("A second I/O binding cannot restart the retired battery role", 2, batteryReads.get());
			assertEquals(WorkerMode.IO, worker.mode()); assertNull(worker.failure());
			assertEquals("Role changes keep the same physical worker thread", 1, threads.size());
		} finally { worker.stop(); }
	}

	@Test
	public void unregisterWaitsForInFlightTransactionAndThenNoOldTaskExecutes() throws Exception {
		var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
		var executions = new AtomicInteger(); var blocked = new AtomicBoolean();
		var worker = worker(task -> {
			executions.incrementAndGet(); entered.countDown();
			try { if (!release.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout"); }
			catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
			return ExecuteState.OK;
		});
		var protocol = auxiliary("io"); worker.addProtocol("io", protocol);
		var execute = new FutureTask<Void>(() -> { worker.executeBatch(); return null; });
		var remove = new FutureTask<Void>(() -> { blocked.set(true); worker.removeAuxiliaryProtocol("io", protocol); return null; });
		Thread.ofVirtual().start(execute);
		try {
			assertTrue(entered.await(2, TimeUnit.SECONDS)); Thread.ofVirtual().start(remove);
			await(blocked::get); assertFalse(remove.isDone());
		} finally { release.countDown(); }
		execute.get(3, TimeUnit.SECONDS); remove.get(3, TimeUnit.SECONDS);
		int before = executions.get(); worker.executeBatch(); assertEquals(before, executions.get());
		assertEquals(WorkerMode.BATTERY, worker.mode());
	}

	@Test
	public void failedIoTaskDoesNotStopPollingOrPublishBatteryResults() throws Exception {
		var calls = new AtomicInteger(); var recovered = new CountDownLatch(1);
		var worker = new BmsModbusBatchWorker(task -> {
			if (calls.incrementAndGet() == 1) throw new IllegalStateException("simulated I/O timeout");
			if (calls.get() >= 6) recovered.countDown();
			return ExecuteState.OK;
		}, elements -> {}, () -> 1, System::currentTimeMillis,
				batch -> fail("I/O must not publish a battery batch"), batch -> false);
		worker.addProtocol("io", auxiliary("io")); worker.start("io-failure");
		try { assertTrue(recovered.await(3, TimeUnit.SECONDS)); assertNull(worker.failure()); }
		finally { worker.stop(); }
	}

	private static BmsModbusBatchWorker worker(java.util.function.Function<io.openems.edge.bridge.modbus.api.task.Task, ExecuteState> execute) {
		var worker = new BmsModbusBatchWorker(execute, elements -> {}, () -> 1,
				System::currentTimeMillis, batch -> {}, batch -> true);
		worker.setResponseTiming(0, 0); return worker;
	}

	private static ModbusProtocol battery(String id) {
		var parent = mock(AbstractOpenemsModbusComponent.class); when(parent.id()).thenReturn(id);
		return new ModbusProtocol(parent, new FC3ReadRegistersTask(1, Priority.HIGH, new UnsignedWordElement(1)));
	}

	private static void await(java.util.function.BooleanSupplier condition) throws Exception {
		long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
		while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(1);
		assertTrue(condition.getAsBoolean());
	}

	private static ModbusProtocol auxiliary(String id) {
		var parent = mock(AbstractOpenemsModbusComponent.class,
				withSettings().extraInterfaces(BmsModbusAuxiliaryComponent.class));
		when(parent.id()).thenReturn(id);
		return new ModbusProtocol(parent,
				new FC1ReadCoilsTask(0, Priority.HIGH, new CoilElement(0)),
				new FC2ReadInputsTask(1, Priority.HIGH, new CoilElement(1)),
				new FC5WriteCoilTask(0, new CoilElement(0)));
	}
}
