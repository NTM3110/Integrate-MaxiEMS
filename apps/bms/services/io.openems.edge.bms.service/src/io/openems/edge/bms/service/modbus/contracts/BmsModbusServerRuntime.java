package io.openems.edge.bms.service.modbus.contracts;

import io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.RuntimeState;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringModbusMap;

/** Runtime status published by the transport-owning controller. */
public interface BmsModbusServerRuntime {

	RuntimeState runtimeState();

	String runtimeError();

	default int dataAlarmSelection() {
		return BmsMonitoringModbusMap.ALL_DATA_ALARM_MASK;
	}
}
