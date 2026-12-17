package io.openems.edge.bms.controllers.iec104;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.junit.Test;

import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.CurrentQuality;
import io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringModbusMap;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.Alarm;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.CellMeasurementQuality;
import io.openems.edge.controller.iec104.server.Iec104Server.PointType;
import io.openems.edge.controller.iec104.server.Iec104Server.PointValue;

public class BmsIec104PointMapTest {

	@Test
	public void reportsTheSameMeasurementsAndAlarmStatesAsModbus() {
		var now = Instant.now();
		var cell = new BmsMonitoringSnapshot.CellMeasurements(2, 2.145, 1900.0, 24.6, null, null, null, 1500.0);
		var measurements = new BmsMonitoringSnapshot.StringMeasurements(4.3, 2.15, 0.0, 0.0, null,
				2.145, 2.155, 2.15, 1900, 1800.0, 25.0, 26.0, 25.4, null, null, null, null);
		var thresholds = new BmsMonitoringSnapshot.AppliedThresholds(0.15, 0.15, 3, 5, 1.25, 4, 6,
				3, 0.3, 40, 70, 40, 2);
		var detail = new BmsMonitoringSnapshot.AlarmDetail(Alarm.CELL_RESISTANCE, 2, 1900.0, 1500.0, "high");
		var frame = new BmsMonitoringSnapshot("str1", UUID.randomUUID(), 1, now, now.toEpochMilli(),
				CurrentQuality.FRESH, false, null, measurements, Map.of(2, cell), thresholds, null, null, null,
				Set.of(Alarm.CELL_RESISTANCE), Alarm.CELL_RESISTANCE.mask(), List.of(detail), null);

		var selected = Alarm.CELL_RESISTANCE.mask();
		var modbus = BmsMonitoringModbusMap.registers(frame, 1, 53, 2, selected);
		var values = BmsIec104PointMap.values(1, frame, selected, true, 2).stream()
				.collect(Collectors.toMap(PointValue::ioa, value -> value));
		assertEquals(31 + 2 * 7, values.size());
		assertTrue(values.get(2000).invalid());
		assertTrue(values.get(1003).invalid());
		assertEquals(BmsMonitoringModbusMap.UNAVAILABLE_S32, readSigned(modbus, 5));
		assertEquals(readSigned(modbus, 47) / 1000F, values.get(2010).value(), 0.0001F);
		assertEquals(readSigned(modbus, 49), values.get(2011).value(), 0.0001F);
		assertEquals(readSigned(modbus, 51) / 10F, values.get(2012).value(), 0.0001F);

		var modbusCell = modbus.get(53);
		assertTrue((modbusCell & (1 << 2)) != 0);
		for (var bit = 0; bit < 4; bit++) {
			assertAlarm(values.get(2013 + bit), modbusCell, modbusCell >>> 8, bit);
		}
		var active = modbus.get(BmsMonitoringModbusMap.ALARM_ACTIVE_MASK_ADDRESS);
		var valid = modbus.get(BmsMonitoringModbusMap.ALARM_VALIDITY_MASK_ADDRESS);
		for (var point : BmsIec104ServerModels.points(1)) {
			if (point.typeId() == BmsIec104ServerModels.SINGLE_POINT) {
				assertAlarm(values.get(point.ioa()), active, valid, BmsIec104ServerModels.stringAlarmBit(point.ioa()));
			}
		}
	}

