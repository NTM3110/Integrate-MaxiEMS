package io.openems.edge.bms.service.monitoring.contracts;

import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;

import io.openems.edge.common.component.OpenemsComponent;

/** Atomic runtime boundary consumed by API, Modbus, persistence and alarms. */
public interface BmsMonitoringSnapshotProvider extends OpenemsComponent {

	String stringKey();

	BmsMonitoringSnapshot latestFrame();

	/** Number of configured cells even before the first monitoring frame. */
	default int configuredCellCount() {
		return 0;
	}

	/** Maximum age of a frame before its source is no longer current. */
    default double currentDeadbandA() { return 0.2; }
	default int snapshotFreshnessSeconds() {
		return 60;
	}
}
