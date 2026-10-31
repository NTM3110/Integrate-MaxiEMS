package io.openems.edge.bms.endpoints.monitoring;

import static org.junit.Assert.*;
import java.time.Instant;
import java.util.List;
import org.junit.Test;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService;
import io.openems.edge.bms.service.history.model.Section14Selection.Code;
import io.openems.edge.bms.service.history.model.Section14Selection.Reason;
import io.openems.edge.bms.service.measurement.model.CanonicalMeasurement;

public class Section14HistoryJsonApiTest {
    @Test public void csvPreservesMultipleMilestonesAndReasonFactsWithoutJsonCells(){
        var values=new CanonicalMeasurement.Values(240.,120.,10.,2400.,null,2.1,2.3,2.2,1800.,1700.,25.,27.,26.,70.,10.,90.,80.,1,2,2,2,1,2);
        var reasons=List.of(new Reason(Code.DISCHARGE_10AH,1,Instant.EPOCH,15.,16.,150.,10.),
                new Reason(Code.DISCHARGE_10AH,2,Instant.EPOCH.plusSeconds(1),15.,17.,150.,20.));
        var row=new Section14HistoryService.Row(1,"str1",Instant.EPOCH,values,"FRESH",2,2,"CURRENT_INFERRED",reasons);
        var csv=Section14HistoryJsonApi.csv(new Section14HistoryService.Page(List.of(row),null));
        var lines=csv.split("\\r?\\n");assertEquals(3,lines.length);
        assertTrue(lines[0].contains("reasonOccurrenceNumber"));assertTrue(lines[0].contains("reasonMilestoneAh"));
        assertTrue(lines[1].contains("\"DISCHARGE_10AH\",\"1\",\"1970-01-01T00:00:00Z\",\"15.0\",\"16.0\",\"150.0\",\"10.0\""));
        assertTrue(lines[2].contains("\"DISCHARGE_10AH\",\"2\",\"1970-01-01T00:00:01Z\",\"15.0\",\"17.0\",\"150.0\",\"20.0\""));
        assertFalse(csv.contains("{\""));
    }
    @Test public void historySerializesActualAvailabilityAndComputationMethodsInRowsAndCsv(){
        var values=new CanonicalMeasurement.Values(null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,0);
        var reasons=List.of(new Reason(Code.DISCHARGE_TEST_RESULT,1,null,null,null,null,null));
        var record=new Section14HistoryService.Row(1,"str1",Instant.EPOCH,values,"PARTIAL",0,110,null,reasons,
                "SECTION14_TEST_SOH_UNAVAILABLE",null,"DISCHARGE_TEST_CAPACITY");
        var json=Section14HistoryJsonApi.row(record);
        assertEquals("SECTION14_TEST_SOH_UNAVAILABLE",json.get("availabilityWarning").getAsString());
        assertEquals("DISCHARGE_TEST_CAPACITY",json.get("sohMethod").getAsString());assertTrue(json.get("socMethod").isJsonNull());
        var csv=Section14HistoryJsonApi.csv(new Section14HistoryService.Page(List.of(record),null));
        assertTrue(csv.contains("availabilityWarning,socMethod,sohMethod"));
        assertTrue(csv.contains("SECTION14_TEST_SOH_UNAVAILABLE"));assertTrue(csv.contains("DISCHARGE_TEST_CAPACITY"));
        assertTrue(json.get("minimumCellSohPct").isJsonNull());
    }

}