	@Test
	public void temperatureAlarmReportsOnWhileActiveAndOffWhenClear() {
		var now = Instant.now();
		var generation = UUID.randomUUID();
		var thresholds = new BmsMonitoringSnapshot.AppliedThresholds(0.15, 0.15, 3, 5, 1.25, 4, 6,
				3, 0.3, 40, 70, 40, 2);
		var alarm = Alarm.CELL_TEMPERATURE;
		int sequence = 0;
		for (double temperature : List.of(25.0, 40.0, 25.0)) {
			boolean active = temperature == 40.0;
			var temperatures = new BmsMonitoringSnapshot.StringMeasurements(4.3, 2.15, 0.0, 0.0, null,
					2.145, 2.155, 2.15, 1900, 1800.0, 25.0, temperature, 25.0, null, null, null, null);
			var cell = new BmsMonitoringSnapshot.CellMeasurements(1, 2.145, 1900.0, temperature,
					null, null, null, 1500.0);
			var details = active
					? List.of(new BmsMonitoringSnapshot.AlarmDetail(alarm, 1, temperature, 29.0, "high"))
					: List.<BmsMonitoringSnapshot.AlarmDetail>of();
			var frame = new BmsMonitoringSnapshot("str1", generation, ++sequence, now, now.toEpochMilli(),
					CurrentQuality.FRESH, false, null, temperatures, Map.of(1, cell), thresholds, null, null, null,
					Set.of(alarm), active ? alarm.mask() : 0, details, null);

			var points = BmsIec104PointMap.values(1, frame, alarm.mask(), true, 1).stream()
					.collect(Collectors.toMap(PointValue::ioa, value -> value));
			assertEquals((float) temperature, points.get(2002).value(), 0.0F);
			for (var ioa : List.of(2006, 1115, BmsIec104ServerModels.SELECTED_DATA_ALARM_IOA)) {
				assertFalse(points.get(ioa).invalid());
				assertEquals(active ? 1F : 0F, points.get(ioa).value(), 0.0F);
			}
		}
	}

	@Test
	public void mapsMissingMeasurementsForEveryConfiguredCell() {
		var values = BmsIec104PointMap.values(1, null, 0, false, 200);
		assertEquals(31 + 200 * 7, values.size());
		assertTrue(values.stream().filter(value -> value.ioa() >= 2000).allMatch(PointValue::invalid));
		assertEquals(3996, values.getLast().ioa());
	}

	@Test
	public void staleAndAgeExpiredFramesMakeEveryMeasurementUnavailable() {
		for (boolean stale : List.of(false, true)) {
			var frame = frame(measurements(25.0), CurrentQuality.FRESH, stale, CellMeasurementQuality.FRESH);
			var values = BmsIec104PointMap.values(1, frame, 0, stale, 1);
			var numeric = values.stream().filter(value -> value.type() == PointType.MEASURED_FLOAT).toList();
			assertEquals(20, numeric.size());
			for (var value : numeric) {
				assertTrue("IOA " + value.ioa(), value.invalid());
				assertTrue("IOA " + value.ioa(), value.notTopical());
				assertEquals(0F, value.value(), 0F);
			}
		}
	}

	@Test
	public void exportsRawTcCurrentBeforeOffsetInBothProtocols() {
		var frame = frame(measurements(25.0), CurrentQuality.FRESH, false, CellMeasurementQuality.FRESH, 0.4);
		assertEquals(-0.1, frame.calculationSnapshot().stringCurrent(), 0.0);
		assertEquals(0.1, frame.string().batteryCurrentA(), 0.0);

		var point = points(frame, true).get(1003);
		assertFalse(point.invalid());
		assertEquals(0.4F, point.value(), 0.0F);
		assertEquals(4, readSigned(BmsMonitoringModbusMap.registers(frame), 5));
	}

	@Test
	public void nonFreshCurrentMakesAllCurrentDependentMeasurementsUnavailable() {
		for (var quality : CurrentQuality.values()) {
			if (quality == CurrentQuality.FRESH) continue;
			var values = points(frame(measurements(25.0), quality, false, CellMeasurementQuality.FRESH, 0.4), true);
			for (int ioa : List.of(1003, 1004, 1005, 1015)) {
				assertTrue("Current quality " + quality + ", IOA " + ioa, values.get(ioa).invalid());
				assertEquals(0F, values.get(ioa).value(), 0F);
				assertEquals(quality == CurrentQuality.RETAINED, values.get(ioa).notTopical());
			}
			assertFalse(values.get(1011).invalid());
			assertFalse(values.get(2000).invalid());
		}
	}

	@Test
	public void absentOrNonfiniteAmbientRemainsUnavailableWhileCellsAreFresh() {
		for (Double ambient : new Double[] { null, Double.NaN, Double.POSITIVE_INFINITY, Double.MAX_VALUE }) {
			var values = points(frame(measurements(ambient), CurrentQuality.FRESH, false,
					CellMeasurementQuality.FRESH), true);
			assertTrue(values.get(1011).invalid());
			assertFalse(values.get(1011).notTopical());
			assertEquals(0F, values.get(1011).value(), 0F);
			assertFalse(values.get(2000).invalid());
		}
	}

