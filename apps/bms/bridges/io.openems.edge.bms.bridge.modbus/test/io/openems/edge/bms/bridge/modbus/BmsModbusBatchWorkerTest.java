package io.openems.edge.bms.bridge.modbus;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.IntStream;

import org.junit.Test;

import io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.Outcome;
import io.openems.edge.bms.bridge.modbus.api.BatchLogMode;
import io.openems.edge.bridge.modbus.api.AbstractOpenemsModbusComponent;
import io.openems.edge.bridge.modbus.api.ModbusProtocol;
import io.openems.edge.bridge.modbus.api.element.UnsignedWordElement;
import io.openems.edge.bridge.modbus.api.task.FC3ReadRegistersTask;
import io.openems.edge.bridge.modbus.api.task.Task.ExecuteState;
import io.openems.edge.common.taskmanager.Priority;

public class BmsModbusBatchWorkerTest {
	@Test
	public void logModeSuppressesOnlySuccessfulCellResults() {
		var worker = new BmsModbusBatchWorker(task -> ExecuteState.OK, elements -> {}, () -> 1,
				System::currentTimeMillis, batch -> {}, batch -> true);
		assertFalse(worker.shouldLogCellResult(ExecuteState.OK));
		assertTrue(worker.shouldLogCellResult(new ExecuteState.Error(new Exception("timeout"))));
		worker.setBatchLogMode(BatchLogMode.ALL_CELL_RESULTS);
		assertTrue(worker.shouldLogCellResult(ExecuteState.OK));
		assertTrue(worker.shouldLogCellResult(new ExecuteState.Error(new Exception("timeout"))));
	}

	@Test
	public void errorSummaryKeepsEachCellResultOnOneLogLine() {
		var summary = BmsModbusBatchWorker.errorSummary(
				new ExecuteState.Error(new Exception("first line\nsecond line\r\tmore")));
		assertTrue(summary.contains("first line second line  more"));
		assertFalse(summary.contains("\n"));
		assertFalse(summary.contains("\r"));
		assertTrue(summary.length() <= 512);
		assertEquals("none", BmsModbusBatchWorker.errorSummary(ExecuteState.OK));
	}

