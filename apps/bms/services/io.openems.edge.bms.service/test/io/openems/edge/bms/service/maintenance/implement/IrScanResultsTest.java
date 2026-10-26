package io.openems.edge.bms.service.maintenance.implement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

import io.openems.common.exceptions.OpenemsException;

public class IrScanResultsTest {
	@Test
	public void separatesIntermittentTaFromTaMissingInEveryLoop() {
		var results = new IrScanResults(1, 3, 2);
		results.success(1);
		results.success(2);
		results.failure(3);
		results.finishLoop(1, List.of(1, 2), List.of(3));
		assertEquals(List.of(), results.missingIds());

		results.failure(1);
		results.success(2);
		results.failure(3);
		results.finishLoop(2, List.of(2), List.of(1, 3));

		assertEquals(List.of(1, 2), results.activeIds());
		assertEquals(List.of(1), results.intermittentIds());
		assertEquals(List.of(3), results.missingIds());
		assertEquals(List.of(1, 3), results.results().get(1).missingIds());
	}

	@Test
	public void repeatedScanReadsEveryTaInEveryLoopAndKeepsPassFailures() {
		var service = new BmsMaintenanceServiceImpl();
		var reads = new AtomicInteger();
		service.scanRepeated(1, 2, 2, id -> {
			int call = reads.incrementAndGet();
			if (id == 2 || call == 3) throw new IOException("timeout");
			return 1;
		});
		var status = service.status();
		assertEquals(4, reads.get());
		assertEquals(List.of(1), status.activeIds());
		assertEquals(List.of(2), status.missingIds());
		assertEquals(List.of(1), status.intermittentIds());
		assertEquals(List.of(1, 2), status.scanResults().get(1).missingIds());
	}

	@Test
	public void rejectsScanLoopCountOutsideBoundedRange() {
		var service = new BmsMaintenanceServiceImpl();
		assertThrows(OpenemsException.class, () -> service.scanIr(1, 1, 2, 0));
		assertThrows(OpenemsException.class, () -> service.scanIr(1, 1, 2, 11));
		assertThrows(OpenemsException.class, () -> service.scanIr("modbus3", 1, 2, 1));
		assertThrows(OpenemsException.class, () -> service.scanIr("modbus0", 1, 2, 1, 20_001, 100));
		assertThrows(OpenemsException.class, () -> service.scanIr("modbus0", 1, 2, 1, 20, 9));
	}

	@Test
	public void moduleRestIsAddedAfterFailureInScanLoop() {
		var service = new BmsMaintenanceServiceImpl();
		var firstStarted = new AtomicLong();
		var secondStarted = new AtomicLong();
		service.scanRepeated(1, 2, 1, id -> {
			if (id == 1) {
				firstStarted.set(System.nanoTime());
				Thread.sleep(50);
				throw new IOException("timeout");
			}
			secondStarted.set(System.nanoTime());
			return 1;
		}, 100);
		assertTrue(TimeUnit.NANOSECONDS.toMillis(secondStarted.get() - firstStarted.get()) >= 135);
	}
}
