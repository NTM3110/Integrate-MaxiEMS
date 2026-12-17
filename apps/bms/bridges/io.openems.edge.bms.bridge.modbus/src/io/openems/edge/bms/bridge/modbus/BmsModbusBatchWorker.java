package io.openems.edge.bms.bridge.modbus;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.CompletedBatch;
import io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.Outcome;
import io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.WorkerMode;
import io.openems.edge.bms.bridge.modbus.api.BatchLogMode;
import io.openems.edge.bms.bridge.modbus.api.BmsModbusAuxiliaryComponent;
import io.openems.edge.bridge.modbus.api.ModbusProtocol;
import io.openems.edge.bridge.modbus.api.element.ModbusElement;
import io.openems.edge.bridge.modbus.api.task.ReadTask;
import io.openems.edge.bridge.modbus.api.task.Task;
import io.openems.edge.bridge.modbus.api.task.Task.ExecuteState;
import io.openems.edge.bridge.modbus.api.task.WriteTask;

/** One serial-port worker: battery batches or exclusive I/O-role protocols. */
final class BmsModbusBatchWorker {
	private static final Logger LOG = LoggerFactory.getLogger(BmsModbusBatchWorker.class);

	private record Registration(ModbusProtocol protocol, List<Task> tasks) {
	}

	/** I/O-role task cursor and communication state, isolated from battery batches. */
	private static final class AuxiliaryRegistration {
		private final ModbusProtocol protocol;
		private final List<Task> tasks;
		private int cursor;
		private int failures;

		private AuxiliaryRegistration(ModbusProtocol protocol, List<Task> tasks) {
			this.protocol = protocol;
			this.tasks = tasks;
		}
	}

	private static final int AUXILIARY_TASKS_PER_SLICE = 3;
	private static final long AUXILIARY_INTERVAL_MS = 1000;

	private static final class RetryState {
		private int failures;
		private long nextEligibleCycle = 1;
	}

	// Let a queued configuration change enter between consecutive Modbus requests.
	private final ReentrantLock executionGate = new ReentrantLock(true);
	private final Object wakeSignal = new Object();
	private final Runnable routingChanged;
	private volatile WorkerMode mode = WorkerMode.BATTERY;
	private volatile long trafficEpoch;
	private volatile long batteryTopologyRevision;
	private long completedTrafficEpoch;
	private long completedBatteryTopologyRevision;
	private final Map<String, Registration> registrations = new TreeMap<>();
	private final TreeMap<String, AuxiliaryRegistration> auxiliaryRegistrations = new TreeMap<>();
	private final Map<String, RetryState> retryStates = new TreeMap<>();
	private String lastAuxiliarySource;
	private long nextAuxiliaryAt = Long.MIN_VALUE;
	private long lastAuxiliaryAt = Long.MIN_VALUE;
	private String generation = UUID.randomUUID().toString();
	private final Function<Task, ExecuteState> execute;
	private final Consumer<ModbusElement[]> invalidate;
	private final IntSupplier invalidateAfterErrors;
	private final LongSupplier clock;
	private final Consumer<CompletedBatch> completed;
	private final Predicate<CompletedBatch> acknowledged;
	private volatile boolean running;
	private volatile boolean cancellationRequested;
	private volatile boolean waitingForAck;
	private volatile String failure;
	private Thread thread;
	private String bridgeId = "unknown";
	private long cycleId;
	private boolean firstFullBatchSaved;
	private volatile int responseTimeoutMs = 100;
	private volatile int moduleRestMs;
	private volatile BatchLogMode batchLogMode = BatchLogMode.SUMMARY_AND_FAILURES;
	private Predicate<CompletedBatch> saveFirstFullBatch = batch -> false;

	void setResponseTiming(int responseTimeoutMs, int moduleRestMs) {
		this.responseTimeoutMs = responseTimeoutMs;
		this.moduleRestMs = moduleRestMs;
	}

	void setBatchLogMode(BatchLogMode batchLogMode) {
		this.batchLogMode = java.util.Objects.requireNonNull(batchLogMode);
	}

	boolean shouldLogCellResult(ExecuteState result) {
		return this.batchLogMode == BatchLogMode.ALL_CELL_RESULTS || !(result instanceof ExecuteState.Ok);
	}

	synchronized void setFirstFullBatchSaver(Predicate<CompletedBatch> saver) {
		this.saveFirstFullBatch = saver;
	}

