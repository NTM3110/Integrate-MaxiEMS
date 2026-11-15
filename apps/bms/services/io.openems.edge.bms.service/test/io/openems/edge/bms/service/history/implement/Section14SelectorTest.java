package io.openems.edge.bms.service.history.implement;

import static org.junit.Assert.*;
import java.time.Instant;
import java.util.*;
import org.junit.Test;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.CurrentQuality;
import io.openems.edge.bms.service.history.model.Section14Selection.*;
import io.openems.edge.bms.service.monitoring.model.*;

public class Section14SelectorTest {
    private static final UUID SOURCE=UUID.randomUUID();
    private static final Instant AT=Instant.parse("2026-10-29T00:00:00Z");
    private static final Section14Selector.Context CONTEXT=new Section14Selector.Context(150,250,.2,1,60);
    @Test public void duplicatePollDoesNotCountAsNewSampleOrAppendHistory(){
        var frame=frame(1,AT,1.,CurrentQuality.FRESH);
        var first=Section14Selector.select(frame,State.empty(),CONTEXT,AT);
        assertTrue(codes(first).contains(Code.PERIODIC_30M));
        assertTrue(codes(first).contains(Code.DISCHARGING_30M));
        assertTrue(Section14Selector.select(frame,first.nextState(),CONTEXT,AT.plusSeconds(1)).reasons().isEmpty());
        assertTrue(Section14Selector.select(frame(2,AT.plusSeconds(10),1.,CurrentQuality.FRESH),first.nextState(),CONTEXT,AT.plusSeconds(10)).reasons().isEmpty());
    }
    @Test public void currentCadenceDoesNotInventPeriodicReason(){
        var first=Section14Selector.select(frame(1,AT,1.,CurrentQuality.FRESH),State.empty(),CONTEXT,AT);
        var next=Section14Selector.select(frame(2,AT.plusSeconds(300),1.,CurrentQuality.FRESH),first.nextState(),CONTEXT,AT.plusSeconds(300));
        assertTrue(codes(next).isEmpty());
    }
    @Test
    public void belowThresholdDischargeWaitsForPeriodicBoundary() {
        var context = new Section14Selector.Context(100, 54, .2, 1, 60);
        var at13 = AT.plusSeconds(13 * 60);
        var entered = Section14Selector.select(frame(1, at13, 2., CurrentQuality.FRESH, 54.),
                State.empty(), context, at13);
        assertTrue(entered.reasons().isEmpty());
        var at30 = AT.plusSeconds(30 * 60);
        var periodic = Section14Selector.select(frame(2, at30, 2., CurrentQuality.FRESH, 54.),
                entered.nextState(), context, at30);
        assertEquals(Set.of(Code.PERIODIC_30M, Code.DISCHARGING_30M), codes(periodic));
        assertTrue(periodic.dischargeEligible());
    }
    @Test public void fastSamplesUseClockBoundariesAndPeriodicSamplesKeepExceededReasonAfterLimit() {
        var start = AT.plusSeconds(13 * 60);
        var first = Section14Selector.select(frame(1,start,20.,CurrentQuality.FRESH),State.empty(),CONTEXT,start);
        assertEquals(Set.of(Code.CURRENT_ABOVE_0_1C),codes(first));
        var minute14 = start.plusSeconds(60);
        var early = Section14Selector.select(frame(2,minute14,20.,CurrentQuality.FRESH),first.nextState(),CONTEXT,minute14);
        assertTrue(codes(early).isEmpty());
        var minute15 = start.plusSeconds(120);
        var fast = Section14Selector.select(frame(3,minute15,20.,CurrentQuality.FRESH),early.nextState(),CONTEXT,minute15);
        assertEquals(Set.of(Code.CURRENT_ABOVE_0_1C),codes(fast));
        assertEquals(minute15,fast.reasons().get(0).dueAt());
        var periodicAt = AT.plusSeconds(30 * 60);
        var periodic = Section14Selector.select(frame(4,periodicAt,20.,CurrentQuality.FRESH),fast.nextState(),CONTEXT,periodicAt);
        assertEquals(Set.of(Code.CURRENT_ABOVE_0_1C,Code.DISCHARGING_30M,Code.PERIODIC_30M),codes(periodic));
        var afterLimitAt = periodicAt.plusSeconds(24 * 60 * 60);
        var afterLimit = Section14Selector.select(frame(5,afterLimitAt,20.,CurrentQuality.FRESH),periodic.nextState(),CONTEXT,afterLimitAt);
        assertEquals(Set.of(Code.CURRENT_ABOVE_0_1C,Code.DISCHARGING_30M,Code.PERIODIC_30M),codes(afterLimit));
        assertNull(afterLimit.reasons().stream().filter(r -> r.code()==Code.CURRENT_ABOVE_0_1C).findFirst().orElseThrow().dueAt());
        var charging = Section14Selector.select(frame(1,start,-20.,CurrentQuality.FRESH),State.empty(),CONTEXT,start);
        assertTrue(codes(charging).isEmpty());
    }
    @Test public void excursionsAreEdgesAndInvalidCurrentCannotResetThem(){
        var first=Section14Selector.select(frame(1,AT,16.,CurrentQuality.FRESH),State.empty(),CONTEXT,AT);
        assertTrue(codes(first).contains(Code.CURRENT_ABOVE_0_1C));
        var failed=Section14Selector.select(frame(2,AT.plusSeconds(1),0.,CurrentQuality.COMMUNICATION_FAILED),first.nextState(),CONTEXT,AT.plusSeconds(1));
        var resumed=Section14Selector.select(frame(3,AT.plusSeconds(2),16.,CurrentQuality.FRESH),failed.nextState(),CONTEXT,AT.plusSeconds(2));
        assertFalse(codes(resumed).contains(Code.CURRENT_ABOVE_0_1C));
    }
    @Test public void currentIsAlreadyNormalizedAndOnlyFreshDischargeEnablesSocProjection(){
        for(var quality:List.of(CurrentQuality.RETAINED,CurrentQuality.COMMUNICATION_FAILED))
            assertFalse(Section14Selector.select(frame(1,AT,1.,quality),State.empty(),CONTEXT,AT).dischargeEligible());
        assertFalse(Section14Selector.select(frame(1,AT,-1.,CurrentQuality.FRESH),State.empty(),CONTEXT,AT).dischargeEligible());
        assertFalse(Section14Selector.select(frame(1,AT,.2,CurrentQuality.FRESH),State.empty(),CONTEXT,AT).dischargeEligible());
        assertTrue(Section14Selector.select(frame(1,AT,.21,CurrentQuality.FRESH),State.empty(),CONTEXT,AT).dischargeEligible());
    }
    @Test public void staleOrLatePhysicalSampleCannotCreateCatchupRows(){
        assertTrue(Section14Selector.select(frame(1,AT,1.,CurrentQuality.FRESH),State.empty(),CONTEXT,AT.plusSeconds(60)).reasons().isEmpty());
        var first=Section14Selector.select(frame(3,AT.plusSeconds(2),1.,CurrentQuality.FRESH),State.empty(),CONTEXT,AT.plusSeconds(2));
        assertTrue(Section14Selector.select(frame(2,AT.plusSeconds(1),1.,CurrentQuality.FRESH),first.nextState(),CONTEXT,AT.plusSeconds(2)).reasons().isEmpty());
    }
    @Test public void dischargeHistoryMeanAndMinimumAreSeparateAndCellsAreOnlyExplicitEvidence() {
        var first=frame(1,AT,1.,CurrentQuality.FRESH);
        var cells=new LinkedHashMap<>(first.cells());cells.put(2,new BmsMonitoringSnapshot.CellMeasurements(2,2.,1000.,25.,80.,90.,null));
        var frame=new BmsMonitoringSnapshot(first.stringKey(),first.snapshotGeneration(),first.snapshotSequence(),first.capturedAt(),
                first.currentMeasuredAt(),first.currentQuality(),false,null,first.string(),cells,null,first.activeCalibration(),
                first.operatingMode(),first.currentDirectionMapping(),Set.of(),0,List.of(),null);
        var reason=new Reason(Code.DISCHARGE_10AH,1,null,null,null,null,10.);
        var selected=io.openems.edge.bms.service.history.implement.persistence.Section14Store.project(UUID.randomUUID(),frame,2,List.of(reason),true,true,60,frame.capturedAt());
        assertEquals(75.,selected.values().batterySohAveragePct(),0);
        assertEquals(60.,selected.values().minimumCellSohPct(),0);
        assertEquals(Integer.valueOf(1),selected.values().minimumSohCellIndex());assertEquals(2,selected.cells().size());
        var periodic=io.openems.edge.bms.service.history.implement.persistence.Section14Store.project(UUID.randomUUID(),frame,2,
                List.of(new Reason(Code.PERIODIC_30M,1,null,null,null,null,null)),true,false,60,frame.capturedAt());
        assertNull(periodic.values().batterySohAveragePct());assertNull(periodic.values().minimumCellSohPct());assertTrue(periodic.cells().isEmpty());
    }

