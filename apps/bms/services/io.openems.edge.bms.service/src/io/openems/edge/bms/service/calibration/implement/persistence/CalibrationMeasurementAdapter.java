package io.openems.edge.bms.service.calibration.implement.persistence;

import java.time.Instant;
import java.util.ArrayList;
import java.util.UUID;

import io.openems.edge.bms.service.calibration.model.CalibrationMeasurement;
import io.openems.edge.bms.service.measurement.model.CanonicalMeasurement;

/** One typed observation shared by calibration evidence and selected section-14 history. */
final class CalibrationMeasurementAdapter {
	private CalibrationMeasurementAdapter() { }

	static CanonicalMeasurement from(UUID stringId,CalibrationMeasurement measurement,String quality,boolean derivedEstimates) {
		var cells=new ArrayList<CanonicalMeasurement.Cell>();
				for(var entry:measurement.cells().entrySet()) {
			var cell=entry.getValue();
			if(entry.getKey()!=cell.cellId())throw new IllegalArgumentException("Calibration cell map/ID mismatch");
			var fresh=cell.availabilityWarning()==null && ("FRESH".equals(cell.quality())||"VALID".equals(cell.quality()));
			cells.add(new CanonicalMeasurement.Cell(cell.cellId(),cell.voltageV(),cell.internalResistanceUohm()==null?null:cell.internalResistanceUohm().doubleValue(),
					cell.temperatureC(),derivedEstimates?cell.socPct():null,derivedEstimates?cell.sohPct():null,cell.ir(),cell.quality()==null?(fresh?"VALID":"UNAVAILABLE"):cell.quality(),
					cell.availabilityWarning(),cell.measuredAt(),derivedEstimates?cell.socMethod():null,derivedEstimates?cell.sohMethod():null));
		}
		return new CanonicalMeasurement(stringId,new CanonicalMeasurement.Source(measurement.snapshotGeneration(),measurement.snapshotSequence(),Instant.ofEpochMilli(measurement.capturedAt())),
				new CanonicalMeasurement.Context(measurement.configuredCellCount(),measurement.currentMeasuredAt(),measurement.currentQuality()==null?null:measurement.currentQuality().name(),
						measurement.currentDirection().name(),measurement.mappingVersion(),quality,measurement.currentWarning(),measurement.stringWarning(),
						derivedEstimates?measurement.socMethod():null,derivedEstimates?measurement.sohMethod():null,measurement.rawCurrentA(),measurement.domainCurrentA(),"STALE".equals(quality), measurement.configVersionId()),
				values(measurement,cells,derivedEstimates),cells);
	}

	static CanonicalMeasurement.Values values(CalibrationMeasurement measurement,java.util.List<CanonicalMeasurement.Cell> cells,boolean derivedEstimates) {
		Double minV=null,maxV=null,maxR=null,maxT=null,minSoh=null;
		Integer minVCell=null,maxVCell=null,maxRCell=null,maxTCell=null,minSohCell=null;
		double sumSoh=0;int sohCount=0,valid=0;
		for(var cell:cells) {
			if(!("VALID".equals(cell.qualityCode())||"FRESH".equals(cell.qualityCode())) || cell.availabilityWarning()!=null)continue;valid++;
			if(finite(cell.voltageV())) {
				if(minV==null||cell.voltageV()<minV){minV=cell.voltageV();minVCell=cell.cellIndex();}
				if(maxV==null||cell.voltageV()>maxV){maxV=cell.voltageV();maxVCell=cell.cellIndex();}
			}
			if(finite(cell.resistanceUohm())&&(maxR==null||cell.resistanceUohm()>maxR)){maxR=cell.resistanceUohm();maxRCell=cell.cellIndex();}
			if(finite(cell.temperatureC())&&(maxT==null||cell.temperatureC()>maxT)){maxT=cell.temperatureC();maxTCell=cell.cellIndex();}
			if(derivedEstimates&&finite(cell.sohPct())){sumSoh+=cell.sohPct();sohCount++;if(minSoh==null||cell.sohPct()<minSoh){minSoh=cell.sohPct();minSohCell=cell.cellIndex();}}
		}
		Double power=finite(measurement.stringVoltageV())&&finite(measurement.domainCurrentA())?measurement.stringVoltageV()*measurement.domainCurrentA():null;
		return new CanonicalMeasurement.Values(measurement.stringVoltageV(),measurement.midpointVoltageV(),measurement.domainCurrentA(),power,null,
				minV,maxV,measurement.averageVoltageV(),maxR,measurement.averageResistanceUohm(),measurement.ambientTemperatureC(),maxT,measurement.averageTemperatureC(),
				derivedEstimates?measurement.stringSocPct():null,null,sohCount==0?null:sumSoh/sohCount,minSoh,minVCell,maxVCell,maxRCell,maxTCell,minSohCell,valid);
	}

