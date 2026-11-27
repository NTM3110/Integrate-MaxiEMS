package io.openems.edge.bms.service.alarms.implement.persistence;

import static org.junit.Assert.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import org.junit.*;
import org.postgresql.ds.PGSimpleDataSource;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;
import io.openems.edge.bms.service.strings.implement.persistence.repository.R3StringRepository;
import io.openems.edge.bms.service.strings.model.BmsStringModels.Definition;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.CurrentQuality;
import io.openems.edge.bms.service.monitoring.model.*;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.*;
import io.openems.edge.bms.service.alarms.implement.AlarmLifecyclePolicy;
import io.openems.edge.bms.service.monitoring.contracts.MonitoringAlarmService.AlarmFilter;

/** Dedicated externally migrated fixture; never uses the operational database. */
public class R3SensorBatchAlarmPostgresTest {
 private UUID generation=UUID.randomUUID();
 private Instant start=Instant.parse("2026-11-18T03:21:00Z");
 @Test public void simultaneousBatchFailuresProduceOneDurableIncident() throws Exception {
  var url=System.getenv("BMS_R3_SENSOR_TEST_POSTGRES_URL");
  Assume.assumeTrue(url!=null&&!url.isBlank());
  var source=new PGSimpleDataSource();source.setUrl(url);
  source.setUser(System.getenv("BMS_R3_SENSOR_TEST_POSTGRES_USER"));
  source.setPassword(System.getenv("BMS_R3_SENSOR_TEST_POSTGRES_PASSWORD"));
  try(var c=source.getConnection();var q=c.createStatement();var r=q.executeQuery("SELECT current_database(),(SELECT count(*) FROM bms.battery_string)")) {
   assertTrue(r.next());assertEquals("bms_test_r3_sensor",r.getString(1));assertEquals(0,r.getInt(2));
  }
  var db=new BmsDatabase(){public Connection getConnection()throws SQLException{return source.getConnection();}public boolean isAvailable(){return true;}public boolean usesR3Schema(){return true;}};
  new R3StringRepository(db).synchronize(new Definition(1,"Sensor fixture",24,"Brand","Model",100,1.8,2.25,2.35,500,0,0,0,0,"bridge1",1).withNominalVoltages(2.0,110));
  var store=new MonitoringAlarmStore(db);var policy=AlarmLifecyclePolicy.defaults();
  store.process(frame(1,false,OperatingMode.FLOAT,0.0,90,List.of(new AlarmDetail(Alarm.SENSOR_MODULE_FAILURE,1,null,null,"MODBUS_COMMUNICATION_FAILED"),new AlarmDetail(Alarm.SENSOR_MODULE_FAILURE,2,null,null,"MODBUS_COMMUNICATION_FAILED"))),policy,start.plusSeconds(1),0.2,60);
  var rows=store.listR3("str1",true,0,100,AlarmFilter.none()).alarms();
  assertEquals("One failed batch must produce one incident, not one occurrence per module",1,rows.size());
  var id=rows.getFirst().id();
  var checkpoint=store.listR3("str1",true,0,100,AlarmFilter.none()).processorCheckpoint();
  var activeFrame=failed(1,1,2);var evaluations=new java.util.EnumMap<Alarm,AlarmEvaluation>(Alarm.class);
  for(var alarm:Alarm.values())evaluations.put(alarm,AlarmEvaluation.UNAVAILABLE);
  var waiting=new BmsMonitoringSnapshot("str1",BmsMonitoringSnapshot.NO_SOURCE_GENERATION,0,start,null,CurrentQuality.MISSING,true,null,activeFrame.string(),Map.of(),activeFrame.thresholds(),ActiveCalibrationContext.none(),ModeEvidence.unknown(BmsMonitoringSnapshot.NO_SOURCE_GENERATION,0,start,"Waiting for complete batch"),BmsCurrentDirectionMapping.NEGATIVE,Set.of(),0,List.of(),"Waiting for complete batch",null,UUID.randomUUID(),1,evaluations);
  for(int poll=0;poll<5;poll++)assertEquals(MonitoringAlarmStore.ProcessResult.WAITING_FOR_SOURCE,store.process(waiting,policy,start.plusSeconds(2)));
  var afterWaiting=store.listR3("str1",true,0,100,AlarmFilter.none());
  assertEquals(checkpoint,afterWaiting.processorCheckpoint());
  assertEquals(List.of(1,2),afterWaiting.alarms().getFirst().currentAffectedCellIndices());
  assertTrue(afterWaiting.alarms().getFirst().conditionActive());
  assertEquals(MonitoringAlarmStore.SensorOutputState.ACTIVE,store.sensorOutputState("str1"));

  assertEquals(List.of(1,2),rows.getFirst().affectedCellIndices());
  assertEquals(List.of(1,2),rows.getFirst().triggerAffectedCellIndices());
  assertEquals(List.of(1,2),rows.getFirst().transitions().getFirst().affectedCellIndices());
  store.process(failed(2,2),policy,start.plusSeconds(2));
  var partial=store.listR3("str1",true,0,100,AlarmFilter.none()).alarms().getFirst();
  assertEquals(id,partial.id());assertEquals(List.of(2),partial.currentAffectedCellIndices());
  assertEquals(List.of(1,2),partial.affectedCellIndices());
  assertEquals(1,store.listR3("str1",true,0,100,new AlarmFilter(null,null,1,null,null)).alarms().size());
  assertTrue(store.listR3("str1",true,0,100,new AlarmFilter(null,null,3,null,null)).alarms().isEmpty());
  store.process(failed(3,3),policy,start.plusSeconds(3));
  assertEquals(List.of(1,2,3),store.listR3("str1",true,0,100,AlarmFilter.none()).alarms().getFirst().affectedCellIndices());
  // Seed an actual legacy per-cell active state to verify safe upgrade recovery.
  try(var c=source.getConnection();var q=c.createStatement()) {
   q.execute("INSERT INTO bms.alarm_occurrence SELECT (jsonb_populate_record(NULL::bms.alarm_occurrence,to_jsonb(o)||jsonb_build_object('id',99001,'subject_key','CELL:7','cell_index',7))).* FROM bms.alarm_occurrence o WHERE id="+id);
   q.execute("INSERT INTO bms.alarm_condition SELECT (jsonb_populate_record(NULL::bms.alarm_condition,to_jsonb(o)||jsonb_build_object('subject_key','CELL:7','cell_index',7,'occurrence_id',99001))).* FROM bms.alarm_condition o WHERE alarm_type='SENSOR_MODULE_FAILURE' AND subject_key='STRING'");
  }
  for(int sample=4;sample<=5;sample++) store.process(failed(sample),policy,start.plusSeconds(sample));
  assertEquals(2,store.listR3("str1",false,0,100,AlarmFilter.none()).alarms().size());
  store.process(failed(5),policy,start.plusSeconds(5)); // replay cannot count as a third healthy acquisition
  assertEquals(2,store.listR3("str1",false,0,100,AlarmFilter.none()).alarms().size());
  store.process(failed(6),policy,start.plusSeconds(6));
  assertTrue(store.listR3("str1",false,0,100,AlarmFilter.none()).alarms().isEmpty());
  var closed=store.listR3("str1",true,0,100,AlarmFilter.none()).alarms().stream().filter(v->v.id()==id).findFirst().orElseThrow();
  assertEquals(List.of(1,2),closed.triggerAffectedCellIndices());
  assertEquals(List.of(1,2,3),closed.affectedCellIndices());assertTrue(closed.currentAffectedCellIndices().isEmpty());
  assertEquals("CLEARED",closed.status());
  assertTrue(store.listR3("str1",true,0,100,AlarmFilter.none()).alarms().stream().filter(v->v.id()==99001).findFirst().orElseThrow().currentAffectedCellIndices().isEmpty());
  // Old inactive CELL:7 state must not produce another per-cell incident.
  store.process(failed(7,7,8),policy,start.plusSeconds(7));
  var active=store.listR3("str1",false,0,100,AlarmFilter.none()).alarms();
  assertEquals(1,active.size());assertNotEquals(id,active.getFirst().id());
  assertEquals("STRING",active.getFirst().subjectKey());
  assertEquals(List.of(7,8),active.getFirst().affectedCellIndices());
  new R3StringRepository(db).synchronize(new Definition(2,"Other string",24,"Brand","Model",100,1.8,2.25,2.35,500,0,0,0,0,"bridge2",1).withNominalVoltages(2.0,110));
  var second=failed(8,7,8);
  var other=new BmsMonitoringSnapshot("str2",second.snapshotGeneration(),second.snapshotSequence(),second.capturedAt(),second.currentMeasuredAt(),second.currentQuality(),second.stale(),second.reference(),second.string(),second.cells(),second.thresholds(),second.activeCalibration(),second.operatingMode(),second.currentDirectionMapping(),second.activeAlarms(),second.alarmMask(),second.alarmDetails(),second.qualityWarning());
  store.process(other,policy,start.plusSeconds(8));
  assertEquals(1,store.listR3("str1",false,0,100,AlarmFilter.none()).alarms().size());
  assertEquals(1,store.listR3("str2",false,0,100,AlarmFilter.none()).alarms().size());
  assertEquals(2,store.listR3(null,false,0,100,AlarmFilter.none()).alarms().size());

  try(var c=source.getConnection();var q=c.createStatement();var r=q.executeQuery("SELECT count(*) FROM pg_tables WHERE schemaname='bms'")) {assertTrue(r.next());assertEquals(29,r.getInt(1));}

 }
 private BmsMonitoringSnapshot failed(long sequence,int... indices) {
  return frame(sequence,false,OperatingMode.FLOAT,0.0,90,java.util.Arrays.stream(indices).mapToObj(index->new AlarmDetail(Alarm.SENSOR_MODULE_FAILURE,index,null,null,"MODBUS_COMMUNICATION_FAILED")).toList());
 }

