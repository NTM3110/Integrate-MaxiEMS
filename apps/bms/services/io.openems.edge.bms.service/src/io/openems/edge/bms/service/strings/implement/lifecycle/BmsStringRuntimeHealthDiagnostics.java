package io.openems.edge.bms.service.strings.implement.lifecycle;

import static io.openems.edge.bms.service.strings.model.BmsStringModels.MAX_CELL_QUANTITY;

import java.util.ArrayList;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import io.openems.edge.bms.service.calculation.contracts.BmsStringCalculator;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot;
import io.openems.edge.bms.service.strings.contracts.StringManagementOperations.RuntimeHealth;
import io.openems.edge.bms.service.strings.model.BmsStringModels.Definition;
import io.openems.edge.bms.drivers.huasu.ta.BmsHuasuTa;
import io.openems.edge.bms.drivers.huasu.tc.BmsHuasuTc;
import io.openems.edge.common.component.ComponentManager;
import io.openems.edge.common.component.OpenemsComponent;

/** Current, read-only component readiness and independently qualified physical data. */
@Component(service = BmsStringRuntimeHealthDiagnostics.class)
public class BmsStringRuntimeHealthDiagnostics {
	private static final long FRESH_MS = 60_000;
	@Reference private ComponentManager componentManager;

	public RuntimeHealth read(Definition definition) { return this.read(definition, System.currentTimeMillis()); }

	RuntimeHealth read(Definition definition, long now) {
		if (definition.cellQty() < 1 || definition.cellQty() > MAX_CELL_QUANTITY) {
			throw new IllegalArgumentException("Invalid configured cell count");
		}
		var ready = new ArrayList<Integer>();
		for (int cell = 1; cell <= definition.cellQty(); cell++) {
			if (this.ready("bmsHuasuTa-" + definition.id() + "-cell" + cell, BmsHuasuTa.class)) ready.add(cell);
		}
		boolean tcReady = this.ready("bmsHuasuTc-" + definition.id(), BmsHuasuTc.class);
		BmsCalculationSnapshot snapshot = null;
		try {
			BmsStringCalculator calculator = this.componentManager.getComponent("ctrlBmsHuasuCalc-" + definition.id());
			if (calculator != null && calculator.isEnabled()) snapshot = calculator.latestSnapshot();
		} catch (Exception unavailable) { /* No calculation source yet; component readiness remains independent. */ }
		boolean matching = snapshot != null && snapshot.configuredCellCount() == definition.cellQty();
		boolean fresh = matching && fresh(snapshot.capturedAt(), now);
		int available = 0;
		if (fresh) for (var index : ready) {
			var cell = snapshot.cells().get(index);
			if (cell != null && cell.quality() == BmsCalculationSnapshot.CellQuality.FRESH
					&& cell.availabilityWarning() == null && fresh(cell.measuredAt(), now)
					&& finite(cell.voltage()) && finite(cell.temperature()) && cell.internalResistance() != null) available++;
		}
		String tcState = snapshot == null ? "PENDING" : !fresh ? "UNAVAILABLE"
				: tcReady && snapshot.currentQuality() == BmsCalculationSnapshot.CurrentQuality.FRESH
					&& snapshot.currentWarning() == null && fresh(snapshot.currentMeasuredAt(), now)
					&& finite(snapshot.stringCurrent()) && finite(snapshot.ambientTemperature()) ? "AVAILABLE" : "UNAVAILABLE";
		return new RuntimeHealth(definition.cellQty(), ready.size() == definition.cellQty() && tcReady,
				java.util.List.copyOf(ready), tcReady, available, tcState,
				snapshot == null ? null : snapshot.sequence(), snapshot == null ? null : snapshot.capturedAt());
	}

	private boolean ready(String id, Class<? extends OpenemsComponent> type) {
		try { OpenemsComponent component = this.componentManager.getComponent(id);
			return type.isInstance(component) && component.isEnabled();
		} catch (Exception unavailable) { return false; }
	}
	private static boolean fresh(Long timestamp, long now) { return timestamp != null && now >= timestamp && now - timestamp < FRESH_MS; }
	private static boolean finite(Double value) { return value != null && Double.isFinite(value); }
}
