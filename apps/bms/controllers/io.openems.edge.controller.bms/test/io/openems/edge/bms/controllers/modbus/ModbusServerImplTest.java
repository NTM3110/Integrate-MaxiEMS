package io.openems.edge.bms.controllers.modbus;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.ghgande.j2mod.modbus.slave.ModbusSlaveFactory;
import com.ghgande.j2mod.modbus.slave.ModbusSlaveType;

import io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.RuntimeState;

public class ModbusServerImplTest {

	@Test
	public void failedBindReleasesFactoryRegistrationAndCanRetrySamePort() throws Exception {
		var controller = new ModbusServerImpl();
		var occupied = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
		var port = occupied.getLocalPort();
		var enabled = new AtomicBoolean(true);
		var dataAlarmMask = new AtomicInteger(0x07ff);
		var config = (Config) Proxy.newProxyInstance(Config.class.getClassLoader(), new Class<?>[] { Config.class },
				(proxy, method, args) -> switch (method.getName()) {
				case "enabled" -> enabled.get();
				case "port" -> port;
				case "bindAddress" -> InetAddress.getLoopbackAddress().getHostAddress();
				case "dataAlarmMask" -> dataAlarmMask.get();
				default -> method.getDefaultValue();
				});

		try (occupied) {
			controller.activate(null, config);
			assertEquals(RuntimeState.ERROR, controller.runtimeState());
			assertNull(ModbusSlaveFactory.getSlave(ModbusSlaveType.TCP, port));

			occupied.close();
			controller.modified(null, config);
			assertEquals(RuntimeState.ACTIVE, controller.runtimeState());
			var listener = ModbusSlaveFactory.getSlave(ModbusSlaveType.TCP, port);
			dataAlarmMask.set(0);
			controller.modified(null, config);
			assertSame(listener, ModbusSlaveFactory.getSlave(ModbusSlaveType.TCP, port));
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
