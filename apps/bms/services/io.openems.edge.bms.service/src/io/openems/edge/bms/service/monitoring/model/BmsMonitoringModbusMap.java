package io.openems.edge.bms.service.monitoring.model;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import io.openems.edge.bms.service.alarms.implement.AlarmConditionResolver;
import io.openems.edge.bms.service.alarms.implement.AlarmLifecycleStateMachine.Observation;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.CellQuality;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.CurrentQuality;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.Alarm;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.CellMeasurementQuality;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.AlarmEvaluation;

/**
 * Versioned Modbus input-register projection of one atomic monitoring frame.
 * Map keys are one-based addresses relative to a string block. The process
 * image adds {@code stringId * STRING_STRIDE}; multi-word values use network
 * word order (most-significant word first).
 */
public final class BmsMonitoringModbusMap {

	public static final int CONTRACT_VERSION = 10;
	public static final int FIRST_RELATIVE_ADDRESS = 1;
	public static final int ALARM_ACTIVE_MASK_ADDRESS = 35;
	public static final int ALARM_VALIDITY_MASK_ADDRESS = 36;
	public static final int COLLECTOR_FAULT_ALARM_BIT = 12;
	public static final int SELECTED_DATA_ALARM_BIT = 13;
	public static final int ALL_DATA_ALARM_MASK = 0x07ff;
	public static final int STRING_STRIDE = 1_000;
	public static final int MAX_STRING_INDEX = 10;
	public static final int CONFIGURED_CELL_COUNT_ADDRESS = 39;
	public static final int FIRST_CELL_ADDRESS = 40;
	public static final int REGISTERS_PER_CELL = 7;
	public static final int MAX_CELL_COUNT = (STRING_STRIDE - FIRST_CELL_ADDRESS + 1) / REGISTERS_PER_CELL;
	public static final int LAST_RELATIVE_ADDRESS = FIRST_CELL_ADDRESS - 1 + MAX_CELL_COUNT * REGISTERS_PER_CELL;

	public static final int UNAVAILABLE_WORD = 0xffff;
	public static final int UNAVAILABLE_S32 = 0x8000_0000;

	/** Register representation used by the stable monitoring contract. */
	public enum RegisterValueType {
		BITMASK_16, SIGNED_32
	}

	/** One stable alarm bit shared by the active and validity masks. */
	public record AlarmBit(int bit, Alarm alarm, String label) {
		public RegisterValueType type() {
			return RegisterValueType.BITMASK_16;
		}

		public int mask() {
			return 1 << this.bit;
		}
	}

	/**
	 * Ordered string-level measurement catalog. Each value occupies two registers
	 * as a signed 32-bit integer in network word order.
	 */
	public enum MeasurementRegister {
		BATTERY_VOLTAGE(1, "Battery Voltage", "V", 100,
				frame -> frame.string().batteryVoltageV()),
		MIDPOINT_LEFT_VOLTAGE(3, "Midpoint Voltage (Left)", "V", 100,
				frame -> frame.string().midpointVoltageV()),
		BATTERY_CURRENT(5, "Battery Current", "A", 10,
				MeasurementRegister::rawTcCurrent),
		BATTERY_POWER(7, "Battery Power", "W", 1,
				frame -> frame.string().batteryPowerW()),
		FLOAT_CURRENT(9, "Float Current", "A", 100,
				frame -> frame.string().floatCurrentA()),
		MIN_CELL_VOLTAGE(11, "Min Cell Voltage", "V", 1000,
				frame -> frame.string().minCellVoltageV()),
		MAX_CELL_VOLTAGE(13, "Max Cell Voltage", "V", 1000,
				frame -> frame.string().maxCellVoltageV()),
		AVERAGE_CELL_VOLTAGE(15, "Average Cell Voltage", "V", 1000,
				frame -> frame.string().averageCellVoltageV()),
		MAX_CELL_RESISTANCE(17, "Max Cell Resistance", "uOhm", 1,
				frame -> frame.string().maxCellResistanceUohm()),
		AVERAGE_CELL_RESISTANCE(19, "Average Cell Resistance", "uOhm", 1,
				frame -> frame.string().averageCellResistanceUohm()),
		AMBIENT_TEMPERATURE(21, "Ambient Temperature", "degC", 10,
				frame -> frame.string().ambientTemperatureC()),
		MAX_CELL_TEMPERATURE(23, "Max Cell Temperature", "degC", 10,
				frame -> frame.string().maxCellTemperatureC()),
		AVERAGE_CELL_TEMPERATURE(25, "Average Cell Temperature", "degC", 10,
				frame -> frame.string().averageCellTemperatureC()),
		BATTERY_SOC(27, "Battery SOC", "%", 100,
				frame -> frame.string().batterySocPct()),
		REMAINING_DISCHARGE_TIME(29, "Remaining Discharge Time", "h", 100,
				frame -> frame.string().remainingDischargeHours()),
		BATTERY_SOH(31, "Battery SOH", "%", 100,
				frame -> frame.string().batterySohPct()),
		MINIMUM_CELL_SOH(33, "Minimum Cell SOH", "%", 100,
				frame -> frame.string().minimumCellSohPct());