	BmsModbusBatchWorker(Function<Task, ExecuteState> execute, Consumer<ModbusElement[]> invalidate,
			IntSupplier invalidateAfterErrors, LongSupplier clock, Consumer<CompletedBatch> completed,
			Predicate<CompletedBatch> acknowledged) {
		this(execute, invalidate, invalidateAfterErrors, clock, completed, acknowledged, () -> {});
	}

	BmsModbusBatchWorker(Function<Task, ExecuteState> execute, Consumer<ModbusElement[]> invalidate,
			IntSupplier invalidateAfterErrors, LongSupplier clock, Consumer<CompletedBatch> completed,
			Predicate<CompletedBatch> acknowledged, Runnable routingChanged) {
		this.execute = execute;
		this.invalidate = invalidate;
		this.invalidateAfterErrors = invalidateAfterErrors;
		this.clock = clock;
		this.completed = completed;
		this.acknowledged = acknowledged;
		this.routingChanged = routingChanged;
	}

	void addProtocol(String sourceId, ModbusProtocol protocol) {
		var tasks = List.copyOf(protocol.getTaskManager().getTasks());
		boolean auxiliary = tasks.stream().anyMatch(task -> task.getParent() instanceof BmsModbusAuxiliaryComponent);
		if (auxiliary) {
			var parent = tasks.getFirst().getParent();
			if (!(parent instanceof BmsModbusAuxiliaryComponent)
					|| tasks.stream().anyMatch(task -> task.getParent() != parent
							|| !(task instanceof ReadTask || task instanceof WriteTask))) {
				throw new IllegalArgumentException("I/O protocol tasks must belong to one auxiliary component");
			}
		} else if (tasks.stream().anyMatch(task -> !(task instanceof ReadTask) || task instanceof WriteTask)) {
			throw new IllegalArgumentException("BMS batch bridge accepts read-only protocols: " + sourceId);
		}
		// A registration acknowledgement cannot race an old-role transaction.
		this.executionGate.lock();
		try {
			synchronized (this) {
				if (auxiliary) {
					if (!this.registrations.isEmpty()) {
						throw new IllegalStateException("Serial bridge is in BATTERY mode; detach battery protocols before assigning I/O");
					}
					if (this.mode != WorkerMode.IO) {
						this.mode = WorkerMode.IO;
						this.changeRouting();
					}
					this.auxiliaryRegistrations.put(sourceId, new AuxiliaryRegistration(protocol, tasks));
					this.nextAuxiliaryAt = Long.MIN_VALUE;
				} else {
					if (!this.auxiliaryRegistrations.isEmpty()) {
						throw new IllegalStateException("Serial bridge is in IO mode; detach I/O protocols before assigning a battery");
					}
					this.firstFullBatchSaved = false;
					this.registrations.put(sourceId, new Registration(protocol, tasks));
					this.retryStates.remove(sourceId);
					this.batteryTopologyRevision++;
				}
			}
		} finally {
			this.executionGate.unlock();
		}
		this.wake();
	}

	void removeProtocol(String sourceId) {
		this.removeProtocol(sourceId, null);
	}

	void removeAuxiliaryProtocol(String sourceId, ModbusProtocol expectedProtocol) {
		java.util.Objects.requireNonNull(expectedProtocol);
		this.removeProtocol(sourceId, expectedProtocol);
	}

	private void removeProtocol(String sourceId, ModbusProtocol expectedProtocol) {
		List<Task> retired = List.of();
		this.executionGate.lock();
		try {
			synchronized (this) {
				if (expectedProtocol != null) {
					var current = this.auxiliaryRegistrations.get(sourceId);
					if (current == null || current.protocol != expectedProtocol) return;
				}
				var auxiliary = this.auxiliaryRegistrations.remove(sourceId);
				var battery = this.registrations.remove(sourceId);
				if (auxiliary != null) {
					retired = auxiliary.tasks;
					if (this.auxiliaryRegistrations.isEmpty()) {
						this.mode = WorkerMode.BATTERY;
						this.changeRouting();
					}
				}
				if (battery != null) {
					retired = battery.tasks;
					this.firstFullBatchSaved = false;
					this.retryStates.remove(sourceId);
					this.batteryTopologyRevision++;
					if (this.registrations.isEmpty()) {
						this.changeRouting();
					}
				}
			}
		} finally {
			this.executionGate.unlock();
		}
		for (var task : retired) {
			this.invalidate.accept(task.getElements());
		}
		this.wake();
	}

	private void changeRouting() {
		this.trafficEpoch++;
		this.waitingForAck = false;
		this.routingChanged.run();
	}

