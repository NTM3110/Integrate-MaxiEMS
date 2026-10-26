package io.openems.edge.bms.bridge.modbus.api;

import io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.CompletedBatch;

/** Persistence gate for enabling retry backoff after a complete acquisition. */
public interface BmsFirstFullBatchStore {
	/**
	 * Saves the milestone after checking the configured source inventory.
	 *
	 * @param bridgeId serial bridge component ID
	 * @param batch completed acquisition batch
	 * @return true only after all configured sources succeeded and the milestone was committed
	 */
	boolean save(String bridgeId, CompletedBatch batch);
}
