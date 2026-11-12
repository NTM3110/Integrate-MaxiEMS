package io.openems.edge.bms.service.history.contracts;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import io.openems.edge.bms.service.history.model.Section14Selection.Reason;
import io.openems.edge.bms.service.measurement.model.CanonicalMeasurement;

/** Read-only, typed history; live graphs continue to read the atomic RAM frame. */
public interface Section14HistoryService {
	record Filter(String stringKey, Instant from, Instant to, String reason, String quality, Long eventId, int limit, String cursor) {
		public Filter {
			if(limit<1||limit>500)throw new IllegalArgumentException("History limit must be 1..500");
			if(from!=null&&to!=null&&from.isAfter(to))throw new IllegalArgumentException("Invalid history time range");
			if(reason!=null)io.openems.edge.bms.service.history.model.Section14Selection.Code.valueOf(reason);
			if(quality!=null&&!List.of("FRESH","PARTIAL","VALID","STALE","CONFIGURATION_MISMATCH","CURRENT_UNAVAILABLE","CELL_DATA_INCOMPLETE","INVALID").contains(quality))throw new IllegalArgumentException("Invalid quality");
		}
	}
	record Row(long id,String stringKey,Instant measuredAt,CanonicalMeasurement.Values measurements,
			String qualityCode,int coverageCount,int configuredCellCount,String eligibilitySource,List<Reason> reasons,
			String availabilityWarning,String socMethod,String sohMethod) {
		public Row(long id,String stringKey,Instant measuredAt,CanonicalMeasurement.Values measurements,
				String qualityCode,int coverageCount,int configuredCellCount,String eligibilitySource,List<Reason> reasons){
			this(id,stringKey,measuredAt,measurements,qualityCode,coverageCount,configuredCellCount,eligibilitySource,reasons,null,null,null);
		}
		public Row {reasons=List.copyOf(reasons);}
	}
	record Page(List<Row> records,String nextCursor) { public Page {records=List.copyOf(records);} }
	record Detail(Row record, List<CanonicalMeasurement.Cell> cells, Map<String, Object> usedConfig) {
		public Detail(Row record, List<CanonicalMeasurement.Cell> cells) {
			this(record, cells, Map.of());
		}

		public Detail {
			cells = List.copyOf(cells);
			usedConfig = Map.copyOf(usedConfig);
		}
	}
	Page list(Filter filter) throws SQLException;
	Detail get(long id) throws SQLException;
}
