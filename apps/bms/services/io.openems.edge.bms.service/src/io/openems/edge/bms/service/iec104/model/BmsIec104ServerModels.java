package io.openems.edge.bms.service.iec104.model;

import static io.openems.edge.bms.service.monitoring.model.BmsMonitoringModbusMap.COLLECTOR_FAULT_ALARM_BIT;
import static io.openems.edge.bms.service.monitoring.model.BmsMonitoringModbusMap.SELECTED_DATA_ALARM_BIT;

import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import io.openems.edge.bms.service.monitoring.model.BmsMonitoringModbusMap;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringModbusMap.MeasurementRegister;

/** Configuration, runtime readback, and stable IEC 104 point definitions. */
public final class BmsIec104ServerModels {

	public static final String CONFIG_PID = "Controller.Bms.Iec104Server";
	public static final String DEFAULT_BIND_ADDRESS = "0.0.0.0";
	public static final int DEFAULT_TCP_PORT = 2404;

	public static final int SINGLE_POINT = 1; // M_SP_NA_1
	public static final int MEASURED_FLOAT = 13; // M_ME_NC_1
	public static final int FIRST_MEASUREMENT_IOA = 1001;
	public static final int MODULE_MISSING_IOA = 1101;
	public static final int SELECTED_DATA_ALARM_IOA = 1102;
	private static final int FIRST_STRING_ALARM_IOA = 1110;
	private static final int MODULE_MISSING_ALARM_BIT = 11;
	private static final int FIRST_CELL_IOA = 2000;
	private static final int CELL_STRIDE = 10;

	private BmsIec104ServerModels() {
	}

	public enum Status {
		DISABLED, STARTING, ACTIVE, ERROR
	}

	public record Settings(boolean enabled, String bindAddress, int tcpPort) {
	}

	public record Point(int commonAddress, String stringKey, int ioa, int typeId, String label, String unit,
			Integer cellIndex) {

		public Point(int commonAddress, String stringKey, int ioa, int typeId, String label, String unit) {
			this(commonAddress, stringKey, ioa, typeId, label, unit, null);
		}
	}

	public record RuntimeState(Settings settings, Status status, String error, int clientCount) {
	}

	public record State(Settings settings, Status status, String error, int clientCount, List<Point> pointMap) {
	}

	/** The declaration order fixes the per-cell IEC 104 offsets and Modbus alarm-mask bits. */
	public enum CellPointKind {
		VOLTAGE("Cell Voltage", "V", MEASURED_FLOAT),
		RESISTANCE("Cell Resistance", "uOhm", MEASURED_FLOAT),
		TEMPERATURE("Cell Temperature", "degC", MEASURED_FLOAT),
		LOW_VOLTAGE_ALARM("Low Cell Voltage Alarm", "", SINGLE_POINT),
		HIGH_VOLTAGE_ALARM("High Cell Voltage Alarm", "", SINGLE_POINT),
		RESISTANCE_ALARM("Cell Resistance Alarm", "", SINGLE_POINT),
		TEMPERATURE_ALARM("Cell Temperature Alarm", "", SINGLE_POINT);

		private static final CellPointKind[] KINDS = values();

		private final String label;
		private final String unit;
		private final int typeId;

		CellPointKind(String label, String unit, int typeId) {
			this.label = label;
			this.unit = unit;
			this.typeId = typeId;
		}

		public int alarmBit() {
			return this.ordinal() - LOW_VOLTAGE_ALARM.ordinal();
		}

		public static CellPointKind fromIoa(int ioa) {
			return KINDS[(ioa - FIRST_CELL_IOA) % CELL_STRIDE];
		}
	}

	/** Stable aggregate point map within one common address. */
	public static List<Point> points(int commonAddress) {
		var stringKey = "str" + commonAddress;
		var measurements = Stream.of(MeasurementRegister.values())
				.map(value -> new Point(commonAddress, stringKey, FIRST_MEASUREMENT_IOA + (value.address() - 1) / 2,
						MEASURED_FLOAT, value.label(), value.unit()));
		var individualAlarms = BmsMonitoringModbusMap.alarmBits().stream()
				.map(alarm -> alarm.bit() == MODULE_MISSING_ALARM_BIT
						? new Point(commonAddress, stringKey, MODULE_MISSING_IOA, SINGLE_POINT, "Module Missing", "")
						: new Point(commonAddress, stringKey, FIRST_STRING_ALARM_IOA + alarm.bit(), SINGLE_POINT,
								alarm.label(), ""));
		var extraAlarms = Stream.of(
				new Point(commonAddress, stringKey, SELECTED_DATA_ALARM_IOA, SINGLE_POINT, "Selected Data Alarm", ""),
				new Point(commonAddress, stringKey, FIRST_STRING_ALARM_IOA + COLLECTOR_FAULT_ALARM_BIT, SINGLE_POINT,
						"Collector Communication Loss", ""));
		return Stream.concat(measurements, Stream.concat(individualAlarms, extraAlarms)
				.sorted(Comparator.comparingInt(Point::ioa))).toList();
	}

	public static int stringAlarmBit(int ioa) {
		return switch (ioa) {
		case MODULE_MISSING_IOA -> MODULE_MISSING_ALARM_BIT;
		case SELECTED_DATA_ALARM_IOA -> SELECTED_DATA_ALARM_BIT;
		default -> ioa - FIRST_STRING_ALARM_IOA;
		};
	}

	public static List<Point> cellPoints(int commonAddress, int cellIndex) {
		var stringKey = "str" + commonAddress;
		var baseAddress = FIRST_CELL_IOA + (cellIndex - 1) * CELL_STRIDE;
		return Stream.of(CellPointKind.KINDS)
				.map(kind -> new Point(commonAddress, stringKey, baseAddress + kind.ordinal(), kind.typeId,
						kind.label, kind.unit, cellIndex))
				.toList();
	}

	public static List<Point> points(int commonAddress, int configuredCellCount) {
		return Stream.concat(points(commonAddress).stream(),
				IntStream.rangeClosed(1, configuredCellCount).boxed()
						.flatMap(cellIndex -> cellPoints(commonAddress, cellIndex).stream()))
				.toList();
	}
}
