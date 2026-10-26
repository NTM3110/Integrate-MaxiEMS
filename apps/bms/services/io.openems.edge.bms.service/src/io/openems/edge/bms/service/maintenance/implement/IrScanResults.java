package io.openems.edge.bms.service.maintenance.implement;

import java.util.ArrayList;
import java.util.List;

import io.openems.edge.bms.service.maintenance.contracts.BmsMaintenanceService.IrScanLoop;

/** Keeps pass failures separate from TA modules that never answered. */
final class IrScanResults {
	private final int startId;
	private final int endId;
	private final int loops;
	private final int[] successes = new int[248];
	private final int[] failures = new int[248];
	private final List<IrScanLoop> results = new ArrayList<>();

	IrScanResults(int startId, int endId, int loops) {
		this.startId = startId;
		this.endId = endId;
		this.loops = loops;
	}

	void success(int id) {
		this.successes[id]++;
	}

	void failure(int id) {
		this.failures[id]++;
	}

	IrScanLoop finishLoop(int loop, List<Integer> activeIds, List<Integer> missingIds) {
		var result = new IrScanLoop(loop, List.copyOf(activeIds), List.copyOf(missingIds));
		this.results.add(result);
		return result;
	}

	List<IrScanLoop> results() {
		return List.copyOf(this.results);
	}

	List<Integer> activeIds() {
		var ids = new ArrayList<Integer>();
		for (int id = this.startId; id <= this.endId; id++) {
			if (this.successes[id] > 0) {
				ids.add(id);
			}
		}
		return ids;
	}

	List<Integer> intermittentIds() {
		return this.idsWith(true, true);
	}

	List<Integer> missingIds() {
		return this.results.size() == this.loops ? this.idsWith(false, true) : List.of();
	}

	private List<Integer> idsWith(boolean success, boolean failure) {
		var ids = new ArrayList<Integer>();
		for (int id = this.startId; id <= this.endId; id++) {
			if ((this.successes[id] > 0) == success && (this.failures[id] > 0) == failure) {
				ids.add(id);
			}
		}
		return ids;
	}
}
