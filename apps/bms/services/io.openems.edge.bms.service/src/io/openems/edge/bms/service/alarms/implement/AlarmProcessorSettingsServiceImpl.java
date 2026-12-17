package io.openems.edge.bms.service.alarms.implement;

import java.util.Dictionary;
import java.util.EnumMap;
import java.util.Hashtable;

import org.osgi.framework.Constants;
import org.osgi.service.cm.ConfigurationAdmin;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.component.annotations.ReferenceCardinality;
import org.osgi.service.component.annotations.ReferencePolicy;

import io.openems.edge.bms.service.monitoring.contracts.AlarmProcessorSettingsService;
import io.openems.edge.bms.service.monitoring.model.AlarmProcessorSettings;
import io.openems.edge.bms.service.monitoring.model.AlarmProcessorSettings.Margin;

@Component(service = AlarmProcessorSettingsService.class)
public final class AlarmProcessorSettingsServiceImpl implements AlarmProcessorSettingsService {
	private static final AlarmProcessorSettings DEFAULTS = AlarmProcessorSettings.defaults();

	@Reference
	private ConfigurationAdmin configurationAdmin;
	@Reference(cardinality = ReferenceCardinality.OPTIONAL, policy = ReferencePolicy.DYNAMIC)
	private volatile AlarmProcessorRuntime runtime;

	@Override
	public synchronized State get() throws Exception {
		var configs = this.configurationAdmin.listConfigurations("(" + Constants.SERVICE_PID + "="
				+ AlarmConfig.PID + ")");
		var properties = configs == null || configs.length == 0 ? null : configs[0].getProperties();
		return this.state(properties);
	}

	@Override
	public synchronized State update(AlarmProcessorSettings settings) throws Exception {
		var configuration = this.configurationAdmin.getConfiguration(AlarmConfig.PID, "?");
		var properties = copyProperties(configuration.getProperties());
		properties.put("enabled", settings.enabled());
		properties.put("pollSeconds", settings.pollSeconds());
		properties.put("clearSamples", settings.clearSamples());
		settings.recoveryMargins().forEach((margin, value) -> properties.put(margin.property(), value));
		configuration.updateIfDifferent(properties);
		return this.state(configuration.getProperties());
	}

	@Override
	public synchronized State setDebugLogging(boolean enabled) throws Exception {
		var configuration = this.configurationAdmin.getConfiguration(AlarmConfig.PID, "?");
		var properties = copyProperties(configuration.getProperties());
		properties.put("debugLoggingEnabled", enabled);
		configuration.updateIfDifferent(properties);
		return this.state(configuration.getProperties());
	}

	private State state(Dictionary<String, Object> properties) {
		var margins = new EnumMap<Margin, Double>(Margin.class);
		for (var margin : Margin.values()) {
			margins.put(margin, number(properties, margin.property(), DEFAULTS.recoveryMargins().get(margin)));
		}
		var settings = new AlarmProcessorSettings(flag(properties, "enabled", DEFAULTS.enabled()),
				integer(properties, "pollSeconds", DEFAULTS.pollSeconds()),
				integer(properties, "clearSamples", DEFAULTS.clearSamples()), margins);
		boolean debugLogging = flag(properties, "debugLoggingEnabled", false);
		var current = this.runtime;
		var active = current == null ? null : current.runtimeState();
		if (active == null) {
			return new State(settings, debugLogging, false, false, false, 0);
		}
		boolean applied = settings.equals(active.settings()) && debugLogging == active.debugLoggingEnabled()
				&& settings.enabled() == active.running();
		return new State(settings, debugLogging, applied, active.running(), active.databaseAvailable(),
				active.providerCount());
	}

	private static Dictionary<String, Object> copyProperties(Dictionary<String, Object> existing) {
		var properties = new Hashtable<String, Object>();
		if (existing != null) {
			existing.keys().asIterator().forEachRemaining(key -> properties.put(key, existing.get(key)));
		}
		return properties;
	}

	private static int integer(Dictionary<String, Object> properties, String key, int fallback) {
		var value = properties == null ? null : properties.get(key);
		return value == null ? fallback : Integer.parseInt(value.toString());
	}

	private static double number(Dictionary<String, Object> properties, String key, double fallback) {
		var value = properties == null ? null : properties.get(key);
		return value == null ? fallback : Double.parseDouble(value.toString());
	}

	private static boolean flag(Dictionary<String, Object> properties, String key, boolean fallback) {
		var value = properties == null ? null : properties.get(key);
		return value == null ? fallback : Boolean.parseBoolean(value.toString());
	}
}
