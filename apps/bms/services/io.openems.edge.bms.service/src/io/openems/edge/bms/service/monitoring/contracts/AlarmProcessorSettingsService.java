package io.openems.edge.bms.service.monitoring.contracts;

import io.openems.edge.bms.service.monitoring.model.AlarmProcessorSettings;

/** Saved alarm processor configuration and health of the local alarm processor. */
public interface AlarmProcessorSettingsService {
	record State(AlarmProcessorSettings settings, boolean debugLoggingEnabled, boolean applied, boolean running,
			boolean databaseAvailable, int providerCount) {
	}

	State get() throws Exception;

	State update(AlarmProcessorSettings settings) throws Exception;

	State setDebugLogging(boolean enabled) throws Exception;
}