		private final int address;
		private final String label;
		private final String unit;
		private final int scale;
		private final Function<BmsMonitoringSnapshot, ? extends Number> getter;

		MeasurementRegister(int address, String label, String unit, int scale,
				Function<BmsMonitoringSnapshot, ? extends Number> getter) {
			this.address = address;
			this.label = label;
			this.unit = unit;
			this.scale = scale;
			this.getter = getter;
		}

		public int address() {
			return this.address;
		}

		public int width() {
			return 2;
		}

		public RegisterValueType type() {
			return RegisterValueType.SIGNED_32;
		}

		public String label() {
			return this.label;
		}

		public String unit() {
			return this.unit;
		}

		public int scale() {
			return this.scale;
		}

		/** Returns the engineering value before transport-specific encoding. */
		public Number value(BmsMonitoringSnapshot frame) {
			return frame == null || frame.string() == null ? null : this.getter.apply(frame);
		}

		private static Double rawTcCurrent(BmsMonitoringSnapshot frame) {
			var source = frame.calculationSnapshot();
			return source == null || frame.string().batteryCurrentA() == null ? null : source.rawTcCurrentA();
		}
	}

	private static final List<AlarmBit> ALARM_BITS = List.of(
			new AlarmBit(0, Alarm.LOW_CELL_VOLTAGE, "Low Cell Voltage Alarm"),
			new AlarmBit(1, Alarm.HIGH_CELL_VOLTAGE, "High Cell Voltage Alarm"),
			new AlarmBit(2, Alarm.BATTERY_VOLTAGE_LOW, "Battery Voltage Low"),
			new AlarmBit(3, Alarm.BATTERY_VOLTAGE_HIGH, "Battery Voltage High"),
			new AlarmBit(4, Alarm.CELL_RESISTANCE, "Cell Resistance Alarm"),
			new AlarmBit(5, Alarm.CELL_TEMPERATURE, "Cell Temperature Alarm"),
			new AlarmBit(6, Alarm.FLOAT_CHARGE_OVERCURRENT, "Float Charge Overcurrent Alarm"),
			new AlarmBit(7, Alarm.CHARGE_OVERCURRENT, "Charge Overcurrent Alarm"),
			new AlarmBit(8, Alarm.LOW_SOC, "Low SOC Alarm"),
			new AlarmBit(9, Alarm.HIGH_AMBIENT_TEMPERATURE, "High Ambient Temperature"),
			new AlarmBit(10, Alarm.MIDPOINT_VOLTAGE, "Midpoint Voltage Alarm"),
			new AlarmBit(11, Alarm.SENSOR_MODULE_FAILURE, "Sensor/Module Failure"));

	private static final List<Alarm> CELL_SI_BITS = List.of(Alarm.LOW_CELL_VOLTAGE,
			Alarm.HIGH_CELL_VOLTAGE, Alarm.CELL_RESISTANCE, Alarm.CELL_TEMPERATURE);

	private BmsMonitoringModbusMap() {
	}

	/** Ordered alarm-bit contract shared by both alarm masks. */
	public static List<AlarmBit> alarmBits() {
		return ALARM_BITS;
	}

	/** Ordered measurement-register contract. */
	public static List<MeasurementRegister> measurementRegisters() {
		return List.of(MeasurementRegister.values());
	}

