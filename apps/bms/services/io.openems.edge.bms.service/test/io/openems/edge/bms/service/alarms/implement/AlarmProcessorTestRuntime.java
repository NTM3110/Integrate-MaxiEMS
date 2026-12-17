package io.openems.edge.bms.service.alarms.implement;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Dictionary;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.osgi.service.cm.Configuration;
import org.osgi.service.cm.ConfigurationAdmin;

import io.openems.edge.bms.service.monitoring.contracts.AlarmProcessorSettingsService;
import io.openems.edge.bms.service.monitoring.contracts.BmsMonitoringSnapshotProvider;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;

/** Exercises the real processor and executor with explicit delivery of ConfigAdmin updates. */
public final class AlarmProcessorTestRuntime implements AutoCloseable {
	private final MonitoringAlarmProcessor processor = new MonitoringAlarmProcessor();
	private final AlarmProcessorSettingsServiceImpl settings = new AlarmProcessorSettingsServiceImpl();
	private final AtomicReference<Dictionary<String, Object>> saved = new AtomicReference<>();
	private final AtomicReference<BmsMonitoringSnapshot> latest = new AtomicReference<>();
	private final AtomicReference<CountDownLatch> polls = new AtomicReference<>();
	private boolean activated;

	public AlarmProcessorTestRuntime(BmsDatabase database, String stringKey) throws Exception {
		var admin = mock(ConfigurationAdmin.class);
		var configuration = mock(Configuration.class);
		when(admin.getConfiguration(AlarmConfig.PID, "?")).thenReturn(configuration);
		when(admin.listConfigurations("(service.pid=" + AlarmConfig.PID + ")"))
				.thenReturn(new Configuration[] { configuration });
		when(configuration.getProperties()).thenAnswer(call -> this.saved.get());
		doAnswer(call -> {
			this.saved.set(call.getArgument(0));
			return true;
		}).when(configuration).updateIfDifferent(any());

		var provider = mock(BmsMonitoringSnapshotProvider.class);
		when(provider.stringKey()).thenReturn(stringKey);
		when(provider.latestFrame()).thenAnswer(call -> {
			var latch = this.polls.get();
			if (latch != null) latch.countDown();
			return this.latest.get();
		});
		when(provider.snapshotFreshnessSeconds()).thenReturn(60);
		when(provider.currentDeadbandA()).thenReturn(0.2);
		inject(this.processor, "database", database);
		inject(this.settings, "configurationAdmin", admin);
		inject(this.settings, "runtime", this.processor);
		this.processor.addMonitoringProvider(provider);
	}

	public AlarmProcessorSettingsService settings() {
		return this.settings;
	}

	public void applySavedConfiguration() {
		var properties = this.saved.get();
		var config = mock(AlarmConfig.class, invocation -> {
			var method = invocation.getMethod();
			var value = properties == null ? null : properties.get(method.getName());
			return value == null ? method.getDefaultValue() : value;
		});
		if (this.activated) {
			this.processor.modified(config);
		} else {
			this.processor.activate(config);
			this.activated = true;
		}
	}

	public void publish(BmsMonitoringSnapshot frame) {
		this.latest.set(frame);
	}

	public void awaitCompletedPoll() throws InterruptedException {
		// The second read proves that the single-thread scheduler completed the first poll.
		var latch = new CountDownLatch(2);
		this.polls.set(latch);
		try {
			if (!latch.await(10, TimeUnit.SECONDS)) {
				throw new AssertionError("Alarm processor did not complete a poll");
			}
		} finally {
			this.polls.set(null);
		}
	}

	@Override
	public void close() {
		this.processor.deactivate();
	}

	private static void inject(Object target, String name, Object value) throws ReflectiveOperationException {
		var field = target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		field.set(target, value);
	}
}
