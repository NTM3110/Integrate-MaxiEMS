package io.openems.edge.bms.service.io.implement;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;
import static org.mockito.Mockito.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.UUID;

import org.junit.After;
import org.junit.Before;
import org.junit.FixMethodOrder;
import org.junit.Test;
import org.junit.runners.MethodSorters;

import com.ghgande.j2mod.modbus.Modbus;
import com.ghgande.j2mod.modbus.io.ModbusSerialTransaction;
import com.ghgande.j2mod.modbus.io.ModbusSerialTransport;
import com.ghgande.j2mod.modbus.net.SerialConnection;
import com.ghgande.j2mod.modbus.util.SerialParameters;

import io.openems.edge.bms.service.io.model.IoModuleModels.Config;
import io.openems.edge.bms.service.io.model.IoModuleModels.Mode;
import io.openems.edge.bms.service.io.model.IoModuleModels.Slot;
import io.openems.edge.bridge.modbus.api.AbstractModbusBridge;
import io.openems.edge.bridge.modbus.api.BridgeModbusSerial;
import io.openems.edge.bridge.modbus.api.Parity;
import io.openems.edge.bridge.modbus.api.Stopbit;
import io.openems.edge.bridge.modbus.api.task.Task.ExecuteState;

/** Real RTU frames/CRC through a runner-owned PTY, never a physical serial device. */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class LonhandIoSerialIntegrationTest {

	private Path fixture;
	private String serialPort;
	private String caseId;
	private SerialConnection connection;
	private AbstractModbusBridge bridge;
	private IoRuntime runtime;
	private LonhandIoDevice.IoReadTask readCoils;
	private LonhandIoDevice.IoReadTask readInputs;
	private LonhandIoDevice.IoWriteTask write;

	@Before
	public void prepareRunnerOwnedPty() throws Exception {
		this.serialPort = System.getenv("BMS_IO_TEST_SERIAL_PORT");
		assumeTrue("Run with the isolated Python PTY fixture", this.serialPort != null);
		assertTrue("Physical serial devices must never be used by this fixture",
				this.serialPort.matches("/dev/pts/[0-9]+"));
		var directory = System.getenv("BMS_IO_TEST_FIXTURE_DIR");
		assertNotNull("The PTY runner must supply its fixture directory", directory);
		this.fixture = Path.of(directory).toRealPath();
		assertTrue(this.fixture.toString().startsWith("/tmp/io-lonhand-pty-"));
		var marker = this.fixture.resolve("fixture-owner");
		assertFalse(Files.isSymbolicLink(marker));
		assertEquals("lonhand-io-pty-v1\n" + this.serialPort + "\n", Files.readString(marker));
		this.caseId = UUID.randomUUID().toString();
		this.bridge = mock(AbstractModbusBridge.class, withSettings().extraInterfaces(BridgeModbusSerial.class,io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.class));
		var serialBridge = (BridgeModbusSerial) this.bridge;
		when(serialBridge.getPortName()).thenReturn(this.serialPort);
		when(serialBridge.getBaudrate()).thenReturn(9600);
		when(serialBridge.getDatabits()).thenReturn(8);
		when(serialBridge.getParity()).thenReturn(Parity.NONE);
		when(serialBridge.getStopbits()).thenReturn(Stopbit.ONE);
		when(this.bridge.getNewModbusTransaction()).thenAnswer(invocation -> {
			if (!this.connection.isOpen()) this.connection.open();
			((ModbusSerialTransport) this.connection.getModbusTransport()).setTimeout(180);
			return new ModbusSerialTransaction(this.connection);
		});
		doAnswer(invocation -> {
			if (this.connection != null) this.connection.close();
			return null;
		}).when(this.bridge).closeModbusConnection();
		this.openRuntime(254);
	}

	@After
	public void closeOnlyFixtureConnection() {
		if (this.connection != null) this.connection.close();
	}

	private void control(String mode, int unit) throws Exception {
		var temporary = this.fixture.resolve("control.next");
		Files.writeString(temporary, this.caseId + " " + unit + " " + mode + "\n");
		Files.move(temporary, this.fixture.resolve("control"), StandardCopyOption.REPLACE_EXISTING,
				StandardCopyOption.ATOMIC_MOVE);
	}

	private void openRuntime(int unit) throws Exception {
		if (this.connection != null) this.connection.close();
		this.control("NORMAL", unit);
		var parameters = new SerialParameters();
		parameters.setPortName(this.serialPort);
		parameters.setBaudRate(9600);
		parameters.setDatabits(8);
		parameters.setStopbits(1);
		parameters.setParity(0);
		parameters.setEncoding(Modbus.SERIAL_ENCODING_RTU);
		parameters.setEcho(false);
		parameters.disableRs485Control();
		this.connection = new SerialConnection(parameters);
		this.runtime = new IoRuntime();
		this.runtime.configure(new Config(1, true, this.serialPort, 9600, 8, "NONE", "ONE", unit,
				List.of(new Slot("str1", List.of("LOW_SOC")), new Slot("str2", List.of("LOW_SOC")))));
		var parent = mock(LonhandIoDevice.class);
		when(parent.getUnitId()).thenReturn(unit);
		this.readCoils = new LonhandIoDevice.IoReadTask(this.runtime, 1, true);
		this.readInputs = new LonhandIoDevice.IoReadTask(this.runtime, 1, false);
		this.write = new LonhandIoDevice.IoWriteTask(this.runtime, 1);
		this.readCoils.setParent(parent);
		this.readInputs.setParent(parent);
		this.write.setParent(parent);
	}

	private void readBoth() {
		assertTrue(this.readCoils.execute(this.bridge) instanceof ExecuteState.Ok);
		assertTrue(this.readInputs.execute(this.bridge) instanceof ExecuteState.Ok);
		assertEquals("ONLINE", this.runtime.status().connection());
	}

	private List<String> trace() throws Exception {
		return Files.readAllLines(this.fixture.resolve("trace")).stream()
				.filter(line -> line.startsWith(this.caseId + " ")).toList();
	}

	@Test
	public void aRealFramesUse254AndConfiguredAddressWithFourBitsAndCoilReadback() throws Exception {
		for (int unit : new int[] { 254, 7 }) {
			this.caseId = UUID.randomUUID().toString();
			this.openRuntime(unit);
			this.readBoth();
			assertEquals(Boolean.TRUE, this.runtime.status().outputs().get(0).actual());
			assertEquals(Boolean.FALSE, this.runtime.status().outputs().get(1).actual());
			assertEquals(Boolean.TRUE, this.runtime.status().inputs().get(1).value());
			assertEquals(Boolean.FALSE, this.runtime.status().inputs().get(0).value());
			this.runtime.sources(1, new Boolean[] { false, false, false, true },
					new String[] { "INACTIVE", "INACTIVE", "INACTIVE", "ACTIVE" },
					List.of(List.of(), List.of(), List.of(), List.of("SENSOR_MODULE_FAILURE")), true, null);
			this.runtime.mode(Mode.MANUAL_TEST, this.runtime.status().modeVersion());
			this.runtime.manual(4, true, this.runtime.status().modeVersion());
			assertTrue(this.write.execute(this.bridge) instanceof ExecuteState.Ok);
			assertFalse(this.runtime.status().outputs().get(3).confirmed());
			assertNull(this.runtime.status().outputs().get(3).actual());
			assertTrue(this.readCoils.execute(this.bridge) instanceof ExecuteState.Ok);
			assertEquals(Boolean.TRUE, this.runtime.status().outputs().get(3).actual());
			assertTrue(this.runtime.status().outputs().get(3).confirmed());
			this.runtime.manual(4, false, this.runtime.status().modeVersion());
			assertTrue(this.write.execute(this.bridge) instanceof ExecuteState.Ok);
			assertFalse(this.runtime.status().outputs().get(3).confirmed());
			assertTrue(this.readCoils.execute(this.bridge) instanceof ExecuteState.Ok);
			assertEquals(Boolean.FALSE, this.runtime.status().outputs().get(3).actual());
			assertTrue(this.runtime.status().outputs().get(3).confirmed());
			assertEquals("ACTIVE", this.runtime.status().outputs().get(3).sourceState());
			var frames = this.trace();
			assertEquals(6, frames.size());
			assertTrue(frames.get(0).contains(" " + unit + " 1 0 4 crc=valid"));
			assertTrue(frames.get(1).contains(" " + unit + " 2 0 4 crc=valid"));
			assertTrue(frames.get(2).contains(" " + unit + " 5 3 65280 crc=valid"));
			assertTrue(frames.get(4).contains(" " + unit + " 5 3 0 crc=valid"));
		}
	}

	@Test
	public void bBadCrcExceptionAndTimeoutInvalidateActualBits() throws Exception {
		for (String failure : List.of("BAD_CRC_READ", "EXCEPTION_INPUT", "TIMEOUT_READ")) {
			this.caseId = UUID.randomUUID().toString();
			this.openRuntime(254);
			this.readBoth();
			this.control(failure, 254);
			var result = failure.equals("EXCEPTION_INPUT") ? this.readInputs.execute(this.bridge)
					: this.readCoils.execute(this.bridge);
			assertTrue(failure, result instanceof ExecuteState.Error);
			assertEquals("OFFLINE", this.runtime.status().connection());
			assertNull(this.runtime.status().outputs().get(0).actual());
			assertNull(this.runtime.status().inputs().get(0).value());
			assertFalse(this.runtime.status().outputs().get(0).confirmed());
			assertEquals("Failed read must not be silently retried", 3, this.trace().size());
		}
	}

	@Test
	public void cLostWriteAcknowledgementNeverReplaysAfterReconnect() throws Exception {
		this.readBoth();
		this.runtime.mode(Mode.MANUAL_TEST, this.runtime.status().modeVersion());
		this.runtime.manual(2, true, this.runtime.status().modeVersion());
		this.control("DROP_WRITE", 254);
		assertTrue(this.write.execute(this.bridge) instanceof ExecuteState.Error);
		assertNull(this.runtime.status().outputs().get(1).actual());
		assertFalse(this.runtime.status().outputs().get(1).confirmed());
		this.control("NORMAL", 254);
		this.readBoth();
		assertEquals("The fake relay accepted the write even though its reply was lost", Boolean.TRUE,
				this.runtime.status().outputs().get(1).actual());
		assertTrue(this.write.execute(this.bridge) instanceof ExecuteState.NoOp);
		assertEquals(1, this.trace().stream().filter(line -> line.contains(" 254 5 ")).count());
	}

	@Test
	public void dPseudoTerminalHangupBecomesUnknown() throws Exception {
		this.readBoth();
		this.control("UNPLUG", 254);
		assertTrue(this.readCoils.execute(this.bridge) instanceof ExecuteState.Error);
		assertEquals("OFFLINE", this.runtime.status().connection());
		assertNull(this.runtime.status().outputs().get(0).actual());
		assertNull(this.runtime.status().inputs().get(0).value());
		assertEquals("The fixture must receive the request before hanging up its PTY", 3, this.trace().size());
	}
}