	WorkerMode mode() {
		return this.mode;
	}

	private boolean isBatteryEpoch(long epoch) {
		return this.mode == WorkerMode.BATTERY && this.trafficEpoch == epoch;
	}

	private boolean isCurrentBatteryBatch(long epoch, long topologyRevision) {
		return this.isBatteryEpoch(epoch) && this.batteryTopologyRevision == topologyRevision;
	}

	synchronized void retry(String sourceId) {
		this.retryStates.remove(sourceId);
		if (this.auxiliaryRegistrations.containsKey(sourceId)) {
			this.nextAuxiliaryAt = Long.MIN_VALUE;
		}
	}

	private synchronized Map<String, Registration> snapshot() {
		return new LinkedHashMap<>(this.registrations);
	}

	CompletedBatch executeBatch() {
		if (this.mode == WorkerMode.IO) {
			this.executeAuxiliarySlice();
			return null;
		}
		var startedAt = this.clock.getAsLong();
		Map<String, Registration> snapshot;
		long epoch;
		long topologyRevision;
		synchronized (this) {
			snapshot = this.snapshot();
			epoch = this.trafficEpoch;
			topologyRevision = this.batteryTopologyRevision;
		}
		if (snapshot.isEmpty()) {
			return null;
		}
		var cycle = ++this.cycleId;
		LOG.info("BMS batch read started: bridge={} generation={} batchId={} components={}",
				this.bridgeId, this.generation, cycle, snapshot.size());
		var outcomes = new LinkedHashMap<String, Outcome>();
		for (var entry : snapshot.entrySet()) {
			if (this.cancellationRequested) {
				LOG.info("BMS batch read cancelled: bridge={} generation={} batchId={} completedComponents={}",
						this.bridgeId, this.generation, cycle, outcomes.size());
				return null;
			}
			var sourceId = entry.getKey();
			RetryState retry;
			synchronized (this) {
				if (!this.isCurrentBatteryBatch(epoch, topologyRevision)) {
					return null;
				}
				retry = this.retryStates.computeIfAbsent(sourceId, ignore -> new RetryState());
			}
			if (this.canSkip() && cycle < retry.nextEligibleCycle) {
				outcomes.put(sourceId, Outcome.SKIPPED);
				LOG.info("BMS batch cell result: bridge={} generation={} batchId={} source={} outcome=SKIPPED durationMs=0 durationUs=0 error=backoff",
						this.bridgeId, this.generation, cycle, sourceId);
				continue;
			}
			var tasks = new ArrayList<>(entry.getValue().tasks);
			tasks.sort(Comparator.comparingInt(Task::getStartAddress));
			var outcome = Outcome.SUCCESS;
			for (var task : tasks) {
				int minimumSlotMs = this.responseTimeoutMs;
				int extraRestMs = this.moduleRestMs;
				ExecuteState result;
				this.executionGate.lock();
				var taskStartedAt = System.nanoTime();
				try {
					if (!this.isCurrentBatteryBatch(epoch, topologyRevision) || this.cancellationRequested) {
						return null;
					}
					result = this.execute.apply(task);
				} catch (Exception e) {
					result = new ExecuteState.Error(e);
				} finally {
					this.executionGate.unlock();
				}
				var durationUs = TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - taskStartedAt);
				if (this.shouldLogCellResult(result)) {
					LOG.info("BMS batch cell result: bridge={} generation={} batchId={} source={} address={} outcome={} durationMs={} durationUs={} minimumSlotMs={} extraRestMs={} error={}",
							this.bridgeId, this.generation, cycle, sourceId, task.getStartAddress(),
							result instanceof ExecuteState.Ok ? Outcome.SUCCESS : Outcome.FAILED,
							durationUs / 1_000, durationUs, minimumSlotMs, extraRestMs, errorSummary(result));
				}
				try {
					long remainingNanos = TimeUnit.MILLISECONDS.toNanos(minimumSlotMs)
							- (System.nanoTime() - taskStartedAt);
					if (!this.cancellationRequested && remainingNanos > 0) {
						this.restForBattery(remainingNanos, epoch);
					}
					if (!this.cancellationRequested && extraRestMs > 0) {
						this.restForBattery(TimeUnit.MILLISECONDS.toNanos(extraRestMs), epoch);
					}
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					this.cancellationRequested = true;
					return null;
				}
				if (!(result instanceof ExecuteState.Ok)) {
					outcome = Outcome.FAILED;
					break;
				}
			}
			if (outcome == Outcome.SUCCESS) {
				retry.failures = 0;
				retry.nextEligibleCycle = cycle + 1;
			} else {
				retry.failures++;
				var waitCycles = retry.failures < 10 ? 1 : retry.failures < 20 ? 2 : 10;
				retry.nextEligibleCycle = cycle + waitCycles;
				if (retry.failures >= this.invalidateAfterErrors.getAsInt()) {
					tasks.forEach(task -> this.invalidate.accept(task.getElements()));
				}
			}
			for (var task : tasks) {
				if (task.getParent() != null) {
					task.getParent()._setModbusCommunicationFailed(outcome == Outcome.FAILED);
					break;
				}
			}
			outcomes.put(sourceId, outcome);
		}
		var completedAt = this.clock.getAsLong();
		var failedIds = outcomes.entrySet().stream()
				.filter(entry -> entry.getValue() == Outcome.FAILED).map(Map.Entry::getKey).toList();
		var batch = new CompletedBatch(this.generation, cycle, startedAt, completedAt, outcomes);
		this.executionGate.lock();
		try {
			if (!this.isCurrentBatteryBatch(epoch, topologyRevision) || this.cancellationRequested) {
				return null;
			}
			LOG.info("BMS batch read completed: bridge={} generation={} batchId={} durationMs={} success={} failed={} skipped={} failedIds={}",
					this.bridgeId, this.generation, cycle, completedAt - startedAt,
					outcomes.values().stream().filter(outcome -> outcome == Outcome.SUCCESS).count(),
					failedIds.size(), outcomes.values().stream().filter(outcome -> outcome == Outcome.SKIPPED).count(),
					failedIds);
			this.saveFullBatch(snapshot, batch);
			this.completedTrafficEpoch = epoch;
			this.completedBatteryTopologyRevision = topologyRevision;
			return batch;
		} finally {
			this.executionGate.unlock();
		}
	}

	/** Runs only on this bridge's worker, independently of battery batch markers. */
	void executeAuxiliarySlice() {
		String sourceId;
		AuxiliaryRegistration registration;
		synchronized (this) {
			var now = this.clock.getAsLong();
			if (this.cancellationRequested || this.mode != WorkerMode.IO || this.auxiliaryRegistrations.isEmpty()
					|| (now >= this.lastAuxiliaryAt && now < this.nextAuxiliaryAt)) {
				return;
			}
			var entry = this.lastAuxiliarySource == null ? this.auxiliaryRegistrations.firstEntry()
					: this.auxiliaryRegistrations.higherEntry(this.lastAuxiliarySource);
			if (entry == null) {
				entry = this.auxiliaryRegistrations.firstEntry();
			}
			sourceId = entry.getKey();
			registration = entry.getValue();
			this.lastAuxiliarySource = sourceId;
			this.lastAuxiliaryAt = now;
			this.nextAuxiliaryAt = now + AUXILIARY_INTERVAL_MS;
		}
		this.executionGate.lock();
		try {
			boolean failed = false;
			boolean executed = false;
			for (int n = 0; n < Math.min(AUXILIARY_TASKS_PER_SLICE, registration.tasks.size()); n++) {
				synchronized (this) {
					if (this.cancellationRequested || this.mode != WorkerMode.IO
							|| this.auxiliaryRegistrations.get(sourceId) != registration) {
						return;
					}
				}
				var task = registration.tasks.get(registration.cursor);
				registration.cursor = (registration.cursor + 1) % registration.tasks.size();
				ExecuteState result;
				try {
					result = this.execute.apply(task);
				} catch (Exception e) {
					result = new ExecuteState.Error(e);
				}
				if (result instanceof ExecuteState.Error) {
					failed = true;
					executed = true;
					LOG.warn("BMS auxiliary Modbus task failed: bridge={} source={} address={} error={}",
							this.bridgeId, sourceId, task.getStartAddress(), errorSummary(result));
				} else if (result instanceof ExecuteState.Ok) {
					executed = true;
				}
			}
			try {
				if (executed) {
					registration.tasks.getFirst().getParent()._setModbusCommunicationFailed(failed);
					registration.failures = failed ? Math.min(Integer.MAX_VALUE - 1, registration.failures) + 1 : 0;
				}
				if (failed && registration.failures >= this.invalidateAfterErrors.getAsInt()) {
					registration.tasks.forEach(task -> this.invalidate.accept(task.getElements()));
				}
			} catch (RuntimeException e) {
				// A failed auxiliary callback must not stop TA/TC acquisition.
				LOG.warn("Unable to update auxiliary Modbus component state: bridge={} source={}",
						this.bridgeId, sourceId, e);
			}
		} finally {
			this.executionGate.unlock();
		}
	}

	private void restForBattery(long nanos, long epoch) throws InterruptedException {
		var deadline = System.nanoTime() + nanos;
		synchronized (this.wakeSignal) {
			while (!this.cancellationRequested && this.isBatteryEpoch(epoch)) {
				var remaining = deadline - System.nanoTime();
				if (remaining <= 0) return;
				TimeUnit.NANOSECONDS.timedWait(this.wakeSignal, remaining);
			}
		}
	}

	private void wake() {
		synchronized (this.wakeSignal) {
			this.wakeSignal.notifyAll();
		}
	}

	static String errorSummary(ExecuteState result) {
		if (result instanceof ExecuteState.Ok) {
			return "none";
		}
		var detail = result instanceof ExecuteState.Error error
				? error.exception().toString() : String.valueOf(result);
		detail = detail.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ');
		return detail.substring(0, Math.min(detail.length(), 512));
	}

	private synchronized boolean canSkip() {
		return this.firstFullBatchSaved;
	}

	private synchronized void saveFullBatch(Map<String, Registration> snapshot, CompletedBatch batch) {
		if (this.firstFullBatchSaved || !snapshot.equals(this.registrations)
				|| snapshot.values().stream().anyMatch(source -> source.tasks().isEmpty())
				|| batch.outcomes().values().stream().anyMatch(outcome -> outcome != Outcome.SUCCESS)) {
			return;
		}
		try {
			this.firstFullBatchSaved = this.saveFirstFullBatch.test(batch);
			if (this.firstFullBatchSaved) {
				LOG.info("First full BMS batch saved: bridge={} generation={} batchId={}; retry backoff enabled",
						this.bridgeId, batch.generation(), batch.batchId());
			}
		} catch (RuntimeException e) {
			LOG.warn("Unable to save first full BMS batch; retry skipping remains disabled", e);
		}
	}

	synchronized void start(String id) {
		if (this.running) {
			return;
		}
		if (this.thread != null && this.thread.isAlive()) {
			throw new IllegalStateException("Previous BMS Modbus batch worker is still using the serial port");
		}
		this.running = true;
		this.cancellationRequested = false;
		this.waitingForAck = false;
		this.failure = null;
		this.generation = UUID.randomUUID().toString();
		this.bridgeId = id;
		this.cycleId = 0;
		this.retryStates.clear();
		this.firstFullBatchSaved = false;
		this.nextAuxiliaryAt = Long.MIN_VALUE;
		this.thread = new Thread(this::run, "bms-modbus-batch-" + id);
		this.thread.start();
	}

	void stop() {
		Thread old;
		synchronized (this) {
			this.running = false;
			this.cancellationRequested = true;
			old = this.thread;
			if (old != null) {
				old.interrupt();
			}
		}
		if (old != null && old != Thread.currentThread()) {
			try {
				old.join(15_000);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException("Interrupted while stopping BMS Modbus batch worker", e);
			}
			if (old.isAlive()) {
				throw new IllegalStateException("BMS Modbus batch worker is still using the serial port");
			}
		}
	}

	boolean waitingForAck() {
		return this.waitingForAck;
	}

	String failure() {
		return this.failure;
	}

	private void run() {
		try {
			while (this.running) {
				var batch = this.executeBatch();
				if (!this.running) return;
				if (batch == null) {
					if (!this.pause(250)) return;
					continue;
				}
				var epoch = this.completedTrafficEpoch;
				this.executionGate.lock();
				try {
					if (!this.isCurrentBatteryBatch(epoch, this.completedBatteryTopologyRevision)) continue;
					this.completed.accept(batch);
				} finally {
					this.executionGate.unlock();
				}
				// No request from the next batch may overwrite a channel until the
				// calculator has consumed this batch, even if its topology has changed.
				while (this.running && this.isBatteryEpoch(epoch) && !this.acknowledged.test(batch)) {
					this.waitingForAck = !this.acknowledged.test(batch);
					if (!this.pause(100)) return;
				}
				this.waitingForAck = false;
			}
		} catch (RuntimeException e) {
			this.failure = e.getClass().getSimpleName() + ": " + e.getMessage();
			this.running = false;
		} finally {
			this.waitingForAck = false;
		}
	}

	private boolean pause(long millis) {
		try {
			synchronized (this.wakeSignal) {
				this.wakeSignal.wait(millis);
			}
			return this.running;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
	}
}
