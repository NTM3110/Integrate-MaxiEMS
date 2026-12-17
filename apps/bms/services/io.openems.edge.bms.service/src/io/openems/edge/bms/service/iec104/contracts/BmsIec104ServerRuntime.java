package io.openems.edge.bms.service.iec104.contracts;

import java.util.List;

import io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.Point;
import io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.RuntimeState;

/** Readback from the component that owns the IEC 104 listener. */
public interface BmsIec104ServerRuntime {

	RuntimeState runtimeState();

	List<Point> pointMap();
}