    @Test public void floatVoltageBandIsExactlyMinusFifteenAndPlusTenPercentAndOnlyRecordsEntry() {
        for(double voltage:new double[]{212.5,275.}) {
            assertFalse(codes(Section14Selector.select(frame(1,AT,0.,CurrentQuality.FRESH,voltage),State.empty(),CONTEXT,AT)).contains(Code.VOLTAGE_OUTSIDE_FLOAT_BAND));
        }
        for(double voltage:new double[]{212.4,275.1}) {
            var entered=Section14Selector.select(frame(1,AT,0.,CurrentQuality.FRESH,voltage),State.empty(),CONTEXT,AT);
            assertTrue(codes(entered).contains(Code.VOLTAGE_OUTSIDE_FLOAT_BAND));
            assertFalse(codes(Section14Selector.select(frame(2,AT.plusSeconds(1),0.,CurrentQuality.FRESH,voltage),entered.nextState(),CONTEXT,AT.plusSeconds(1))).contains(Code.VOLTAGE_OUTSIDE_FLOAT_BAND));
        }
    }
    @Test public void abovePointOneCUsesRatedCapacityNotFixedAmpereOrDodFraction() {
        assertFalse(codes(Section14Selector.select(frame(1,AT,15.,CurrentQuality.FRESH),State.empty(),CONTEXT,AT)).contains(Code.CURRENT_ABOVE_0_1C));
        var selected=Section14Selector.select(frame(1,AT,15.01,CurrentQuality.FRESH),State.empty(),CONTEXT,AT);
        var reason=selected.reasons().stream().filter(r->r.code()==Code.CURRENT_ABOVE_0_1C).findFirst().orElseThrow();
        assertEquals(15.,reason.thresholdValue(),0);assertEquals(150.,reason.referenceValue(),0);
    }