	private BmsMonitoringSnapshot frame(long sequence, boolean stale, OperatingMode mode, Double current,
			double soc, List<AlarmDetail> details) {
		var at = this.start.plusSeconds(sequence);
		var alarms = java.util.EnumSet.noneOf(Alarm.class);
		for (var detail : details) alarms.add(detail.alarm());
		int mask = alarms.stream().mapToInt(Alarm::mask).reduce(0, (left, right) -> left | right);
		var reference = (BmsMonitoringSnapshot.ReferenceIdentity) null;
		var string = new BmsMonitoringSnapshot.StringMeasurements(253.0, 126.5, current,
				current == null ? null : 253.0 * current,
				mode == OperatingMode.FLOAT && current != null && current < 0 ? -current : null,
				2.2, 2.4, 2.3, 2_600, 1_800.0, 25.0, 27.0, 25.5, soc, null, 88.0, 85.0);
		var cells = Map.of(7, new BmsMonitoringSnapshot.CellMeasurements(7, 2.3, 2_600.0, 25.0, soc, 85.0,
				null, 2_250.0));
		var thresholds = new BmsMonitoringSnapshot.AppliedThresholds(0.15, 0.15, 200, 242, 1.25,
				4, 6, 3, 0.3, 40, 70, 40, 2);
		var context = ActiveCalibrationContext.none();
		var modeEvidence = new ModeEvidence(mode, ModeSource.ACTIVE_CALIBRATION, at, this.generation, sequence,
				mode == OperatingMode.UNKNOWN ? ModeQuality.UNAVAILABLE : ModeQuality.VALID, "fixture");
		return new BmsMonitoringSnapshot("str1", this.generation, sequence, at, at.toEpochMilli(),
				stale ? CurrentQuality.RETAINED : CurrentQuality.FRESH, stale, reference, string, cells, thresholds,
				context, modeEvidence, BmsCurrentDirectionMapping.NEGATIVE, Set.copyOf(alarms), mask, details,
				stale ? "stale" : null);
	}

}