	/** Resolves a zero-based protocol offset to its string ID. */
	public static int stringIndexForOffset(int offset) {
		if (offset < STRING_STRIDE) return -1;
		var stringIndex = offset / STRING_STRIDE;
		return stringIndex <= MAX_STRING_INDEX ? stringIndex : -1;
	}

	/** Returns whether this relative address belongs to the monitoring block. */
	public static boolean isMonitoringAddress(int relativeAddress) {
		return relativeAddress >= FIRST_RELATIVE_ADDRESS && relativeAddress <= LAST_RELATIVE_ADDRESS;
	}

	/**
	 * Projects one atomic frame. The v6 prefix and its scaling are preserved.
	 */
	public static Map<Integer, Integer> registers(BmsMonitoringSnapshot frame) {
		return registers(frame, FIRST_RELATIVE_ADDRESS, LAST_RELATIVE_ADDRESS);
	}

	/** Projects the requested cell blocks from the same frame as the string prefix. */
	public static Map<Integer, Integer> registers(BmsMonitoringSnapshot frame, int firstAddress, int lastAddress) {
		return registers(frame, firstAddress, lastAddress, 0);
	}

	/** Uses the configured cell count while a provider waits for its first frame. */
	public static Map<Integer, Integer> registers(BmsMonitoringSnapshot frame, int firstAddress, int lastAddress,
			int configuredCellCount) {
		return registers(frame, firstAddress, lastAddress, configuredCellCount, ALL_DATA_ALARM_MASK);
	}

	/** Projects the configured summary from the same frame and validity bits as the individual alarms. */
	public static Map<Integer, Integer> registers(BmsMonitoringSnapshot frame, int firstAddress, int lastAddress,
			int configuredCellCount, int dataAlarmSelection) {
		var result = new LinkedHashMap<Integer, Integer>();
		for (var register : MeasurementRegister.values()) {
			putS32(result, register.address(), register.value(frame), register.scale());
		}
		var alarms = stringAlarmMasks(frame, dataAlarmSelection);
		result.put(ALARM_ACTIVE_MASK_ADDRESS, alarms.active());
		result.put(ALARM_VALIDITY_MASK_ADDRESS, alarms.valid());
		appendCellRegisters(result, frame, firstAddress, lastAddress, configuredCellCount);
		return Map.copyOf(result);
	}

	/** Project the same string alarm conditions for Modbus words and IEC 104 points. */
	public static AlarmMasks stringAlarmMasks(BmsMonitoringSnapshot frame, int dataAlarmSelection) {
		var dataAlarms = dataAlarmMasks(frame);
		var activeMask = dataAlarms.active();
		var validityMask = dataAlarms.valid();
		var collectorFault = collectorFault(frame);
		if (collectorFault != null) {
			int collectorMask = 1 << COLLECTOR_FAULT_ALARM_BIT;
			validityMask |= collectorMask;
			if (collectorFault) {
				activeMask |= collectorMask;
			}
		}
		var selected = selectedDataAlarm(dataAlarms, dataAlarmSelection);
		if (selected.valid()) {
			validityMask |= 1 << SELECTED_DATA_ALARM_BIT;
			if (selected.active()) {
				activeMask |= 1 << SELECTED_DATA_ALARM_BIT;
			}
		}
		return new AlarmMasks(activeMask, validityMask);
	}

	/** Active and valid are independent signals in the monitoring contract. */
	public record AlarmState(boolean active, boolean valid) {
	}

	public record AlarmMasks(int active, int valid) {
	}

	/** The same selected alarm result is available to any monitoring transport. */
	public static AlarmState selectedDataAlarm(BmsMonitoringSnapshot frame, int dataAlarmSelection) {
		return selectedDataAlarm(dataAlarmMasks(frame), dataAlarmSelection);
	}

	private static AlarmState selectedDataAlarm(AlarmMasks alarms, int dataAlarmSelection) {
		var selected = dataAlarmSelection & ALL_DATA_ALARM_MASK;
		var active = (alarms.active() & selected) != 0;
		return new AlarmState(active, selected != 0 && (active || (alarms.valid() & selected) == selected));
	}

