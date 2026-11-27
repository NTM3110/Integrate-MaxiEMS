package io.openems.edge.bms.service.calculation.contracts;

import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot;

import io.openems.edge.common.component.OpenemsComponent;

/**
 * Runtime boundary between the always-active BMS API bundle and a dedicated
 * per-string calculator component supplied by the calculator bundle.
 */
public interface BmsStringCalculator extends OpenemsComponent {
	BmsCalculationSnapshot latestSnapshot();

	/** A complete configured acquisition was attempted, even if every device failed. */
	default boolean firstAcquisitionBatchComplete() { return this.latestSnapshot() != null; }
	String lastCalculationError();
	double cellCutoffVoltage();
	double cellFloatVoltage();
	int ratedResistanceUohm();
	int consecutiveSnapshotFailures();
}
