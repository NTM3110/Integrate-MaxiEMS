package io.openems.edge.bms.service.io.contracts;

import java.util.List;
import io.openems.edge.bms.service.io.model.IoModuleModels.Connection;
import io.openems.edge.bms.service.io.model.IoModuleModels.SerialSettings;
import io.openems.edge.bms.service.io.model.IoModuleModels.Slot;
import io.openems.edge.bms.service.io.model.IoModuleModels.Config;
import io.openems.edge.bms.service.io.model.IoModuleModels.Envelope;
import io.openems.edge.bms.service.io.model.IoModuleModels.Mode;

/** Read-only status and administrator commands for one four-channel relay module. */
public interface BmsIoModuleService {
	Envelope get() throws Exception;
	Envelope testConnection(long expectedVersion) throws Exception;
	Envelope saveConnection(long expectedVersion,Connection connection) throws Exception;
	Envelope saveControl(long expectedVersion,Mode mode,long expectedModeVersion,List<Slot> slots) throws Exception;
	Envelope saveSerial(long expectedVersion,SerialSettings settings) throws Exception;
	Envelope save(long expectedVersion, Config config) throws Exception;
	Envelope save(long expectedVersion,Config config,Mode mode,long expectedModeVersion) throws Exception;
	Envelope setMode(Mode mode, long expectedModeVersion) throws Exception;
	Envelope setOutput(int channel, boolean value, long expectedModeVersion) throws Exception;
}
