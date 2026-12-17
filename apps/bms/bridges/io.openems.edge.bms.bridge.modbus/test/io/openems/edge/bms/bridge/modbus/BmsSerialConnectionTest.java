package io.openems.edge.bms.bridge.modbus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.lang.reflect.Field;

import org.junit.jupiter.api.Test;

import com.ghgande.j2mod.modbus.ModbusIOException;
import com.ghgande.j2mod.modbus.io.ModbusRTUTransport;
import com.ghgande.j2mod.modbus.util.SerialParameters;

import io.openems.edge.bridge.modbus.api.AbstractOpenemsModbusComponent;
import io.openems.edge.bridge.modbus.api.LogVerbosity;
import io.openems.edge.bridge.modbus.api.element.UnsignedWordElement;
import io.openems.edge.bridge.modbus.api.task.FC3ReadRegistersTask;
import io.openems.edge.bridge.modbus.api.task.Task.ExecuteState;
import io.openems.edge.common.startstop.StartStop;
import io.openems.edge.common.taskmanager.Priority;

public class BmsSerialConnectionTest {

	// The module's Gradle runner still discovers tests through JUnit 4.
	@org.junit.Test
	@Test
	public void reusesPortOnNoReplyAndClosesItOnNativeReadError() throws Exception {
		var connection = new TestSerialConnection();
		var bridge = bridgeWithOpenPort(connection);
		var field = connectionField();
		var task = readTask();

		for (int request = 0; request < 2; request++) {
			var result = assertInstanceOf(ExecuteState.Error.class, task.execute(bridge));
			assertInstanceOf(ModbusIOException.class, result.exception());
			assertSame(connection, field.get(bridge));
		}
		assertTrue(connection.isOpen());

		connection.readResult = -1;
		var result = assertInstanceOf(ExecuteState.Error.class, task.execute(bridge));
		assertTrue(result.exception().getMessage().contains("Serial port read failed"));
		assertFalse(connection.isOpen());
		assertNull(field.get(bridge));
	}

	@org.junit.Test
	@Test
	public void closesPortOnShortWriteWithoutWaitingForReply() throws Exception {
		var connection = new TestSerialConnection();
		connection.shortWrite = true;
		var bridge = bridgeWithOpenPort(connection);

		var result = assertInstanceOf(ExecuteState.Error.class, readTask().execute(bridge));
		assertTrue(result.exception().getMessage().contains("Serial port write failed"));
		assertEquals(0, connection.readCalls);
		assertFalse(connection.isOpen());
		assertNull(connectionField().get(bridge));
	}

	private static BridgeBmsModbusSerialImpl bridgeWithOpenPort(BmsSerialConnection connection) throws Exception {
		var bridge = new BridgeBmsModbusSerialImpl() {
			@Override
			public LogVerbosity getLogVerbosity() {
				return LogVerbosity.NONE;
			}

			@Override
			public int invalidateElementsAfterReadErrors() {
				return 1;
			}
		};
		bridge.setStartStop(StartStop.START);
		connectionField().set(bridge, connection);
		return bridge;
	}

	private static Field connectionField() throws NoSuchFieldException {
		var field = BridgeBmsModbusSerialImpl.class.getDeclaredField("connection");
		field.setAccessible(true);
		return field;
	}

	private static FC3ReadRegistersTask readTask() {
		var task = new FC3ReadRegistersTask(1, Priority.HIGH, new UnsignedWordElement(1));
		var module = mock(AbstractOpenemsModbusComponent.class);
		when(module.getUnitId()).thenReturn(1);
		task.setParent(module);
		return task;
	}

	/** Feeds native I/O results through the real j2mod RTU transport. */
	private static final class TestSerialConnection extends BmsSerialConnection {
		private final ModbusRTUTransport transport = new ModbusRTUTransport();
		private boolean open = true;
		private boolean shortWrite;
		private int readResult;
		private int readCalls;

		private TestSerialConnection() throws IOException {
			super(parameters());
			this.transport.setCommPort(this);
		}

		private static SerialParameters parameters() {
			var parameters = new SerialParameters();
			parameters.setBaudRate(9600);
			return parameters;
		}

		@Override
		public ModbusRTUTransport getModbusTransport() {
			return this.transport;
		}

		@Override
		public boolean isOpen() {
			return this.open;
		}

		@Override
		public void close() {
			this.open = false;
		}

		@Override
		public int readBytes(byte[] buffer, int count) {
			this.readCalls++;
			return this.checkReadResult(this.readResult);
		}

		@Override
		public int writeBytes(byte[] buffer, int count) {
			return this.checkWriteResult(this.shortWrite ? count - 1 : count, count);
		}
	}
}