    @Test public void periodicProjectionNeverStoresFreshEnumCurrentWithStaleOrFutureMeasurementTime() {
        for(long measuredAt:new long[]{AT.minusSeconds(60).toEpochMilli(),AT.plusMillis(1).toEpochMilli()}) {
            var original=frame(1,AT,21.,CurrentQuality.FRESH);
            var measurements=new BmsMonitoringSnapshot.StringMeasurements(240D,120D,21D,5040D,2D,2D,2D,2D,
                    1000,1000D,25D,25D,25D,70D,20D,60D,60D);
            var invalid=new BmsMonitoringSnapshot(original.stringKey(),original.snapshotGeneration(),original.snapshotSequence(),original.capturedAt(),
                    measuredAt,original.currentQuality(),false,null,measurements,original.cells(),null,original.activeCalibration(),
                    original.operatingMode(),original.currentDirectionMapping(),Set.of(),0,List.of(),null);
            var selection=Section14Selector.select(invalid,State.empty(),CONTEXT,AT);
            assertTrue(codes(selection).contains(Code.PERIODIC_30M));
            assertFalse(codes(selection).contains(Code.CURRENT_5M));assertFalse(selection.dischargeEligible());
            var record=io.openems.edge.bms.service.history.implement.persistence.Section14Store.project(UUID.randomUUID(),invalid,2,
                    selection.reasons(),selection.dischargeEligible(),false,60,AT);
            assertNull(record.values().batteryCurrentA());assertNull(record.values().batteryPowerW());assertNull(record.values().floatCurrentA());
            assertNull(record.values().batterySocPct());assertNull(record.values().remainingDischargeHours());
            assertNull(record.context().rawCurrentA());assertNull(record.context().domainCurrentA());
            assertEquals("CURRENT_MEASUREMENT_UNAVAILABLE",record.context().currentWarning());
        }
    }

    private static Set<Code> codes(io.openems.edge.bms.service.history.model.Section14Selection selection){return selection.reasons().stream().map(Reason::code).collect(java.util.stream.Collectors.toSet());}
    private static BmsMonitoringSnapshot frame(long sequence,Instant at,Double current,CurrentQuality quality){return frame(sequence,at,current,quality,240.);}
    private static BmsMonitoringSnapshot frame(long sequence,Instant at,Double current,CurrentQuality quality,double voltage){
        return new BmsMonitoringSnapshot("str1",SOURCE,sequence,at,at.toEpochMilli(),quality,false,null,
                new BmsMonitoringSnapshot.StringMeasurements(voltage,voltage/2,current,current==null?null:voltage*current,null,2.,2.,2.,1000,1000.,25.,25.,25.,70.,20.,60.,60.),
                Map.of(1,new BmsMonitoringSnapshot.CellMeasurements(1,2.,1000.,25.,70.,60.,null)),null,ActiveCalibrationContext.none(),
                BmsMonitoringSnapshot.ModeEvidence.unknown(SOURCE,sequence,at,"test"),BmsCurrentDirectionMapping.POSITIVE,Set.of(),0,List.of(),null);
    }
}
