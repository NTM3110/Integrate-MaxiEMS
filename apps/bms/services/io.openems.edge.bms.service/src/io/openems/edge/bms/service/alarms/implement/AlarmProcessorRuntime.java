package io.openems.edge.bms.service.alarms.implement;

import io.openems.edge.bms.service.monitoring.model.AlarmProcessorSettings;

public interface AlarmProcessorRuntime {
	record State(AlarmProcessorSettings settings, boolean debugLoggingEnabled, boolean running,
			boolean databaseAvailable, int providerCount) {
	}

	State runtimeState();
}
