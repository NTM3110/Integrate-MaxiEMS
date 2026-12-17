package io.openems.edge.bms.service.alarms.implement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Dictionary;
import java.util.Hashtable;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;
import org.osgi.service.cm.Configuration;
import org.osgi.service.cm.ConfigurationAdmin;

import io.openems.edge.bms.service.monitoring.model.AlarmProcessorSettings;
import io.openems.edge.bms.service.monitoring.model.AlarmProcessorSettings.Margin;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;

public class AlarmProcessorSettingsServiceImplTest {
	@Test
	public void defaultsDoNotCreateConfigurationAndMissingRuntimeIsVisible() throws Exception {
		var service = new AlarmProcessorSettingsServiceImpl();
		var admin = mock(ConfigurationAdmin.class);
		inject(service, "configurationAdmin", admin);
		var state = service.get();
		assertEquals(AlarmProcessorSettings.defaults(), state.settings());
		assertFalse(state.applied());
		assertFalse(state.running());
		assertFalse(state.databaseAvailable());
		assertEquals(0, state.providerCount());
		verify(admin, never()).getConfiguration(AlarmConfig.PID, "?");
	}

	@Test
	public void settingsAndDiagnosticsShareSingletonWithoutOverwritingEachOther() throws Exception {
		var service = new AlarmProcessorSettingsServiceImpl();
		var admin = mock(ConfigurationAdmin.class);
		var config = mock(Configuration.class);
		var runtime = mock(AlarmProcessorRuntime.class);
		var saved = new AtomicReference<Dictionary<String, Object>>(new Hashtable<>(Map.of("other", "keep")));
		when(admin.getConfiguration(AlarmConfig.PID, "?")).thenReturn(config);
		when(admin.listConfigurations("(service.pid=" + AlarmConfig.PID + ")")).thenReturn(new Configuration[]{config});
		when(config.getProperties()).thenAnswer(call -> saved.get());
		doAnswer(call -> {
			saved.set(call.getArgument(0));
			return true;
		}).when(config).updateIfDifferent(any());
		var defaults = AlarmProcessorSettings.defaults();
		when(runtime.runtimeState()).thenReturn(new AlarmProcessorRuntime.State(defaults, false, true, true, 2));
		inject(service, "configurationAdmin", admin);
		inject(service, "runtime", runtime);
		assertTrue(service.get().applied());
		assertTrue(service.get().databaseAvailable());
		assertEquals(2, service.get().providerCount());

		var edited = new AlarmProcessorSettings(true, 2, 3, Map.of(Margin.BATTERY_VOLTAGE_HIGH, 1.5));
		assertFalse(service.update(edited).applied());
		assertEquals("keep", saved.get().get("other"));
		assertEquals(1.5, saved.get().get(Margin.BATTERY_VOLTAGE_HIGH.property()));
		assertEquals(edited, service.setDebugLogging(true).settings());
		assertEquals(3, saved.get().get("clearSamples"));
		when(runtime.runtimeState()).thenReturn(new AlarmProcessorRuntime.State(edited, true, true, true, 2));
		assertTrue(service.get().applied());
		assertTrue(service.update(edited).debugLoggingEnabled());
		assertFalse(service.setDebugLogging(false).debugLoggingEnabled());
	}

	@Test
	public void disabledProcessorStopsEvenIfAnotherFelixSettingIsInvalid() throws Exception {
		var processor = new MonitoringAlarmProcessor();
		inject(processor, "database", mock(BmsDatabase.class));
		var enabled = mock(AlarmConfig.class);
		when(enabled.enabled()).thenReturn(true);
		when(enabled.pollSeconds()).thenReturn(1);
		when(enabled.clearSamples()).thenReturn(1);
		try {
			processor.activate(enabled);
			assertTrue(processor.runtimeState().running());
			processor.modified(mock(AlarmConfig.class));
			assertFalse(processor.runtimeState().running());
			assertFalse(processor.runtimeState().settings().enabled());
		} finally {
			processor.deactivate();
		}
	}

	private static void inject(Object service, String fieldName, Object value)
			throws ReflectiveOperationException {
		var field = service.getClass().getDeclaredField(fieldName);
		field.setAccessible(true);
		field.set(service, value);
	}
}
