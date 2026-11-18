package io.openems.edge.bms.controllers.modbus;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Test;

import com.ghgande.j2mod.modbus.slave.ModbusSlaveFactory;
import com.ghgande.j2mod.modbus.slave.ModbusSlaveType;

import io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.RuntimeState;

public class ControllerBmsModbusTcpImplTest {

	@Test
	public void failedBindReleasesFactoryRegistrationAndCanRetrySamePort() throws Exception {
		var controller = new ControllerBmsModbusTcpImpl();
		var occupied = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
		var port = occupied.getLocalPort();
		var enabled = new AtomicBoolean(true);
		var config = (Config) Proxy.newProxyInstance(Config.class.getClassLoader(), new Class<?>[] { Config.class },
				(proxy, method, args) -> switch (method.getName()) {
				case "enabled" -> enabled.get();
				case "port" -> port;
				case "bindAddress" -> InetAddress.getLoopbackAddress().getHostAddress();
				default -> method.getDefaultValue();
				});

		try (occupied) {
			controller.activate(null, config);
			assertEquals(RuntimeState.ERROR, controller.runtimeState());
			assertNull(ModbusSlaveFactory.getSlave(ModbusSlaveType.TCP, port));

			occupied.close();
			controller.modified(null, config);
			assertEquals(RuntimeState.ACTIVE, controller.runtimeState());
			enabled.set(false);
			controller.modified(null, config);
			assertEquals(RuntimeState.DISABLED, controller.runtimeState());
			try (var reused = new ServerSocket(port, 1, InetAddress.getLoopbackAddress())) {
				assertEquals(port, reused.getLocalPort());
			}
		} finally {
			controller.deactivate();
			var cached = ModbusSlaveFactory.getSlave(ModbusSlaveType.TCP, port);
			if (cached != null) {
				cached.close();
			}
		}
	}
}
