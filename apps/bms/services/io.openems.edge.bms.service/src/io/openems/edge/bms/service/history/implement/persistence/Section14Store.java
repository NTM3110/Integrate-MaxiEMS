package io.openems.edge.bms.service.history.implement.persistence;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Detail;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Filter;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Page;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Row;
import io.openems.edge.bms.service.history.model.Section14Selection.Code;
import io.openems.edge.bms.service.history.model.Section14Selection.Reason;
import io.openems.edge.bms.service.history.model.Section14Selection.State;
import io.openems.edge.bms.service.history.implement.Section14Selector;
import io.openems.edge.bms.service.measurement.implement.persistence.MeasurementSampleStore;
import io.openems.edge.bms.service.measurement.model.CanonicalMeasurement;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;
import io.openems.edge.bms.service.persistence.implement.StringConfigVersionStore;

/** Selected samples, reasons and the per-string replay/cadence state commit together. */
public final class Section14Store {
	private final BmsDatabase database;
	public Section14Store(BmsDatabase database) {this.database=database;}
	public void persist(BmsMonitoringSnapshot frame,double deadband,int freshness,Instant now) throws SQLException {
		this.persist(frame, deadband, freshness, now, Section14Selector.DEFAULT_FAST_MINUTES,
				Section14Selector.DEFAULT_FAST_LIMIT_MINUTES);
	}

	public void persist(BmsMonitoringSnapshot frame, double deadband, int freshness, Instant now,
			int fastMinutes, int fastLimitMinutes) throws SQLException {
		try(var connection=this.database.getConnection()) {
			connection.setAutoCommit(false);
			try {
				UUID stringId; int cells;double capacity,floatVoltage;
				try(var query=connection.prepareStatement("SELECT id,cell_count,capacity_ah,float_voltage FROM bms.bms_string WHERE string_key=? FOR UPDATE")) {
					query.setString(1,frame.stringKey());try(var row=query.executeQuery()) {
						if(!row.next()){connection.rollback();return;}
						stringId=row.getObject(1,UUID.class);cells=row.getInt(2);capacity=row.getDouble(3);floatVoltage=row.getDouble(4)*cells;
					}
				}
				var calculation = frame.calculationSnapshot();
				if (calculation != null && calculation.configVersionId() != null) {
					var settings = StringConfigVersionStore.settingsUsed(connection, stringId, calculation.configVersionId());
					if (settings.isEmpty()) throw new SQLException("Measurement configuration does not belong to the string", "23503");
					cells = ((Number) settings.get("cell_count")).intValue();
					var historicalCapacity = (Number) settings.get("capacity_ah");
					var historicalFloat = (Number) settings.get("float_voltage");
					capacity = historicalCapacity == null ? 0 : historicalCapacity.doubleValue();
					floatVoltage = historicalFloat == null ? 0 : historicalFloat.doubleValue() * cells;
				}
				if(!Double.isFinite(capacity)||capacity<=0) {connection.rollback();return;}
				try(var insert=connection.prepareStatement("INSERT INTO bms.section14_log_state(string_id) VALUES(?) ON CONFLICT DO NOTHING")) {
					insert.setObject(1,stringId);insert.executeUpdate();
				}
				var old=state(connection,stringId);
				var selection=Section14Selector.select(frame,old,new Section14Selector.Context(capacity,floatVoltage,deadband,cells,freshness,fastMinutes,fastLimitMinutes),now);
				if(selection.nextState().equals(old)) {connection.commit();return;}
				if(!selection.reasons().isEmpty()) {
					var sample=project(stringId,frame,cells,selection.reasons(),selection.dischargeEligible(),false,freshness,now);
					long id=MeasurementSampleStore.findOrInsert(connection,sample);
					bind(connection,id,selection.dischargeEligible()?"CURRENT_INFERRED":null,selection.reasons(),null,null,null,null,now);
				}
				saveState(connection,stringId,selection.nextState());connection.commit();
			}catch(SQLException|RuntimeException error){connection.rollback();throw error;}
		}
	}
	/** Caller holds string/event/process-attempt locks and owns the transaction + Ah checkpoint. */
	public static void recordDischarge(Connection connection,long sampleId,long processId,int attempt,double milestoneAh,boolean testResult,Instant now) throws SQLException {
		if(connection.getAutoCommit())throw new SQLException("Section14 discharge binding requires transaction");
		if(processId<1||attempt<0||!testResult&&(!Double.isFinite(milestoneAh)||milestoneAh<=0||milestoneAh%10!=0))
			throw new IllegalArgumentException("Invalid discharge milestone");
		var code=testResult?Code.DISCHARGE_TEST_RESULT:Code.DISCHARGE_10AH;
		var reason=new Reason(code,testResult?1:(long)(milestoneAh/10),null,null,null,null,testResult?null:milestoneAh);
		bind(connection,sampleId,null,List.of(reason),processId,attempt,null,null,now);
	}
	/** Stage-only periodic discharge has its own business attempt; no synthetic process is created. */
	public static void recordStageDischarge(Connection connection,long sampleId,long eventId,long stageId,int stageAttempt,
			double milestoneAh,boolean testResult,Instant now)throws SQLException{
		if(connection.getAutoCommit())throw new SQLException("Section14 discharge binding requires transaction");
		if(eventId<1||stageId<1||stageAttempt<0||!testResult&&(!Double.isFinite(milestoneAh)||milestoneAh<=0||milestoneAh%10!=0))
			throw new IllegalArgumentException("Invalid stage discharge milestone");
		try(var owner=connection.prepareStatement("SELECT 1 FROM bms.calibration_stage WHERE id=? AND calibration_event_id=?")){
			owner.setLong(1,stageId);owner.setLong(2,eventId);try(var row=owner.executeQuery()){
				if(!row.next())throw new SQLException("Section14 stage belongs to another event","23503");
			}
		}
		var reason=new Reason(testResult?Code.DISCHARGE_TEST_RESULT:Code.DISCHARGE_10AH,
				testResult?1:(long)(milestoneAh/10),null,null,null,null,testResult?null:milestoneAh);
		bind(connection,sampleId,null,List.of(reason),null,null,stageId,stageAttempt,now);
	}

