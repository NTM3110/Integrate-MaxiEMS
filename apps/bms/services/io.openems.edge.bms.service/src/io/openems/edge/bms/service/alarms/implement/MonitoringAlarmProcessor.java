package io.openems.edge.bms.service.alarms.implement;

import io.openems.edge.bms.service.alarms.implement.persistence.MonitoringAlarmStore;
import io.openems.edge.bms.service.alarms.implement.persistence.MonitoringAlarmStore.EvaluationTrace;

import java.sql.SQLException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonParser;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Modified;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.component.annotations.ReferenceCardinality;
import org.osgi.service.component.annotations.ReferencePolicy;
import org.osgi.service.metatype.annotations.Designate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.openems.edge.bms.service.monitoring.contracts.BmsMonitoringSnapshotProvider;
import io.openems.edge.bms.service.monitoring.contracts.MonitoringAlarmService;
import io.openems.edge.bms.service.monitoring.model.AlarmProcessorSettings;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;
import io.openems.edge.bms.service.alarms.implement.persistence.MonitoringAlarmStore.SensorOutputState;

/** Asynchronous alarm consumer; never runs JDBC on the OpenEMS scheduler. */
@Designate(ocd = AlarmConfig.class)
@Component(name = AlarmConfig.PID, immediate = true,
		service = { MonitoringAlarmService.class, AlarmProcessorRuntime.class })
public class MonitoringAlarmProcessor implements MonitoringAlarmService, AlarmProcessorRuntime {

	private static final long DEBUG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(10);
	private final Logger log = LoggerFactory.getLogger(MonitoringAlarmProcessor.class);
	private final CopyOnWriteArrayList<BmsMonitoringSnapshotProvider> providers = new CopyOnWriteArrayList<>();
	private final Map<String, SourceIdentity> lastPolled = new ConcurrentHashMap<>();
	private final Map<String, OutputSync> lastOutputSync = new ConcurrentHashMap<>();
	private final Map<String, OutputSync> lastOutputFailure = new ConcurrentHashMap<>();
	private final Map<String, Long> lastEvaluationLog = new ConcurrentHashMap<>();
	private final Map<String, Long> lastHealthLog = new ConcurrentHashMap<>();
	private long lastUnconfiguredCheckNanos;
	private volatile AppliedConfiguration appliedConfiguration;

	@Reference
	private BmsDatabase database;

	private ScheduledExecutorService executor;

	@Reference(service = BmsMonitoringSnapshotProvider.class, cardinality = ReferenceCardinality.MULTIPLE,
			policy = ReferencePolicy.DYNAMIC)
	protected void addMonitoringProvider(BmsMonitoringSnapshotProvider provider) {
		this.providers.addIfAbsent(provider);
	}

	protected void removeMonitoringProvider(BmsMonitoringSnapshotProvider provider) {
		this.providers.remove(provider);
		this.lastPolled.remove(provider.stringKey());
		this.lastOutputSync.remove(provider.stringKey());
		this.lastOutputFailure.remove(provider.stringKey());
		this.lastEvaluationLog.remove(provider.stringKey());
		this.lastHealthLog.remove(provider.stringKey());
	}

	@Activate
	protected synchronized void activate(AlarmConfig config) {
		this.apply(config);
	}

	@Modified
	protected synchronized void modified(AlarmConfig config) {
		try {
			this.apply(config);
		} catch (IllegalArgumentException e) {
			this.log.error("Invalid monitoring alarm configuration; keeping the active processor", e);
		}
	}

	@Deactivate
	protected synchronized void deactivate() {
		this.stop();
		this.appliedConfiguration = null;
	}

	@Override
	public AlarmProcessorRuntime.State runtimeState() {
		var active = this.appliedConfiguration;
		if (active == null) return null;
		return new AlarmProcessorRuntime.State(active.settings(), active.debugLoggingEnabled(), active.running(),
				this.database.isAvailable(), this.providers.size());
	}