	@Test
	public void retainedOrMissingCellsAreUnavailableWithoutInvalidatingFreshStringValues() {
		for (var quality : CellMeasurementQuality.values()) {
			if (quality == CellMeasurementQuality.FRESH) continue;
			var values = points(frame(measurements(25.0), CurrentQuality.FRESH, false, quality), true);
			for (int ioa : List.of(2000, 2001, 2002)) {
				assertTrue(values.get(ioa).invalid());
				assertEquals(0F, values.get(ioa).value(), 0F);
				assertEquals(quality != CellMeasurementQuality.UNAVAILABLE, values.get(ioa).notTopical());
			}
			assertFalse(values.get(1011).invalid());
		}
	}

	@Test
	public void freshZeroMeasurementsAreValidAndRecoverAfterAnUnavailableFrame() {
		var zero = new BmsMonitoringSnapshot.StringMeasurements(0d, 0d, 0d, 0d, 0d,
				0d, 0d, 0d, 0, 0d, 0d, 0d, 0d, 0d, 0d, 0d, 0d);
		var source = frame(zero, CurrentQuality.FRESH, false, CellMeasurementQuality.FRESH);
		assertTrue(points(source, false).get(1011).invalid());
		var values = points(source, true);
		for (int ioa = 1001; ioa <= 1017; ioa++) {
			assertFalse("IOA " + ioa, values.get(ioa).invalid());
			assertFalse(values.get(ioa).notTopical());
			assertEquals(0F, values.get(ioa).value(), 0F);
		}
	}

	private static BmsMonitoringSnapshot.StringMeasurements measurements(Double ambient) {
		return new BmsMonitoringSnapshot.StringMeasurements(92d, 46d, 0.1d, 184d, 0d,
				2.1, 2.4, 2.3, 2000, 1800d, ambient, 30d, 26d, 60d, 10d, 90d, 85d);
	}

	private static BmsMonitoringSnapshot frame(BmsMonitoringSnapshot.StringMeasurements measurements,
			CurrentQuality currentQuality, boolean stale, CellMeasurementQuality cellQuality) {
		return frame(measurements, currentQuality, stale, cellQuality, 0.0);
	}

	private static BmsMonitoringSnapshot frame(BmsMonitoringSnapshot.StringMeasurements measurements,
			CurrentQuality currentQuality, boolean stale, CellMeasurementQuality cellQuality, double rawTcCurrentA) {
		var now = Instant.now();
		var cell = new BmsMonitoringSnapshot.CellMeasurements(1, 2.3, 1800d, 25d, null, null, null,
				1500d, null, null, now.toEpochMilli(), 0L, cellQuality);
		var thresholds = new BmsMonitoringSnapshot.AppliedThresholds(0.15, 0.15, 3, 5, 1.25, 4, 6,
				3, 0.3, 40, 70, 40, 2);
		var generation = UUID.randomUUID();
		var at = now.toEpochMilli();
		var calculation = new BmsCalculationSnapshot(generation, 1, at, 1, 25.0, -measurements.batteryCurrentA(), at,
				currentQuality, null, null, null, 92d, 46d, 2.3, 25d, 1800d, null, null, null, null,
				null, null, null, null, null, null, null, null, Map.of(), null, null, null, null, rawTcCurrentA);
		return new BmsMonitoringSnapshot("str1", generation, 1, now, at, currentQuality, stale, null,
				measurements, Map.of(1, cell), thresholds, null, null, null, Set.of(), 0, List.of(), null,
				calculation, generation, 1, Map.of());
	}

	private static Map<Integer, PointValue> points(BmsMonitoringSnapshot frame, boolean ageCurrent) {
		return BmsIec104PointMap.values(1, frame, 0, ageCurrent, 1).stream()
				.collect(Collectors.toMap(PointValue::ioa, value -> value));
	}

	private static int readSigned(Map<Integer, Integer> words, int address) {
		return (words.get(address) << 16) | words.get(address + 1);
	}

	private static void assertAlarm(PointValue value, int active, int valid, int bit) {
		var mask = 1 << bit;
		assertEquals((active & mask) != 0, value.value() == 1F);
		assertEquals((valid & mask) == 0, value.invalid());
	}
}
