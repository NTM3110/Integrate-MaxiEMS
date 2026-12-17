package io.openems.edge.bms.service.iec104.contracts;

import java.io.IOException;

import io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.Settings;
import io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.State;

/** Persistent configuration and runtime readback for the BMS IEC 104 slave. */
public interface BmsIec104ServerService {

	State get() throws IOException;

	/** A null bind address retains the saved address or uses the listener default. */
	State update(Settings settings) throws IOException;
}