	@Override
	public List<AlarmOccurrence> list(String stringKey, boolean includeCleared, int offset, int limit)
			throws SQLException {
		return this.listWithCheckpoint(stringKey, includeCleared, offset, limit).alarms();
	}

	@Override
	public AlarmListResult listWithCheckpoint(String stringKey, boolean includeCleared, int offset, int limit)
			throws SQLException {
		return this.listWithCheckpoint(stringKey, includeCleared, offset, limit, AlarmFilter.none());
	}

    @Override public AlarmListResult listWithCheckpoint(String key, boolean cleared, int offset, int limit,
            AlarmFilter filter) throws SQLException {
        var store = new MonitoringAlarmStore(this.database);
		return this.database.usesR3Schema() ? store.listR3(key, cleared, offset, limit, filter)
				: store.listWithCheckpoint(key, cleared, offset, limit, filter);
    }
	@Override
	public ClearHistoryResult clearHistory(io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal actor) throws SQLException {
		return new io.openems.edge.bms.service.alarms.implement.persistence.AlarmHistoryClearStore(this.database).clear(actor);
	}

	@Override
	public AcknowledgeResult acknowledge(long occurrenceId, String actor,
			Instant acknowledgedAt) throws SQLException {
		return new MonitoringAlarmStore(this.database).acknowledge(occurrenceId, actor, acknowledgedAt);
	}