	@Test
	public void responseTimeoutIsAlsoMinimumSlotForSuccessfulAndFailedReads() {
		var reads = new AtomicInteger();
		var worker = new BmsModbusBatchWorker(task -> reads.incrementAndGet() == 2
				? new ExecuteState.Error(new Exception("early failure")) : ExecuteState.OK, elements -> {}, () -> 1,
				System::currentTimeMillis, batch -> {}, batch -> true);
		worker.addProtocol("a", protocol("a"));
		worker.addProtocol("b", protocol("b"));
		worker.addProtocol("c", protocol("c"));
		worker.setResponseTiming(100, 0);
		var started = System.nanoTime();
		worker.executeBatch();
		assertEquals(3, reads.get());
		assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) >= 290);
	}

	@Test
	public void moduleRestIsAddedAfterFailedRead() {
		var firstStarted = new AtomicLong();
		var secondStarted = new AtomicLong();
		var reads = new AtomicInteger();
		var worker = new BmsModbusBatchWorker(task -> {
			if (reads.incrementAndGet() == 1) {
				firstStarted.set(System.nanoTime());
				LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
				return new ExecuteState.Error(new Exception("timeout"));
			}
			secondStarted.set(System.nanoTime());
			return ExecuteState.OK;
		}, elements -> {}, () -> 1, System::currentTimeMillis, batch -> {}, batch -> true);
		worker.addProtocol("a", protocol("a"));
		worker.addProtocol("b", protocol("b"));
		worker.setResponseTiming(100, 100);
		worker.executeBatch();
		assertEquals(2, reads.get());
		assertTrue(TimeUnit.NANOSECONDS.toMillis(secondStarted.get() - firstStarted.get()) >= 185);
	}

	@Test
	public void retriesEverySourceUntilCompleteBatchIsSavedAndResetsOnTopologyChange() {
		var healthy = new AtomicBoolean();
		var databaseReady = new AtomicBoolean();
		var saves = new AtomicInteger();
		var worker = new BmsModbusBatchWorker(task -> healthy.get() ? ExecuteState.OK
				: new ExecuteState.Error(new Exception("timeout")), elements -> {}, () -> 1,
				System::currentTimeMillis, batch -> {}, batch -> true);
		worker.setFirstFullBatchSaver(batch -> {
			saves.incrementAndGet();
			return databaseReady.get();
		});
		worker.addProtocol("a", protocol("a"));
		for (int i = 0; i < 15; i++) {
			assertEquals(Outcome.FAILED, worker.executeBatch().outcomes().get("a"));
		}
		assertEquals(0, saves.get());
		healthy.set(true);
		worker.executeBatch();
		assertEquals(1, saves.get());
		healthy.set(false);
		for (int i = 0; i < 4; i++) {
			assertEquals(Outcome.FAILED, worker.executeBatch().outcomes().get("a"));
		}
		healthy.set(true);
		databaseReady.set(true);
		worker.executeBatch();
		assertEquals(2, saves.get());
		healthy.set(false);
		for (int i = 0; i < 10; i++) {
			assertEquals(Outcome.FAILED, worker.executeBatch().outcomes().get("a"));
		}
		assertEquals(Outcome.SKIPPED, worker.executeBatch().outcomes().get("a"));
		worker.addProtocol("b", protocol("b"));
		for (int i = 0; i < 4; i++) {
			assertEquals(Outcome.FAILED, worker.executeBatch().outcomes().get("a"));
		}
	}

	@Test
	public void increasesBackoffOnlyAfterTenFailedAttemptsPerTier() {
		var healthy = new AtomicBoolean(true);
		var worker = new BmsModbusBatchWorker(task -> healthy.get() ? ExecuteState.OK
				: new ExecuteState.Error(new Exception("timeout")), elements -> {}, () -> 1,
				System::currentTimeMillis, batch -> {}, batch -> true);
		worker.addProtocol("a", protocol("a"));
		worker.setFirstFullBatchSaver(batch -> true);
		worker.executeBatch();
		healthy.set(false);
		for (int failure = 1; failure <= 21; failure++) {
			assertEquals(Outcome.FAILED, worker.executeBatch().outcomes().get("a"));
			int skipped = failure < 10 ? 0 : failure < 20 ? 1 : 9;
			for (int i = 0; i < skipped; i++) {
				assertEquals(Outcome.SKIPPED, worker.executeBatch().outcomes().get("a"));
			}
		}
		healthy.set(true);
		assertEquals(Outcome.SUCCESS, worker.executeBatch().outcomes().get("a"));
		healthy.set(false);
		assertEquals(Outcome.FAILED, worker.executeBatch().outcomes().get("a"));
		assertEquals(Outcome.FAILED, worker.executeBatch().outcomes().get("a"));
	}

	@Test
	public void registrationChangesApplyToNextBatchWithoutReadDurationCutoff() {
		var clock = new AtomicLong(1000);
		var reads = new ArrayList<String>();
		var worker = new BmsModbusBatchWorker(task -> {
			reads.add(task.getParent().id());
			clock.addAndGet(20_001);
			return ExecuteState.OK;
		}, elements -> {}, () -> 1, clock::get, batch -> {}, batch -> true);
		worker.addProtocol("a", protocol("a"));
		var first = worker.executeBatch();
		assertEquals(List.of("a"), reads);
		assertEquals(21_001, first.completedAt());
		worker.addProtocol("b", protocol("b"));
		var second = worker.executeBatch();
		assertEquals(2, second.outcomes().size());
		assertEquals(List.of("a", "a", "b"), reads);
		assertNotEquals(first.batchId(), second.batchId());
		worker.removeProtocol("a");
		assertEquals(List.of("b"), List.copyOf(worker.executeBatch().outcomes().keySet()));
	}

	@Test
	public void shrinkingAStringDiscardsTheInProgressBatchAndSkipsRetiredCells() {
		var ids = IntStream.rangeClosed(1, 110).mapToObj(cell -> "cell%03d".formatted(cell)).toList();
		var reads = new ArrayList<String>();
		var runningWorker = new AtomicReference<BmsModbusBatchWorker>();
		var resize = new AtomicBoolean(true);
		var routeResets = new AtomicInteger();
		var worker = new BmsModbusBatchWorker(task -> {
			reads.add(task.getParent().id());
			if (resize.getAndSet(false)) {
				for (var retired : ids.subList(40, 110)) {
					runningWorker.get().removeProtocol(retired);
				}
			}
			return ExecuteState.OK;
		}, elements -> {}, () -> 1, System::currentTimeMillis, batch -> {}, batch -> true,
				routeResets::incrementAndGet);
		runningWorker.set(worker);
		worker.setResponseTiming(0, 0);
		ids.forEach(id -> worker.addProtocol(id, protocol(id)));
		worker.addProtocol("tc", protocol("tc"));

		assertNull(worker.executeBatch());
		assertEquals(List.of("cell001"), reads);
		assertEquals(0, routeResets.get());
		reads.clear();
		var expected = new ArrayList<>(ids.subList(0, 40));
		expected.add("tc");
		var batch = worker.executeBatch();
		assertEquals(expected, reads);
		assertEquals(Set.copyOf(expected), batch.outcomes().keySet());
	}

	@Test
	public void nextBatchWaitsForAcknowledgementEvenAfterMembershipChanges() throws Exception {
		var clock = new AtomicLong(1000);
		var reads = new AtomicInteger();
		var completed = new CountDownLatch(1);
		var acknowledged = new AtomicBoolean();
		var worker = new BmsModbusBatchWorker(task -> {
			reads.incrementAndGet();
			return ExecuteState.OK;
		}, elements -> {}, () -> 1, clock::get,
				batch -> completed.countDown(), batch -> batch.batchId() == 1 && acknowledged.get());
		worker.addProtocol("a", protocol("a"));
		worker.addProtocol("b", protocol("b"));
		worker.start("test");
		try {
			assertEquals(true, completed.await(2, TimeUnit.SECONDS));
			worker.removeProtocol("b");
			Thread.sleep(250);
			assertEquals(2, reads.get());
			acknowledged.set(true);
			var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
			while (reads.get() < 3 && System.nanoTime() < deadline) {
				Thread.sleep(10);
			}
			assertEquals(3, reads.get());
		} finally {
			worker.stop();
		}
	}

	private static ModbusProtocol protocol(String id) {
		var parent = mock(AbstractOpenemsModbusComponent.class);
		when(parent.id()).thenReturn(id);
		return new ModbusProtocol(parent,
				new FC3ReadRegistersTask(1, Priority.HIGH, new UnsignedWordElement(1)));
	}
}