	static CanonicalMeasurement tenAh(UUID stringId,CalibrationMeasurement measurement,String quality) {
		var measured=from(stringId,measurement,quality,true);
		var values=withSoh(measured.values(),measured.values().batterySohAveragePct(),null,null);
		var context=measured.context();
		if(values.batterySohAveragePct()==null)context=unavailableContext(context,"CELL_SOH_UNAVAILABLE_AT_10AH",context.sohMethod());
		return new CanonicalMeasurement(stringId,measured.source(),context,values,measured.cells());
	}

	/** A completed test is distinct from a live IR estimate. Missing frozen cell references stay unknown. */
	static CanonicalMeasurement testResultWithoutFrozenCellReference(UUID stringId,CalibrationMeasurement measurement,String quality) {
		var measured=from(stringId,measurement,quality,true);
		var cells=measured.cells().stream().map(cell->new CanonicalMeasurement.Cell(cell.cellIndex(),cell.voltageV(),cell.resistanceUohm(),cell.temperatureC(),
				cell.socPct(),null,cell.ir(),cell.qualityCode(),cell.availabilityWarning(),cell.measuredAtEpochMs(),cell.socMethod(),"UNAVAILABLE_NO_FROZEN_CELL_REFERENCE")).toList();
		return new CanonicalMeasurement(stringId,measured.source(),unavailableContext(measured.context(),"DISCHARGE_TEST_CELL_SOH_UNAVAILABLE_NO_FROZEN_REFERENCE","UNAVAILABLE_NO_FROZEN_CELL_REFERENCE"),
				withSoh(measured.values(),null,null,null),cells);
	}

	private static CanonicalMeasurement.Context unavailableContext(CanonicalMeasurement.Context value,String warning,String sohMethod) {
		return new CanonicalMeasurement.Context(value.configuredCellCount(),value.currentMeasuredAt(),value.currentQuality(),value.currentDirection(),value.mappingVersion(),"PARTIAL",
				value.currentWarning(),value.stringWarning()==null?warning:value.stringWarning()+"; "+warning,value.socMethod(),sohMethod,value.rawCurrentA(),value.domainCurrentA(),value.stale(),value.configVersionId());
	}
	private static CanonicalMeasurement.Values withSoh(CanonicalMeasurement.Values v,Double mean,Double minimum,Integer minimumCell) {
		return new CanonicalMeasurement.Values(v.batteryVoltageV(),v.midpointVoltageV(),v.batteryCurrentA(),v.batteryPowerW(),v.floatCurrentA(),v.minCellVoltageV(),v.maxCellVoltageV(),
				v.averageCellVoltageV(),v.maxCellResistanceUohm(),v.averageCellResistanceUohm(),v.ambientTemperatureC(),v.maxCellTemperatureC(),v.averageCellTemperatureC(),v.batterySocPct(),v.remainingDischargeHours(),
				mean,minimum,v.minVoltageCellIndex(),v.maxVoltageCellIndex(),v.maxResistanceCellIndex(),v.maxTemperatureCellIndex(),minimumCell,v.validCellCount());
	}

	private static boolean finite(Double value){return value!=null&&Double.isFinite(value);}
}