	private void apply(AlarmConfig config) {
		var previous = this.appliedConfiguration;
		AlarmProcessorSettings settings;
		try {
			settings = AlarmLifecyclePolicy.settings(config);
		} catch (IllegalArgumentException e) {
			if (config.enabled()) throw e;
			// An explicit disable still takes effect when another setting is invalid.
			this.log.warn("Disabling BMS monitoring alarm processor with invalid settings", e);
			var lastValid = previous == null ? AlarmProcessorSettings.defaults() : previous.settings();
			settings = new AlarmProcessorSettings(false, lastValid.pollSeconds(), lastValid.clearSamples(),
					lastValid.recoveryMargins());
		}
		boolean debug = config.debugLoggingEnabled();
		if (previous != null && settings.equals(previous.settings()) && settings.enabled() == previous.running()) {
			if (debug != previous.debugLoggingEnabled()) this.clearDebugLogTimers();
			this.appliedConfiguration = new AppliedConfiguration(settings, debug, previous.running());
			return;
		}
		var policy = AlarmLifecyclePolicy.fromSettings(settings);
		if (!this.stop()) {
			this.log.error("Monitoring alarm processor did not stop; refusing to overlap executors");
			if (previous != null) {
				this.appliedConfiguration = new AppliedConfiguration(previous.settings(), previous.debugLoggingEnabled(), false);
			}
			return;
		}
		this.lastPolled.clear();
		this.lastOutputSync.clear();
		this.lastOutputFailure.clear();
		this.clearDebugLogTimers();
		this.lastUnconfiguredCheckNanos = 0;
		if (!settings.enabled()) {
			this.appliedConfiguration = new AppliedConfiguration(settings, debug, false);
			return;
		}
		this.executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
			var thread = new Thread(runnable, "bms-monitoring-alarm-processor");
			thread.setDaemon(true);
			return thread;
		});
		this.executor.scheduleWithFixedDelay(() -> this.pollSafely(policy), 0, settings.pollSeconds(), TimeUnit.SECONDS);
		this.appliedConfiguration = new AppliedConfiguration(settings, debug, true);
	}

	private void pollSafely(AlarmLifecyclePolicy policy) {
		boolean databaseAvailable = this.database.isAvailable();
		if (this.debugEnabled() && (!databaseAvailable || this.providers.isEmpty())
				&& logDue(this.lastHealthLog, "*")) {
			this.log.info("BMS alarm debug processor databaseAvailable={} providers={}",
					databaseAvailable, this.providers.size());
		}
		if (!databaseAvailable) return;
		var store = new MonitoringAlarmStore(this.database);
		for (var provider : this.providers) {
			var stringKey = provider.stringKey();
			try {
				var frame = provider.latestFrame();
				if (frame == null || !frame.stringKey().equals(stringKey)) {
					if (this.debugEnabled() && logDue(this.lastHealthLog, stringKey)) {
						this.log.info("BMS alarm debug string={} result={}", stringKey,
								frame == null ? "WAITING_FOR_FRAME" : "FRAME_STRING_MISMATCH");
					}
					continue;
				}
				var identity = new SourceIdentity(frame.publicationGeneration(), frame.publicationRevision());
				boolean duplicate = identity.equals(this.lastPolled.get(stringKey));
				var trace = this.debugEnabled() && !duplicate && logDue(this.lastEvaluationLog, stringKey)
						? new EvaluationTrace() : null;
				var result = duplicate
						? MonitoringAlarmStore.ProcessResult.DUPLICATE
						: store.process(frame, policy, Instant.now(), provider.currentDeadbandA(),
								provider.snapshotFreshnessSeconds(), trace);
				if (this.debugEnabled() && (trace != null || (duplicate && logDue(this.lastHealthLog, stringKey)))) {
					this.log.info("BMS alarm debug string={} result={} source={}/{} publication={}/{} capturedAt={}"
							+ " stale={} currentQuality={} qualityWarning={} policyVersion={} voltage={}"
							+ " highVoltageThreshold={} lowVoltageThreshold={} evaluations={} {}",
							stringKey, result, frame.snapshotGeneration(), frame.snapshotSequence(),
							frame.publicationGeneration(), frame.publicationRevision(), frame.capturedAt(),
							frame.stale(), frame.currentQuality(), frame.qualityWarning(),
							frame.thresholds() == null ? null : frame.thresholds().policyVersion(),
							frame.string() == null ? null : frame.string().batteryVoltageV(),
							frame.thresholds() == null ? null : frame.thresholds().batteryVoltageHighV(),
							frame.thresholds() == null ? null : frame.thresholds().batteryVoltageLowV(),
							frame.alarmEvaluations(), trace == null ? "" : trace);
				}
				if (result == MonitoringAlarmStore.ProcessResult.WAITING_FOR_SOURCE) continue;
				if (result != MonitoringAlarmStore.ProcessResult.STRING_NOT_FOUND) {
					this.lastPolled.put(frame.stringKey(), identity);
					if (result == MonitoringAlarmStore.ProcessResult.PROCESSED
							|| result == MonitoringAlarmStore.ProcessResult.DUPLICATE) {
						this.syncSensorOutput(store, frame.stringKey());
					}
				} else {
					this.log.warn("Skipping monitoring alarms for unknown BMS string [{}]", frame.stringKey());
				}
			} catch (Exception e) {
				this.log.warn("Unable to process BMS monitoring alarms for [{}]", stringKey, e);
			}
		}
		// Outputs are fixed to string IDs, not to provider order. A string that
		// does not exist has no alarm source and its pin belongs at normal level.
		// A configured string without a processable frame keeps its current level.
		long now = System.nanoTime();
		if (this.lastUnconfiguredCheckNanos == 0
				|| now - this.lastUnconfiguredCheckNanos >= TimeUnit.SECONDS.toNanos(10)) {
			this.lastUnconfiguredCheckNanos = now;
			for (var key : List.of("str1", "str2")) {
				try {
					if (store.sensorOutputState(key) == SensorOutputState.STRING_NOT_FOUND) {
						this.syncSensorOutput(store, key);
					}
				} catch (Exception e) {
					this.log.warn("Unable to reconcile unconfigured GPIO alarm output for [{}]", key, e);
				}
			}
		}
	}

	private boolean debugEnabled() {
		var active = this.appliedConfiguration;
		return active != null && active.debugLoggingEnabled();
	}

	private void clearDebugLogTimers() {
		this.lastEvaluationLog.clear();
		this.lastHealthLog.clear();
	}

	private static boolean logDue(Map<String, Long> times, String key) {
		var last = times.get(key);
		long now = System.nanoTime();
		if (last != null && now - last < DEBUG_INTERVAL_NANOS) return false;
		times.put(key, now);
		return true;
	}

	private void syncSensorOutput(MonitoringAlarmStore store, String stringKey) throws Exception {
		int index = switch (stringKey) {
			case "str1" -> 1;
			case "str2" -> 2;
			default -> 0;
		};
		if (index == 0) return;
		var state = store.sensorOutputState(stringKey);
		if (state != SensorOutputState.ACTIVE && state != SensorOutputState.INACTIVE
				&& state != SensorOutputState.STRING_NOT_FOUND) return;
		var last = this.lastOutputSync.get(stringKey);
		long now = System.nanoTime();
		// A mode switch clears the helper's runtime marker. A bounded readback
		// retry restores it without invoking sudo on every duplicate frame poll.
		if (last != null && last.state() == state && now - last.checkedAtNanos() < TimeUnit.SECONDS.toNanos(10)) {
			return;
		}
		var failed = this.lastOutputFailure.get(stringKey);
		if (failed != null && failed.state() == state
				&& now - failed.checkedAtNanos() < TimeUnit.SECONDS.toNanos(10)) return;
		this.lastOutputFailure.put(stringKey, new OutputSync(state, now));
		var process = new ProcessBuilder("sudo", "-n", "/usr/local/sbin/maxiems-gpio", "drive").start();
		try (var input = process.getOutputStream()) {
			input.write(("{\"stringIndex\":" + index + ",\"alarm\":"
					+ (state == SensorOutputState.ACTIVE) + "}").getBytes(StandardCharsets.UTF_8));
		}
		if (!process.waitFor(5, TimeUnit.SECONDS)) {
			process.destroyForcibly();
			throw new IllegalStateException("GPIO alarm output helper timed out for " + stringKey);
		}
		var response = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		var parsed = JsonParser.parseString(response);
		var json = parsed.isJsonObject() ? parsed.getAsJsonObject() : new com.google.gson.JsonObject();
		if (process.exitValue() != 0 || !json.has("confirmed") || !json.get("confirmed").getAsBoolean()) {
			throw new IllegalStateException("GPIO alarm output was not confirmed for " + stringKey + ": "
					+ (json.has("errorCode") ? json.get("errorCode") : "HELPER_FAILED"));
		}
		var strings = json.getAsJsonObject("strings");
		var output = strings == null ? null : strings.getAsJsonObject(Integer.toString(index));
		if (output == null || !output.has("synchronized") || !output.get("synchronized").getAsBoolean()
				|| !output.has("alarm") || output.get("alarm").isJsonNull()
				|| output.get("alarm").getAsBoolean() != (state == SensorOutputState.ACTIVE)) {
			throw new IllegalStateException("GPIO alarm output readback did not match for " + stringKey);
		}
		this.lastOutputSync.put(stringKey, new OutputSync(state, now));
		this.lastOutputFailure.remove(stringKey);
	}

	private synchronized boolean stop() {
		if (this.executor == null) return true;
		this.executor.shutdownNow();
		try {
			if (!this.executor.awaitTermination(10, TimeUnit.SECONDS)) {
				this.log.error("Monitoring alarm processor did not stop within 10 seconds");
				return false;
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
		this.executor = null;
		return true;
	}

	private record SourceIdentity(UUID generation, long sequence) {
	}

	private record AppliedConfiguration(AlarmProcessorSettings settings, boolean debugLoggingEnabled, boolean running) {
	}

	private record OutputSync(SensorOutputState state, long checkedAtNanos) {
	}
}