	private static void bind(Connection connection,long id,String eligibility,List<Reason> reasons,Long process,Integer attempt,Long stage,Integer stageAttempt,Instant now)throws SQLException {
		try(var insert=connection.prepareStatement("INSERT INTO bms.section14_record(sample_id,selected_at,eligibility_source) VALUES(?,?,?) ON CONFLICT(sample_id) DO UPDATE SET eligibility_source=COALESCE(bms.section14_record.eligibility_source,excluded.eligibility_source)")) {
			insert.setLong(1,id);insert.setTimestamp(2,Timestamp.from(now));insert.setString(3,eligibility);insert.executeUpdate();
		}
		try(var insert=connection.prepareStatement("INSERT INTO bms.section14_record_reason(record_id,reason_code,occurrence_number,due_at,threshold_value,observed_value,reference_value,milestone_ah,process_id,attempt_number,stage_id,stage_attempt_number) VALUES(?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING")) {
			for(var r:reasons){insert.setLong(1,id);insert.setString(2,r.code().name());insert.setLong(3,r.occurrenceNumber());insert.setTimestamp(4,r.dueAt()==null?null:Timestamp.from(r.dueAt()));
				insert.setObject(5,r.thresholdValue());insert.setObject(6,r.observedValue());insert.setObject(7,r.referenceValue());insert.setObject(8,r.milestoneAh());insert.setObject(9,process);insert.setObject(10,attempt);insert.setObject(11,stage);insert.setObject(12,stageAttempt);insert.addBatch();}
			insert.executeBatch();
		}
	}
	private static State state(Connection connection,UUID id)throws SQLException {
		try(var query=connection.prepareStatement("SELECT * FROM bms.section14_log_state WHERE string_id=? FOR UPDATE")){query.setObject(1,id);try(var r=query.executeQuery()){
			r.next();return new State(r.getObject("last_source_generation",UUID.class),r.getLong("last_source_sequence"),instant(r,"last_captured_at"),instant(r,"next_periodic_due_at"),instant(r,"next_current_due_at"),
					r.getLong("current_episode_number"),r.getLong("voltage_episode_number"),r.getString("current_phase"),r.getBoolean("current_above"),r.getBoolean("voltage_outside"),
					instant(r,"current_excursion_started_at"),instant(r,"voltage_excursion_started_at"),instant(r,"next_voltage_due_at"));}}
	}
	private static void saveState(Connection connection,UUID id,State s)throws SQLException {
		try(var update=connection.prepareStatement("UPDATE bms.section14_log_state SET last_source_generation=?,last_source_sequence=?,last_captured_at=?,next_periodic_due_at=?,next_current_due_at=?,current_episode_number=?,voltage_episode_number=?,current_phase=?,current_above=?,voltage_outside=?,current_excursion_started_at=?,voltage_excursion_started_at=?,next_voltage_due_at=? WHERE string_id=?")) {
			update.setObject(1,s.generation());update.setLong(2,s.sequence());update.setTimestamp(3,stamp(s.capturedAt()));update.setTimestamp(4,stamp(s.nextPeriodicDueAt()));update.setTimestamp(5,stamp(s.nextCurrentDueAt()));update.setLong(6,s.currentEpisode());update.setLong(7,s.voltageEpisode());update.setString(8,s.currentPhase());update.setBoolean(9,s.currentAbove());update.setBoolean(10,s.voltageOutside());update.setTimestamp(11,stamp(s.currentExcursionStartedAt()));update.setTimestamp(12,stamp(s.voltageExcursionStartedAt()));update.setTimestamp(13,stamp(s.nextVoltageDueAt()));update.setObject(14,id);update.executeUpdate();
		}
	}
	public static CanonicalMeasurement project(UUID id,BmsMonitoringSnapshot f,int configured,List<Reason> reasons,boolean eligible,boolean includeCells,int freshnessSeconds,Instant now) {
		boolean periodic = reasons.stream().anyMatch(r -> r.code() == Code.PERIODIC_30M
				|| r.code() == Code.CURRENT_ABOVE_0_1C || r.code() == Code.VOLTAGE_OUTSIDE_FLOAT_BAND
				|| r.code() == Code.FLOAT_VOLTAGE_ALARM);
		boolean voltage=periodic||reasons.stream().anyMatch(r->r.code()==Code.VOLTAGE_OUTSIDE_FLOAT_BAND);
		boolean discharge=reasons.stream().anyMatch(r->r.code()==Code.DISCHARGE_10AH||r.code()==Code.DISCHARGE_TEST_RESULT);
		var v=f.string();
		boolean freshCurrent=Section14Selector.validCurrent(f,freshnessSeconds,now);
		Double selectedCurrent=freshCurrent?v.batteryCurrentA():null;
		var fresh=f.cells().values().stream().filter(c->c.quality()==BmsMonitoringSnapshot.CellMeasurementQuality.FRESH).toList();
		Double meanSoh=fresh.stream().filter(c->finite(c.sohPct())).mapToDouble(c->c.sohPct()).average().stream().boxed().findFirst().orElse(null);
		var values=new CanonicalMeasurement.Values(voltage?v.batteryVoltageV():null,periodic?v.midpointVoltageV():null,selectedCurrent,
				periodic&&freshCurrent?v.batteryPowerW():null,periodic&&freshCurrent?v.floatCurrentA():null,periodic?v.minCellVoltageV():null,periodic?v.maxCellVoltageV():null,
				periodic?v.averageCellVoltageV():null,periodic&&v.maxCellResistanceUohm()!=null?v.maxCellResistanceUohm().doubleValue():null,
				periodic?v.averageCellResistanceUohm():null,periodic||discharge?v.ambientTemperatureC():null,periodic?v.maxCellTemperatureC():null,
				periodic?v.averageCellTemperatureC():null,periodic&&eligible&&freshCurrent?v.batterySocPct():null,periodic&&eligible&&freshCurrent?v.remainingDischargeHours():null,
				discharge?meanSoh:null,discharge?v.minimumCellSohPct():null,
				periodic?extreme(fresh,BmsMonitoringSnapshot.CellMeasurements::voltageV,false):null,
				periodic?extreme(fresh,BmsMonitoringSnapshot.CellMeasurements::voltageV,true):null,
				periodic?extreme(fresh,BmsMonitoringSnapshot.CellMeasurements::resistanceUohm,true):null,
				periodic?extreme(fresh,BmsMonitoringSnapshot.CellMeasurements::temperatureC,true):null,
				discharge?extreme(fresh,BmsMonitoringSnapshot.CellMeasurements::sohPct,false):null,fresh.size());
		var calc=f.calculationSnapshot();
		var context=new CanonicalMeasurement.Context(configured,f.currentMeasuredAt(),f.currentQuality().name(),f.currentDirectionMapping().name(),0,
				fresh.size()==configured?"FRESH":"PARTIAL",freshCurrent?null:calc!=null&&calc.currentWarning()!=null?calc.currentWarning():"CURRENT_MEASUREMENT_UNAVAILABLE",f.qualityWarning(),
				f.socEstimator()==null?null:f.socEstimator().method(),f.sohEstimator()==null?null:f.sohEstimator().method(),
				freshCurrent&&calc!=null?calc.stringCurrent():null,selectedCurrent,f.stale(),calc==null?null:calc.configVersionId());
		var children=includeCells?f.cells().values().stream().map(c->new CanonicalMeasurement.Cell(c.cellIndex(),c.voltageV(),c.resistanceUohm(),c.temperatureC(),c.socPct(),c.sohPct(),null,c.quality().name(),c.availabilityWarning(),c.measuredAtEpochMs(),c.socEstimator()==null?null:c.socEstimator().method(),c.sohEstimator()==null?null:c.sohEstimator().method())).toList():List.<CanonicalMeasurement.Cell>of();
		return new CanonicalMeasurement(id,new CanonicalMeasurement.Source(f.sourceGeneration(),f.sourceSequence(),f.capturedAt()),context,values,children);
	}
	private static Integer extreme(List<BmsMonitoringSnapshot.CellMeasurements> cells,java.util.function.Function<BmsMonitoringSnapshot.CellMeasurements,Double> getter,boolean maximum){
		return cells.stream().filter(c->finite(getter.apply(c))).min((a,b)->{int compared=Double.compare(getter.apply(a),getter.apply(b));return compared==0?Integer.compare(a.cellIndex(),b.cellIndex()):maximum?-compared:compared;}).map(BmsMonitoringSnapshot.CellMeasurements::cellIndex).orElse(null);
	}
	private static boolean finite(Double v){return v!=null&&Double.isFinite(v);}
	private static Timestamp stamp(Instant value){return value==null?null:Timestamp.from(value);}
	private static Instant instant(ResultSet row,String column)throws SQLException{var value=row.getTimestamp(column);return value==null?null:value.toInstant();}
	public Page list(Filter f)throws SQLException {
		Instant cursorAt=null;Long cursorId=null;
		if(f.cursor()!=null)try{
			if(f.cursor().length()>160)throw new IllegalArgumentException();
			var parts=new String(Base64.getUrlDecoder().decode(f.cursor()),java.nio.charset.StandardCharsets.UTF_8).split("\\|",-1);
			cursorAt=Instant.parse(parts[0]);cursorId=Long.valueOf(parts[1]);
			if(parts.length!=2||cursorId<1)throw new IllegalArgumentException();
		}catch(RuntimeException error){throw new IllegalArgumentException("Invalid history cursor");}
		try(var connection=this.database.getConnection()) {
			connection.setReadOnly(true);connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);connection.setAutoCommit(false);
			try(var query=connection.prepareStatement("""
					SELECT m.id,s.string_key FROM bms.section14_record r JOIN bms.measurement_sample m ON m.id=r.sample_id
					JOIN bms.bms_string s ON s.id=m.string_id
					WHERE (?::text IS NULL OR s.string_key=?) AND (?::timestamptz IS NULL OR m.measured_at>=?)
						AND (?::timestamptz IS NULL OR m.measured_at<=?) AND (?::text IS NULL OR m.quality_code=?)
						AND (?::text IS NULL OR EXISTS(SELECT 1 FROM bms.section14_record_reason x WHERE x.record_id=m.id AND x.reason_code=?))
						AND (?::bigint IS NULL OR EXISTS(SELECT 1 FROM bms.section14_record_reason x LEFT JOIN bms.calibration_process p ON p.id=x.process_id LEFT JOIN bms.calibration_stage stage ON stage.id=x.stage_id WHERE x.record_id=m.id AND COALESCE(p.calibration_event_id,stage.calibration_event_id)=?))
						AND (?::timestamptz IS NULL OR (m.measured_at,m.id)<(?,?))
					ORDER BY m.measured_at DESC,m.id DESC LIMIT ?
					""")) {
				query.setString(1,f.stringKey());query.setString(2,f.stringKey());query.setTimestamp(3,stamp(f.from()));query.setTimestamp(4,stamp(f.from()));
				query.setTimestamp(5,stamp(f.to()));query.setTimestamp(6,stamp(f.to()));query.setString(7,f.quality());query.setString(8,f.quality());
				query.setString(9,f.reason());query.setString(10,f.reason());query.setObject(11,f.eventId());query.setObject(12,f.eventId());
				query.setTimestamp(13,stamp(cursorAt));query.setTimestamp(14,stamp(cursorAt));query.setObject(15,cursorId);query.setInt(16,f.limit()+1);
				var ids=new ArrayList<Long>();var keys=new ArrayList<String>();try(var rows=query.executeQuery()){while(rows.next()){ids.add(rows.getLong(1));keys.add(rows.getString(2));}}
				var records=new ArrayList<Row>();for(int i=0;i<Math.min(f.limit(),ids.size());i++)records.add(readRow(connection,ids.get(i),keys.get(i)));
				String next=null;
				if(ids.size()>f.limit()&&!records.isEmpty()){
					var last=records.get(records.size()-1);next=Base64.getUrlEncoder().withoutPadding().encodeToString((last.measuredAt()+"|"+last.id()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
				}
				connection.commit();return new Page(records,next);
			}catch(SQLException|RuntimeException error){connection.rollback();throw error;}
		}
	}
	public Detail get(long id)throws SQLException {
		if(id<1)throw new IllegalArgumentException("Invalid recordId");
		try(var connection=this.database.getConnection()) {
			connection.setReadOnly(true);connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);connection.setAutoCommit(false);
			try(var query=connection.prepareStatement("SELECT s.string_key FROM bms.section14_record r JOIN bms.measurement_sample m ON m.id=r.sample_id JOIN bms.bms_string s ON s.id=m.string_id WHERE m.id=?")) {
				query.setLong(1,id);String key;try(var row=query.executeQuery()){if(!row.next())throw new IllegalArgumentException("Measurement history record not found");key=row.getString(1);}
				var row = readRow(connection, id, key);
				var sample = MeasurementSampleStore.load(connection, id);
				var usedConfig = StringConfigVersionStore.settingsUsed(connection, sample.stringId(),
						sample.context().configVersionId());
				connection.commit();
				return new Detail(row, sample.cells(), usedConfig);
			}catch(SQLException|RuntimeException error){connection.rollback();throw error;}
		}
	}
	private static Row readRow(Connection connection,long id,String key)throws SQLException {
		var sample=MeasurementSampleStore.load(connection,id);String eligibility;
		try(var query=connection.prepareStatement("SELECT eligibility_source FROM bms.section14_record WHERE sample_id=?")){query.setLong(1,id);try(var row=query.executeQuery()){row.next();eligibility=row.getString(1);}}
		var reasons=new ArrayList<Reason>();
		try(var query=connection.prepareStatement("SELECT reason_code,occurrence_number,due_at,threshold_value,observed_value,reference_value,milestone_ah FROM bms.section14_record_reason WHERE record_id=? ORDER BY reason_code,occurrence_number")){
			query.setLong(1,id);try(var rows=query.executeQuery()){while(rows.next())reasons.add(new Reason(Code.valueOf(rows.getString(1)),rows.getLong(2),rows.getTimestamp(3)==null?null:rows.getTimestamp(3).toInstant(),
					number(rows,4),number(rows,5),number(rows,6),number(rows,7)));}}
		return new Row(id,key,sample.source().measuredAt(),sample.values(),sample.context().qualityCode(),sample.values().validCellCount()==null?0:sample.values().validCellCount(),sample.context().configuredCellCount(),eligibility,reasons,
				availabilityWarning(sample.context()),sample.context().socMethod(),sample.context().sohMethod());
	}
	static String availabilityWarning(CanonicalMeasurement.Context context){
		var value=java.util.stream.Stream.of(context.currentWarning(),context.stringWarning())
				.filter(warning->warning!=null&&!warning.isBlank()).distinct().collect(java.util.stream.Collectors.joining("; "));
		return value.isEmpty()?null:value;
	}

	private static Double number(ResultSet rows,int column)throws SQLException {var value=rows.getBigDecimal(column);return value==null?null:value.doubleValue();}
}
