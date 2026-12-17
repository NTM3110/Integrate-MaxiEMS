package io.openems.edge.bms.controllers.iec104;

import static io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.FIRST_MEASUREMENT_IOA;
import static io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.MEASURED_FLOAT;
import static io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.MODULE_MISSING_IOA;

import java.util.ArrayList;
import java.util.List;

import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.CurrentQuality;
import io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels;
import io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.CellPointKind;
import io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.Point;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringModbusMap;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringModbusMap.MeasurementRegister;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.CellMeasurementQuality;
import io.openems.edge.controller.iec104.server.Iec104Server.PointType;
import io.openems.edge.controller.iec104.server.Iec104Server.PointValue;

/** Projects one atomic BMS monitoring snapshot into IEC 104 point values. */
final class BmsIec104PointMap {

	private static final MeasurementRegister[] MEASUREMENTS = MeasurementRegister.values();

	private BmsIec104PointMap() {
	}

	static List<PointValue> values(int commonAddress, BmsMonitoringSnapshot frame, int alarmMask, boolean ageCurrent,
			int configuredCellCount) {
		var fresh = frame != null && ageCurrent && !frame.stale();
		var alarms = BmsMonitoringModbusMap.stringAlarmMasks(frame, alarmMask);
		var values = new ArrayList<PointValue>();
		for (var point : BmsIec104ServerModels.points(commonAddress)) {
			if (point.typeId() == MEASURED_FLOAT) {
				values.add(measurement(point, frame, fresh));
			} else {
				var mask = 1 << BmsIec104ServerModels.stringAlarmBit(point.ioa());
				// A freshly evaluated Module Missing alarm can itself describe a degraded source.
				var notTopical = frame != null && !(point.ioa() == MODULE_MISSING_IOA ? ageCurrent : fresh);
				values.add(alarm(point, alarms.active(), alarms.valid(), mask, notTopical));
			}
		}
		for (int cellIndex = 1; cellIndex <= configuredCellCount; cellIndex++) {
			appendCellValues(values, commonAddress, cellIndex, frame, fresh);
		}
		return List.copyOf(values);
	}

	private static void appendCellValues(List<PointValue> values, int commonAddress, int cellIndex,
			BmsMonitoringSnapshot frame, boolean fresh) {
		var cell = frame == null ? null : frame.cells().get(cellIndex);
		var quality = cell == null ? CellMeasurementQuality.UNAVAILABLE : cell.quality();
		var cellFresh = fresh && quality == CellMeasurementQuality.FRESH;
		var notTopical = (frame != null && !fresh) || quality == CellMeasurementQuality.RETAINED
				|| quality == CellMeasurementQuality.STALE;
		var signals = cellFresh ? BmsMonitoringModbusMap.cellSignalMask(frame, cellIndex) : 0;
		for (var point : BmsIec104ServerModels.cellPoints(commonAddress, cellIndex)) {
			var kind = CellPointKind.fromIoa(point.ioa());
			if (point.typeId() == MEASURED_FLOAT) {
				var raw = !cellFresh ? null : switch (kind) {
				case VOLTAGE -> cell.voltageV();
				case RESISTANCE -> cell.resistanceUohm();
				case TEMPERATURE -> cell.temperatureC();
				default -> throw new IllegalStateException("Unknown IEC 104 cell measurement: " + kind);
				};
				values.add(numeric(point, raw, false, notTopical));
			} else {
				values.add(alarm(point, signals, signals >>> 8, 1 << kind.alarmBit(), notTopical));
			}
		}
	}

	private static PointValue alarm(Point point, int active, int valid, int mask, boolean notTopical) {
		return new PointValue(point.ioa(), PointType.SINGLE_POINT, (active & mask) != 0 ? 1 : 0, (valid & mask) == 0, notTopical);
	}

	private static PointValue measurement(Point point, BmsMonitoringSnapshot frame, boolean fresh) {
		var register = MEASUREMENTS[point.ioa() - FIRST_MEASUREMENT_IOA];
		var value = register.value(frame);
		var currentDependent = register == MeasurementRegister.BATTERY_CURRENT
				|| register == MeasurementRegister.BATTERY_POWER || register == MeasurementRegister.FLOAT_CURRENT
				|| register == MeasurementRegister.REMAINING_DISCHARGE_TIME;
		var currentRetained = currentDependent && frame != null && frame.currentQuality() == CurrentQuality.RETAINED;
		var currentInvalid = currentDependent && frame != null && frame.currentQuality() != CurrentQuality.FRESH;
		return numeric(point, value, !fresh || currentInvalid, frame != null && (!fresh || currentRetained));
	}

	private static PointValue numeric(Point point, Number value, boolean forceInvalid, boolean notTopical) {
		var number = value == null ? Float.NaN : value.floatValue();
		var invalid = forceInvalid || !Float.isFinite(number);
		return new PointValue(point.ioa(), PointType.MEASURED_FLOAT, invalid ? 0 : number, invalid, notTopical);
	}
}
