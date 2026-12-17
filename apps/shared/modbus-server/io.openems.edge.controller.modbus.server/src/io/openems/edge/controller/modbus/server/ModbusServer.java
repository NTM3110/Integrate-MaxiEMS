package io.openems.edge.controller.modbus.server;

import java.net.InetAddress;
import java.util.Objects;

import com.ghgande.j2mod.modbus.Modbus;
import com.ghgande.j2mod.modbus.procimg.ProcessImage;
import com.ghgande.j2mod.modbus.slave.ModbusSlave;
import com.ghgande.j2mod.modbus.slave.ModbusSlaveFactory;
import com.ghgande.j2mod.modbus.slave.ModbusSlaveType;
import com.ghgande.j2mod.modbus.util.SerialParameters;

/** A TCP or Serial RTU listener backed by the application's register image. */
public final class ModbusServer implements AutoCloseable {

	private final ProcessImage processImage;
	private ModbusSlave slave;

	public ModbusServer(ProcessImage processImage) {
		this.processImage = Objects.requireNonNull(processImage);
	}

	public synchronized void startTcp(InetAddress bindAddress, int port, int unitId) throws Exception {
		this.requireStopped(unitId);
		if (port < 1 || port > 65535) {
			throw new IllegalArgumentException("Invalid Modbus TCP port");
		}
		synchronized (ModbusSlaveFactory.class) {
			if (ModbusSlaveFactory.getSlave(ModbusSlaveType.TCP, port) != null) {
				throw new IllegalStateException("TCP port already has a Modbus listener");
			}
			this.slave = ModbusSlaveFactory.createTCPSlave(bindAddress, port, 10, false, 60);
		}
		this.open(unitId);
	}

	public synchronized void startRtu(SerialParameters parameters, int unitId) throws Exception {
		this.requireStopped(unitId);
		var portName = parameters.getPortName();
		if (portName == null || portName.isBlank()) {
			throw new IllegalArgumentException("Serial device path is missing");
		}
		parameters.setEncoding(Modbus.SERIAL_ENCODING_RTU);
		synchronized (ModbusSlaveFactory.class) {
			if (ModbusSlaveFactory.getSlave(ModbusSlaveType.SERIAL, portName) != null) {
				throw new IllegalStateException("Serial port already has a Modbus listener");
			}
			this.slave = ModbusSlaveFactory.createSerialSlave(parameters);
		}
		this.open(unitId);
	}

	private void requireStopped(int unitId) {
		if (this.slave != null) {
			throw new IllegalStateException("Modbus server is already started");
		}
		if (unitId < 1 || unitId > 247) {
			throw new IllegalArgumentException("Invalid Modbus unit ID");
		}
	}

	private void open(int unitId) throws Exception {
		try {
			this.slave.addProcessImage(unitId, this.processImage);
			this.slave.open();
		} catch (Exception error) {
			// The factory registers the slave before the listener opens.
			try {
				this.close();
			} catch (RuntimeException closeError) {
				error.addSuppressed(closeError);
			}
			throw error;
		}
	}

	@Override
	public synchronized void close() {
		if (this.slave != null) {
			this.slave.close();
			this.slave = null;
		}
	}
}
