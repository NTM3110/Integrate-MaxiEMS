package io.openems.edge.bms.bridge.modbus.api;

import io.openems.edge.bridge.modbus.api.ModbusComponent;

/**
 * A component whose protocol selects the BMS bridge's exclusive I/O role.
 *
 * <p>I/O and battery protocols cannot be registered on the same bridge at the
 * same time. I/O reads and writes use its existing physical worker, but never
 * belong to an acquisition batch or its calculator acknowledgement.
 * Implementations must consume one-shot write intents before sending them and
 * reject callbacks from retired component/configuration incarnations.
 */
public interface BmsModbusAuxiliaryComponent extends ModbusComponent {
}
