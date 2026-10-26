package io.openems.edge.bms.bridge.modbus.api;

/** Controls the amount of per-cell logging emitted by the BMS batch worker. */
public enum BatchLogMode {
	ALL_CELL_RESULTS,
	SUMMARY_AND_FAILURES
}
