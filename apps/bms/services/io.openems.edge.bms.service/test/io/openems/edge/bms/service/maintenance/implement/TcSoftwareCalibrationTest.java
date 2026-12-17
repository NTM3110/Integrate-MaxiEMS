package io.openems.edge.bms.service.maintenance.implement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;

import io.openems.common.exceptions.OpenemsException;
import io.openems.edge.bms.service.maintenance.contracts.TcCurrentOffsetService;
import io.openems.edge.bms.service.strings.implement.lifecycle.BmsStringLifecycle;
import io.openems.edge.bms.service.strings.model.BmsStringModels.Definition;
import io.openems.edge.common.component.ComponentManager;

public class TcSoftwareCalibrationTest {
	@org.junit.Test
	@org.junit.jupiter.api.Test
	public void savesAbsoluteOffsetWithoutAcquiringSerialForEitherEntryPoint() throws Exception {
		var saved = new FakeOffsets();
		var service = service(saved);
		var componentManager = mock(ComponentManager.class);
		setReference(service, "componentManager", componentManager);
		var strings = mock(BmsStringLifecycle.class);
		when(strings.get(4)).thenReturn(new Definition(4, "String 4", 2, "", "",
				100, 1.8, 2.25, 2.4, 500, 0, 0, 0, 0, "modbus2", 1));
		setReference(service, "strings", strings);

		var result = service.tcTask("modbus2", "tc-calibrate", -47);
		assertEquals("completed", result.state());
		assertFalse(result.running());
		assertEquals(Integer.valueOf(-47), result.calibrationSigned());
		assertNull(result.calibrationRaw());
		assertEquals(-47, service.tcOffsetRaw("modbus2"));
		assertEquals(0, service.tcOffsetRaw("modbus0"));
		assertEquals("idle", service.status().state());

		result = service.tcTask(4, "tc-calibrate", 21);
		assertEquals(Integer.valueOf(4), result.stringIndex());
		assertEquals(Integer.valueOf(21), result.calibrationSigned());
		assertEquals(21, service.tcOffsetRaw("modbus2"));
		verifyNoMoreInteractions(componentManager);
	}

	@org.junit.Test
	@org.junit.jupiter.api.Test
	public void rejectsInvalidValuesAndReportsFailedPersistence() throws Exception {
		var saved = new FakeOffsets();
		var service = service(saved);
		assertThrows(OpenemsException.class, () -> service.tcTask("modbus0", "tc-calibrate", null));
		assertThrows(OpenemsException.class, () -> service.tcTask("modbus0", "tc-calibrate", 32768));
		assertThrows(OpenemsException.class, () -> service.tcTask("modbus3", "tc-calibrate", 1));
		assertThrows(OpenemsException.class, () -> service.tcOffsetRaw("modbus3"));
		assertEquals(Map.of(), saved.byBridge);
		service.tcTask("modbus0", "tc-calibrate", 5);
		saved.fail = true;
		assertThrows(OpenemsException.class, () -> service.tcTask("modbus0", "tc-calibrate", 0));
		assertEquals(5, service.tcOffsetRaw("modbus0"));
	}

	@org.junit.Test
	@org.junit.jupiter.api.Test
	public void resetsAllOffsetsWithoutAcquiringSerial() throws Exception {
		var saved = new FakeOffsets();
		var service = service(saved);
		var componentManager = mock(ComponentManager.class);
		setReference(service, "componentManager", componentManager);
		for (var port : new String[] { "modbus0", "modbus1", "modbus2" }) {
			saved.saveOffsetRaw(port, 23);
		}

		service.resetAllTcOffsets();

		assertEquals(Map.of(), saved.byBridge);
		assertEquals("idle", service.status().state());
		verifyNoMoreInteractions(componentManager);
	}

	private static BmsMaintenanceServiceImpl service(TcCurrentOffsetService offsets) throws Exception {
		var result = new BmsMaintenanceServiceImpl();
		setReference(result, "tcCurrentOffsets", offsets);
		return result;
	}

	private static void setReference(BmsMaintenanceServiceImpl service, String name, Object value) throws Exception {
		var field = BmsMaintenanceServiceImpl.class.getDeclaredField(name);
		field.setAccessible(true);
		field.set(service, value);
	}

	private static final class FakeOffsets implements TcCurrentOffsetService {
		private final Map<String, Integer> byBridge = new HashMap<>();
		private boolean fail;

		@Override
		public int offsetRaw(String bridgeId) {
			return this.byBridge.getOrDefault(bridgeId, 0);
		}

		@Override
		public int saveOffsetRaw(String bridgeId, int offsetRaw) throws SQLException {
			if (this.fail) throw new SQLException("Database unavailable");
			this.byBridge.put(bridgeId, offsetRaw);
			return offsetRaw;
		}

		@Override
		public void resetAllOffsets() throws SQLException {
			if (this.fail) throw new SQLException("Database unavailable");
			this.byBridge.clear();
		}
	}
}