	private static AlarmMasks dataAlarmMasks(BmsMonitoringSnapshot frame) {
		var activeMask = 0;
		var validityMask = 0;
		if (frame != null) {
			for (var alarmBit : ALARM_BITS) {
				var alarm = alarmBit.alarm();
				if (frame.alarmEvaluations().get(alarm) != AlarmEvaluation.AVAILABLE) {
					continue;
				}
				validityMask |= alarmBit.mask();
				if ((frame.alarmMask() & alarm.mask()) != 0) {
					activeMask |= alarmBit.mask();
				}
			}
		}
		return new AlarmMasks(activeMask, validityMask);
	}

	private static void appendCellRegisters(Map<Integer, Integer> target, BmsMonitoringSnapshot frame,
			int firstAddress, int lastAddress, int configuredCellCount) {
		int configuredCells = frame == null ? configuredCellCount
				: frame.calculationSnapshot() != null ? frame.calculationSnapshot().configuredCellCount()
				: Math.max(configuredCellCount, frame.cells().keySet().stream().mapToInt(Integer::intValue).max().orElse(0));
		target.put(CONFIGURED_CELL_COUNT_ADDRESS, configuredCells);
		int firstCell = Math.max(1, Math.floorDiv(firstAddress - FIRST_CELL_ADDRESS, REGISTERS_PER_CELL) + 1);
		int lastCell = Math.min(MAX_CELL_COUNT, Math.floorDiv(lastAddress - FIRST_CELL_ADDRESS, REGISTERS_PER_CELL) + 1);
		for (int i = firstCell; i <= lastCell; i++) {
			int address = FIRST_CELL_ADDRESS + REGISTERS_PER_CELL * (i - 1);
			var cell = frame == null || frame.stale() || i > configuredCells ? null : frame.cells().get(i);
			boolean fresh = cell != null && cell.quality() == CellMeasurementQuality.FRESH;
			putS32(target, address, fresh ? cell.voltageV() : null, 1000);
			putS32(target, address + 2, fresh ? cell.resistanceUohm() : null, 1);
			putS32(target, address + 4, fresh ? cell.temperatureC() : null, 10);
			target.put(address + 6, fresh ? cellSignalMask(frame, i) : 0);
		}
	}

	private static Boolean collectorFault(BmsMonitoringSnapshot frame) {
		if (frame == null || frame.stale() || frame.calculationSnapshot() == null) {
			return null;
		}
		var snapshot = frame.calculationSnapshot();
		var cells = snapshot.cells().values();
		if (snapshot.currentQuality() == CurrentQuality.COMMUNICATION_FAILED
				&& snapshot.configuredCellCount() > 0 && cells.size() == snapshot.configuredCellCount()
				&& cells.stream().allMatch(cell -> "MODBUS_COMMUNICATION_FAILED".equals(cell.availabilityWarning()))) {
			return true;
		}
		if (snapshot.currentQuality() == CurrentQuality.FRESH
				|| cells.stream().anyMatch(cell -> cell.quality() == CellQuality.FRESH)) {
			return false;
		}
		return null;
	}

	/** Projects the active bits 0–3 and validity bits 8–11 from a current, fresh cell observation. */
	public static int cellSignalMask(BmsMonitoringSnapshot frame, int cellIndex) {
		int result = 0;
		for (int bit = 0; bit < CELL_SI_BITS.size(); bit++) {
			var observation = AlarmConditionResolver.instantaneous(frame, CELL_SI_BITS.get(bit), cellIndex);
			if (observation != Observation.SUSPENDED) result |= 1 << (bit + 8);
			if (observation == Observation.ACTIVE) result |= 1 << bit;
		}
		return result;
	}

	private static void putS32(Map<Integer, Integer> target, int address, Number value, double scale) {
		long scaled = UNAVAILABLE_S32;
		if (value != null && Double.isFinite(value.doubleValue())) {
			var candidate = Math.round(value.doubleValue() * scale);
			if (candidate >= Integer.MIN_VALUE && candidate <= Integer.MAX_VALUE && candidate != UNAVAILABLE_S32) {
				scaled = candidate;
			}
		}
		putU32(target, address, scaled & 0xffff_ffffL);
	}

	private static void putU32(Map<Integer, Integer> target, int address, Long value) {
		if (value == null || value < 0 || value > 0xffff_ffffL) {
			target.put(address, UNAVAILABLE_WORD);
			target.put(address + 1, UNAVAILABLE_WORD);
			return;
		}
		target.put(address, (int) (value >>> 16) & 0xffff);
		target.put(address + 1, value.intValue() & 0xffff);
	}

}
