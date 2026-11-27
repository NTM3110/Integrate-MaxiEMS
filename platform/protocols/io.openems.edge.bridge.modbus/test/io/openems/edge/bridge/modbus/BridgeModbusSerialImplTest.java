package io.openems.edge.bridge.modbus;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.management.ManagementFactory;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

import io.openems.edge.bridge.modbus.api.LogVerbosity;
import io.openems.edge.bridge.modbus.api.Parity;
import io.openems.edge.bridge.modbus.api.Stopbit;
import io.openems.edge.common.startstop.StartStop;
import io.openems.edge.common.startstop.StartStoppable;
import io.openems.edge.common.test.AbstractComponentTest.TestCase;
import io.openems.edge.common.test.ComponentTest;

public class BridgeModbusSerialImplTest {
	@Test
	public void reconfigurationCannotPublishNewSerialSettingsBeforeClosingOldConnection() throws Exception {
		var sut = new BridgeModbusSerialImpl();
		var test = new ComponentTest(sut).activate(serialConfig("/dev/test-old", 9600));
		var next = serialConfig("/dev/test-new", 19200);
		var context = io.openems.edge.common.test.DummyComponentContext.from(next);
		var insideApply = new CountDownLatch(1);
		var releaseApply = new CountDownLatch(1);
		var proxy = (ConfigSerial) java.lang.reflect.Proxy.newProxyInstance(ConfigSerial.class.getClassLoader(),
				new Class<?>[] { ConfigSerial.class }, (object, method, arguments) -> {
					if (method.getName().equals("portName")) {
						insideApply.countDown();
						if (!releaseApply.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
					}
					return method.invoke(next, arguments);
				});
		var modify = BridgeModbusSerialImpl.class.getDeclaredMethod("modified",
				org.osgi.service.component.ComponentContext.class, ConfigSerial.class);
		modify.setAccessible(true);
		var failure = new AtomicReference<Throwable>();
		var modifier = new Thread(() -> {
			try { modify.invoke(sut, context, proxy); } catch (Throwable error) { failure.set(error); }
		});
		var observerStarted = new CountDownLatch(1);
		var observedPort = new AtomicReference<String>();
		var observer = new Thread(() -> {
			observerStarted.countDown();
			synchronized (sut) { observedPort.set(sut.getPortName()); }
		});
		try {
			modifier.start();
			assertTrue(insideApply.await(1, TimeUnit.SECONDS));
			observer.start();
			assertTrue(observerStarted.await(1, TimeUnit.SECONDS));
			var threads = ManagementFactory.getThreadMXBean();
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
			boolean blockedOnBridge = false;
			while (System.nanoTime() < deadline && observedPort.get() == null) {
				var info = threads.getThreadInfo(observer.threadId());
				if (info != null && info.getThreadState() == Thread.State.BLOCKED
						&& info.getLockInfo() != null
						&& info.getLockInfo().getIdentityHashCode() == System.identityHashCode(sut)) {
					blockedOnBridge = true;
					break;
				}
				Thread.onSpinWait();
			}
			assertTrue("A transaction must not enter between serial reconfiguration and old connection close", blockedOnBridge);
			releaseApply.countDown();
			modifier.join(2000);
			observer.join(2000);
			assertFalse(modifier.isAlive());
			assertFalse(observer.isAlive());
			assertNull(failure.get());
			assertEquals("/dev/test-new", observedPort.get());
			assertEquals(19200, sut.getBaudrate());
		} finally {
			releaseApply.countDown();
			modifier.join(2000);
			observer.join(2000);
			test.deactivate();
		}
	}

	private static MyConfigSerial serialConfig(String port, int baud) {
		return MyConfigSerial.create().setId("modbus-test").setPortName(port).setBaudRate(baud)
				.setDatabits(8).setParity(Parity.NONE).setStopbits(Stopbit.ONE)
				.setLogVerbosity(LogVerbosity.NONE).setInvalidateElementsAfterReadErrors(1).build();
	}

	@Test
	public void test() throws Exception {
		final var sut = new BridgeModbusSerialImpl();
		new ComponentTest(sut) //
				.activate(MyConfigSerial.create() //
						.setId("modbus0") //
						.setPortName("/etc/ttyUSB0") //
						.setBaudRate(9600) //
						.setDatabits(8) //
						.setParity(Parity.NONE) //
						.setStopbits(Stopbit.ONE) //
						.setInvalidateElementsAfterReadErrors(1) //
						.setLogVerbosity(LogVerbosity.NONE) //
						.build()) //
				.next(new TestCase() //
						.output(StartStoppable.ChannelId.START_STOP, StartStop.UNDEFINED) //
						.onAfterProcessImage(() -> assertFalse(sut.isStopped()))) //
				.next(new TestCase() //
						.onBeforeProcessImage(() -> sut.setStartStop(StartStop.STOP)) //
						.output(StartStoppable.ChannelId.START_STOP, StartStop.STOP) //
						.onAfterProcessImage(() -> {
							assertTrue(sut.isStopped());
							assertNull(sut.getNewModbusTransaction());
						})) //
				.next(new TestCase() //
						.onBeforeProcessImage(() -> sut.setStartStop(StartStop.START)) //
						.output(StartStoppable.ChannelId.START_STOP, StartStop.START) //
						.onAfterProcessImage(() -> assertTrue(sut.isStarted()))) //
				.deactivate();
	}

}
