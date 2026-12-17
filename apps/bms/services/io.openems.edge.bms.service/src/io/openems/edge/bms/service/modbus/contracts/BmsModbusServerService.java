package io.openems.edge.bms.service.modbus.contracts;

import java.util.List;

import io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.ServerState;
import io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.Transport;

/** Configures the single managed BMS Modbus server. */
public interface BmsModbusServerService {

	ServerState get() throws Exception;

	ServerState updateAlarmMapping(List<String> dataAlarmTypes) throws Exception;

	/** A null bind address retains the saved address or uses the listener default. */
	ServerState update(boolean enabled, Transport transport, int unitId, String bindAddress, int tcpPort, String serialPortId)
			throws Exception;
}
