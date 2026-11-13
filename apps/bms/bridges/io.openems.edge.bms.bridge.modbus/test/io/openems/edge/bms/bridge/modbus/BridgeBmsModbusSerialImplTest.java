package io.openems.edge.bms.bridge.modbus;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.CompletedBatch;
import io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.Outcome;
import io.openems.edge.common.startstop.StartStop;

public class BridgeBmsModbusSerialImplTest {
	@Test
	public void markerIsVisibleOnlyAfterTheFollowingProcessImageSwitch() {
		var bridge = new BridgeBmsModbusSerialImpl();
		var batch = new CompletedBatch("generation", 1, 1000, 2000, Map.of("ta1", Outcome.SUCCESS));
		bridge.beforeProcessImage();
		bridge.acceptCompletedBatch(batch);
		bridge.afterProcessImage();
		assertNull(bridge.getCompletedBatch());
		assertFalse(bridge.acknowledgeProcessed("generation", 1));
		bridge.beforeProcessImage();
		bridge.afterProcessImage();
		assertEquals(batch, bridge.getCompletedBatch());
		assertFalse(bridge.acknowledgeProcessed("other", 1));
		assertTrue(bridge.acknowledgeProcessed("generation", 1));
	}

	@Test
	public void pollingCannotAcquireSerialPortAfterStopWinsTheHandoff() throws Exception {
		var bridge = new BridgeBmsModbusSerialImpl();
		var transaction = new FutureTask<>(bridge::getNewModbusTransaction);
		var polling = Thread.ofVirtual().unstarted(transaction);
		synchronized (bridge) {
			polling.start();
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
			while (polling.getState() != Thread.State.BLOCKED && !transaction.isDone()
					&& System.nanoTime() < deadline) {
				Thread.sleep(1);
			}
			assertEquals(Thread.State.BLOCKED, polling.getState());
			bridge.setStartStop(StartStop.STOP);
		}
		assertNull(transaction.get(3, TimeUnit.SECONDS));
	}
}
