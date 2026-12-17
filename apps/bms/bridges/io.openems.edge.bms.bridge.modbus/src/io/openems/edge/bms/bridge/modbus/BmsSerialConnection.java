package io.openems.edge.bms.bridge.modbus;

import com.ghgande.j2mod.modbus.net.SerialConnection;
import com.ghgande.j2mod.modbus.util.SerialParameters;

class BmsSerialConnection extends SerialConnection {

	BmsSerialConnection(SerialParameters parameters) {
		super(parameters);
	}

	boolean requiresReconnect(Exception error) {
		return !this.isOpen() || error instanceof SerialPortFailure failure && failure.connection == this;
	}

	@Override
	public int readBytes(byte[] buffer, int count) {
		return this.checkReadResult(super.readBytes(buffer, count));
	}

	final int checkReadResult(int received) {
		// j2mod reports a short response and a negative native read as the same
		// ModbusIOException. Preserve the distinction before it wraps the result.
		if (received < 0) {
			throw new SerialPortFailure(this, "Serial port read failed: " + received);
		}
		return received;
	}

	@Override
	public int writeBytes(byte[] buffer, int count) {
		return this.checkWriteResult(super.writeBytes(buffer, count), count);
	}

	final int checkWriteResult(int written, int count) {
		// j2mod's RTU transport ignores the return value.
		if (written != count) {
			throw new SerialPortFailure(this, "Serial port write failed: wrote " + written + " of " + count + " bytes");
		}
		return written;
	}

	private static final class SerialPortFailure extends RuntimeException {
		private static final long serialVersionUID = 1L;
		private final transient BmsSerialConnection connection;

		private SerialPortFailure(BmsSerialConnection connection, String message) {
			super(message);
			this.connection = connection;
		}
	}
}
