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


/** Tests only an externally provisioned disposable database, never operational history. */
public class R3AlarmHistoryClearPostgresTest {
 private UUID generation=UUID.randomUUID();
 private Instant start=Instant.parse("2026-11-18T03:21:00Z");
 @Test(timeout=30000) public void purgeDeletesClosedRowsPreservesLiveAndMeasurementDataAndRollsBackAtomically() throws Exception {
  var url=System.getenv("BMS_R3_CLEAR_TEST_POSTGRES_URL");Assume.assumeTrue(url!=null&&!url.isBlank());
  var source=new PGSimpleDataSource();source.setUrl(url);source.setUser(System.getenv("BMS_R3_CLEAR_TEST_POSTGRES_USER"));source.setPassword(System.getenv("BMS_R3_CLEAR_TEST_POSTGRES_PASSWORD"));
  try(var c=source.getConnection();var q=c.createStatement();var r=q.executeQuery("SELECT current_database(),(SELECT count(*) FROM bms.battery_string)")) {
   assertTrue(r.next());assertEquals("bms_test_r3_alarm_clear",r.getString(1));assertEquals(0,r.getInt(2));
  }
  var db=new BmsDatabase(){public Connection getConnection()throws SQLException{return source.getConnection();}public boolean isAvailable(){return true;}public boolean usesR3Schema(){return true;}};
  for(int index=1;index<=2;index++)new R3StringRepository(db).synchronize(new Definition(index,"Clear fixture",24,"Brand","Model",100,1.8,2.25,2.35,500,0,0,0,0,"bridge"+index,1).withNominalVoltages(2.0,110));
  var actorId=UUID.randomUUID();
  try(var c=source.getConnection();var q=c.prepareStatement("INSERT INTO bms.account(id,username,credential_epoch,display_name,enabled,bms_role,password_hash,salt,algorithm,changed_at,row_epoch) VALUES (?,'clear-admin',1,'Clear Administrator',true,'PLATFORM_ADMIN',decode('00','hex'),decode('00','hex'),'PBKDF2WithHmacSHA256',now(),1)")) {q.setObject(1,actorId);q.executeUpdate();}
  var actor=new io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal(actorId,"clear-admin","Clear Administrator",Set.of(io.openems.edge.bms.service.auth.model.PlatformRole.PLATFORM_ADMIN));
  var clear=new AlarmHistoryClearStore(db);var store=new MonitoringAlarmStore(db);var policy=AlarmLifecyclePolicy.defaults();
  store.process(failed(1,1,2),policy,start.plusSeconds(1));
  for(int sample=2;sample<=4;sample++)store.process(failed(sample),policy,start.plusSeconds(sample));
  var closed=store.listR3("str1",true,0,100,AlarmFilter.none()).alarms().getFirst();
  store.process(failed(5,4),policy,start.plusSeconds(5));
  store.process(otherString(failed(1,7,8)),policy,start.plusSeconds(1));
  try(var c=source.getConnection();var q=c.createStatement()) {
   q.execute("INSERT INTO bms.alarm_occurrence SELECT (jsonb_populate_record(NULL::bms.alarm_occurrence,to_jsonb(o)||jsonb_build_object('id',99003,'alarm_type','BATTERY_VOLTAGE_HIGH','subject_key','STRING','cell_index',NULL))).* FROM bms.alarm_occurrence o WHERE id="+closed.id());
   q.execute("INSERT INTO bms.alarm_occurrence SELECT (jsonb_populate_record(NULL::bms.alarm_occurrence,to_jsonb(o)||jsonb_build_object('id',99004,'alarm_type','LOW_SOC','subject_key','STRING','cell_index',NULL,'status','LATCHED','cleared_at',NULL,'trigger_latching',true))).* FROM bms.alarm_occurrence o WHERE id="+closed.id());
   q.execute("INSERT INTO bms.email_delivery(transition_id,occurrence_id,recipient,kind,status,attempt_count,next_attempt_at,sent_at) SELECT id,occurrence_id,'test@example.invalid','RAISED','SENT',1,now(),now() FROM bms.alarm_transition WHERE occurrence_id="+closed.id()+" AND transition_type='RAISED'");
   q.execute("INSERT INTO bms.alarm_occurrence SELECT (jsonb_populate_record(NULL::bms.alarm_occurrence,to_jsonb(o)||jsonb_build_object('id',99005,'string_id',(SELECT id FROM bms.battery_string WHERE string_key='str2')))).* FROM bms.alarm_occurrence o WHERE id="+closed.id());
   q.execute("INSERT INTO bms.email_delivery(transition_id,occurrence_id,recipient,kind,status,attempt_count,next_attempt_at) SELECT t.id,t.occurrence_id,'live@example.invalid','RAISED','PENDING',0,now() FROM bms.alarm_transition t JOIN bms.alarm_occurrence o ON o.id=t.occurrence_id JOIN bms.battery_string s ON s.id=o.string_id WHERE s.string_key='str2' AND t.transition_type='RAISED' AND o.cleared_at IS NULL");
   q.execute("WITH action AS (INSERT INTO bms.audit_action(recorded_at,actor_kind,actor_account_id,actor_name_at_action,actor_role_at_action,command_code,outcome,ack_occurrence_id) VALUES (now(),'ACCOUNT','"+actorId+"','Clear Administrator','PLATFORM_ADMIN','ACKNOWLEDGE_ALARM','SUCCESS',"+closed.id()+") RETURNING id) INSERT INTO bms.alarm_transition(occurrence_id,action_id,transition_type,occurred_at,from_status,to_status,source_generation,source_sequence,captured_at) SELECT o.id,a.id,'ACKNOWLEDGED',now(),'CLEARED','CLEARED',o.trigger_source_generation,o.trigger_source_sequence,o.trigger_captured_at FROM bms.alarm_occurrence o CROSS JOIN action a WHERE o.id="+closed.id());
   q.execute("UPDATE bms.alarm_occurrence SET ack_transition_id=(SELECT id FROM bms.alarm_transition WHERE occurrence_id="+closed.id()+" AND transition_type='ACKNOWLEDGED') WHERE id="+closed.id());
   q.execute("INSERT INTO bms.audit_action(id,recorded_at,actor_kind,actor_account_id,actor_name_at_action,actor_role_at_action,command_code,outcome) VALUES (99010,now(),'ACCOUNT','"+actorId+"','Clear Administrator','PLATFORM_ADMIN','ACCOUNT_UPDATED','SUCCESS')");
   q.execute("INSERT INTO bms.audit_action(id,recorded_at,actor_kind,actor_account_id,actor_name_at_action,actor_role_at_action,command_code,outcome,ack_occurrence_id,ack_before_status,ack_before_actor_name) VALUES (99011,now(),'ACCOUNT','"+actorId+"','Clear Administrator','PLATFORM_ADMIN','ALARM_ACKNOWLEDGED','SUCCESS',"+closed.id()+",'ACTIVE','Old alarm actor')");
   q.execute("INSERT INTO bms.string_change(action_id,string_id,change_kind,observation_state) SELECT 99011,id,'CONFIG','PRESENT' FROM bms.battery_string WHERE string_key='str1'");
   q.execute("INSERT INTO bms.alarm_condition SELECT (jsonb_populate_record(NULL::bms.alarm_condition,to_jsonb(o)||jsonb_build_object('subject_key','CELL:9','cell_index',9,'lifecycle_status','INACTIVE','condition_active',false,'raise_count',0,'clear_count',0,'occurrence_id',"+closed.id()+"))).* FROM bms.alarm_condition o JOIN bms.battery_string x ON x.id=o.string_id WHERE x.string_key='str1' AND o.alarm_type='SENSOR_MODULE_FAILURE' AND o.subject_key='STRING'");



   q.execute("INSERT INTO bms.measurement(string_id,source_generation,source_sequence,measured_at,mapping_version,quality_code,stale,config_version_id,battery_voltage_v) SELECT id,'"+generation+"',99,now(),1,'FRESH',false,current_config_version_id,260 FROM bms.battery_string WHERE string_key='str1'");
   q.execute("INSERT INTO bms.measurement_use(measurement_id,selected_at,quality,purpose) SELECT id,now(),'FRESH','HISTORY' FROM bms.measurement");
   q.execute("INSERT INTO bms.measurement_reason(use_id,ordinal,reason_code,alarm_occurrence_id,occurrence_number,due_at,threshold_value,observed_value) SELECT id,1,'FLOAT_VOLTAGE_ALARM',99003,99003,now(),253,260 FROM bms.measurement_use");
  }
  var state=stateDigest(source);var occurrenceCount=count(source,"bms.alarm_occurrence");var transitionCount=count(source,"bms.alarm_transition");var actionCount=count(source,"bms.audit_action");
  var forbidden=new io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal(actorId,"clear-admin","Clear Administrator",Set.of(io.openems.edge.bms.service.auth.model.PlatformRole.BMS_OPERATOR));
  assertThrows(SecurityException.class,()->clear.clear(forbidden));assertEquals(actionCount,count(source,"bms.audit_action"));
  try(var c=source.getConnection();var q=c.createStatement()){q.execute("UPDATE bms.account SET bms_role='BMS_OPERATOR' WHERE username='clear-admin'");}
  assertThrows(SecurityException.class,()->clear.clear(actor));
  try(var c=source.getConnection();var q=c.createStatement()){q.execute("UPDATE bms.account SET bms_role='PLATFORM_ADMIN' WHERE username='clear-admin'");}


  // Protect a live email if corrupt legacy data points it to another occurrence's closed transition.
  try(var c=source.getConnection();var q=c.createStatement()) {
   q.execute("INSERT INTO bms.email_delivery(transition_id,occurrence_id,recipient,kind,status,attempt_count,next_attempt_at) SELECT t.id,o.id,'crosslinked@example.invalid','RAISED','PENDING',0,now() FROM bms.alarm_transition t CROSS JOIN bms.alarm_occurrence o JOIN bms.battery_string s ON s.id=o.string_id WHERE t.occurrence_id="+closed.id()+" AND t.transition_type='RAISED' AND s.string_key='str2' AND o.cleared_at IS NULL");
  }
  var invalid=assertThrows(SQLException.class,()->clear.clear(actor));assertEquals("55000",invalid.getSQLState());
  assertEquals(occurrenceCount,count(source,"bms.alarm_occurrence"));assertEquals(transitionCount,count(source,"bms.alarm_transition"));assertEquals(0,countMarkers(source));assertEquals(state,stateDigest(source));
  try(var c=source.getConnection();var q=c.createStatement()){q.execute("DELETE FROM bms.email_delivery WHERE recipient='crosslinked@example.invalid'");}
  var first=clear.clear(actor);assertEquals(3,first.deletedCount());
  assertEquals(4,first.deletedTransitionCount());assertEquals(1,first.deletedEmailCount());
  assertEquals(3,store.listR3(null,true,0,100,AlarmFilter.none()).alarms().size());
  assertTrue(store.listR3(null,true,0,100,new AlarmFilter(null,"CLEARED",null,null,null)).alarms().isEmpty());
  assertEquals(state,stateDigest(source));assertEquals(occurrenceCount-3,count(source,"bms.alarm_occurrence"));assertEquals(transitionCount-4,count(source,"bms.alarm_transition"));
  assertEquals(1,count(source,"bms.measurement"));assertEquals(1,count(source,"bms.measurement_reason"));assertEquals(1,count(source,"bms.email_delivery"));
  try(var c=source.getConnection();var q=c.createStatement()) {
   try(var r=q.executeQuery("SELECT alarm_occurrence_id,occurrence_number,alarm_history_purged_at,reason_code,observed_value,threshold_value FROM bms.measurement_reason")) {
    assertTrue(r.next());assertNull(r.getObject(1));assertNull(r.getObject(2));assertNotNull(r.getTimestamp(3));assertEquals("FLOAT_VOLTAGE_ALARM",r.getString(4));assertEquals(260,r.getInt(5));assertEquals(253,r.getInt(6));
   }
   try(var r=q.executeQuery("SELECT count(*) FROM bms.audit_action WHERE ack_occurrence_id IS NOT NULL")) {r.next();assertEquals(0,r.getLong(1));}
   try(var r=q.executeQuery("SELECT occurrence_id FROM bms.alarm_condition WHERE subject_key='CELL:9'")) {assertTrue(r.next());assertNull(r.getObject(1));}
   assertThrows(SQLException.class,()->q.execute("UPDATE bms.measurement_reason SET alarm_history_purged_at=NULL WHERE reason_code='FLOAT_VOLTAGE_ALARM'"));

   try(var r=q.executeQuery("SELECT count(*) FROM bms.audit_action WHERE id=99010 AND command_code='ACCOUNT_UPDATED'")) {r.next();assertEquals(1,r.getLong(1));}
   try(var r=q.executeQuery("SELECT a.ack_occurrence_id,a.ack_before_status,a.ack_before_actor_name,c.observation_state FROM bms.audit_action a JOIN bms.string_change c ON c.action_id=a.id WHERE a.id=99011")) {assertTrue(r.next());assertNull(r.getObject(1));assertNull(r.getObject(2));assertNull(r.getObject(3));assertEquals("PRESENT",r.getString(4));}
  }
  assertEquals(1,countMarkers(source));var repeat=clear.clear(actor);assertEquals(0,repeat.deletedCount());


  // Outbox enqueue must acquire the shared purge guard BEFORE it locks transitions/FK parents.
  var mailExecutor=java.util.concurrent.Executors.newSingleThreadExecutor();
  try(var held=source.getConnection();var lock=held.createStatement()) {
   held.setAutoCommit(false);lock.execute("SELECT pg_advisory_xact_lock("+AlarmHistoryClearStore.HISTORY_LOCK+")");
   var mailSettings=new io.openems.edge.bms.service.email.contracts.EmailAlertService.Settings(false,"",25,"NONE","",false,"test@example.invalid","Fixture",List.of(),List.of(),false,60);
   var mail=mailExecutor.submit(()->{new io.openems.edge.bms.service.email.implement.persistence.AlarmEmailStore(db).enqueue(mailSettings,start);return true;});
   boolean waiting=false;
   for(int poll=0;poll<100&&!waiting;poll++) {
    try(var c=source.getConnection();var q=c.createStatement();var r=q.executeQuery("SELECT EXISTS(SELECT 1 FROM pg_locks WHERE locktype='advisory' AND NOT granted AND mode='ShareLock')")){r.next();waiting=r.getBoolean(1);}
    if(!waiting)Thread.sleep(10);
   }
   assertTrue("Email enqueue waits on purge guard before touching transitions",waiting);assertFalse(mail.isDone());
   try(var c=source.getConnection();var q=c.createStatement();var r=q.executeQuery("SELECT id FROM bms.alarm_transition ORDER BY id LIMIT 1 FOR UPDATE NOWAIT")){assertTrue(r.next());}
   held.commit();assertTrue(mail.get(5,java.util.concurrent.TimeUnit.SECONDS));
  } finally {mailExecutor.shutdownNow();}
  // Queue the actual processor before the exclusive purge, avoiding advisory-lock writer starvation.
  for(int sample=6;sample<=7;sample++)store.process(failed(sample),policy,start.plusSeconds(sample));
  var executor=java.util.concurrent.Executors.newFixedThreadPool(2);
  try(var held=source.getConnection();var lock=held.createStatement()) {
   held.setAutoCommit(false);lock.execute("SELECT pg_advisory_xact_lock_shared("+AlarmHistoryClearStore.HISTORY_LOCK+")");
   lock.execute("SELECT r.string_id FROM bms.string_runtime r JOIN bms.battery_string s ON s.id=r.string_id WHERE s.string_key='str1' FOR UPDATE OF r");
   var processing=executor.submit(()->store.process(failed(8),policy,start.plusSeconds(8)));
   boolean processingHasShared=false;
   for(int poll=0;poll<100&&!processingHasShared;poll++) {
    try(var c=source.getConnection();var q=c.createStatement();var r=q.executeQuery("SELECT count(*)>=2 FROM pg_locks WHERE locktype='advisory' AND mode='ShareLock' AND granted")){r.next();processingHasShared=r.getBoolean(1);}
    if(!processingHasShared)Thread.sleep(10);
   }
   assertTrue("Processing took shared lock before purge",processingHasShared);
   var future=executor.submit(()->clear.clear(actor));boolean waiting=false;
   for(int poll=0;poll<100&&!waiting;poll++) {
    try(var c=source.getConnection();var q=c.createStatement();var r=q.executeQuery("SELECT EXISTS(SELECT 1 FROM pg_locks WHERE locktype='advisory' AND NOT granted)")){r.next();waiting=r.getBoolean(1);}
    if(!waiting)Thread.sleep(10);
   }
   assertTrue("Purge waits for processing transaction",waiting);assertFalse(future.isDone());held.commit();
   assertEquals(MonitoringAlarmStore.ProcessResult.PROCESSED,processing.get(5,java.util.concurrent.TimeUnit.SECONDS));
   assertEquals(1,future.get(5,java.util.concurrent.TimeUnit.SECONDS).deletedCount());
  } finally {executor.shutdownNow();}
  for(int sample=2;sample<=4;sample++)store.process(otherString(failed(sample)),policy,start.plusSeconds(sample));
  assertEquals(1,store.listR3(null,true,0,100,new AlarmFilter(null,"CLEARED",null,null,null)).alarms().size());
  var markers=countMarkers(source);var beforeRollback=count(source,"bms.alarm_occurrence");var transitionsBeforeRollback=count(source,"bms.alarm_transition");var stateBeforeRollback=stateDigest(source);
  try(var c=source.getConnection();var q=c.createStatement()) {
   q.execute("CREATE FUNCTION bms.reject_clear_test() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.command_code='ALARM_HISTORY_PURGED' THEN RAISE EXCEPTION 'Simulated purge failure'; END IF; RETURN NEW; END $$");
   q.execute("CREATE TRIGGER reject_clear_test BEFORE INSERT ON bms.audit_action FOR EACH ROW EXECUTE FUNCTION bms.reject_clear_test()");
  }
  try {assertThrows(SQLException.class,()->clear.clear(actor));} finally {
   try(var c=source.getConnection();var q=c.createStatement()){q.execute("DROP TRIGGER reject_clear_test ON bms.audit_action; DROP FUNCTION bms.reject_clear_test()");}
  }
  assertEquals(markers,countMarkers(source));assertEquals(1,store.listR3(null,true,0,100,new AlarmFilter(null,"CLEARED",null,null,null)).alarms().size());
  assertEquals(beforeRollback,count(source,"bms.alarm_occurrence"));assertEquals(transitionsBeforeRollback,count(source,"bms.alarm_transition"));assertEquals(stateBeforeRollback,stateDigest(source));
  assertEquals(1,count(source,"bms.measurement_reason"));assertEquals(1,count(source,"bms.email_delivery"));

 }
 private static long count(PGSimpleDataSource source,String table)throws SQLException {try(var c=source.getConnection();var q=c.createStatement();var r=q.executeQuery("SELECT count(*) FROM "+table)){r.next();return r.getLong(1);}}
 private static long countMarkers(PGSimpleDataSource source)throws SQLException {try(var c=source.getConnection();var q=c.createStatement();var r=q.executeQuery("SELECT count(*) FROM bms.audit_action WHERE command_code='ALARM_HISTORY_PURGED'")){r.next();return r.getLong(1);}}
 private static String stateDigest(PGSimpleDataSource source)throws SQLException {try(var c=source.getConnection();var q=c.createStatement();var r=q.executeQuery("SELECT md5(string_agg((to_jsonb(t)-'occurrence_id')::text,'' ORDER BY string_id,alarm_type,subject_key)) FROM bms.alarm_condition t")){r.next();return r.getString(1);}}
 private static BmsMonitoringSnapshot otherString(BmsMonitoringSnapshot f) {return new BmsMonitoringSnapshot("str2",f.snapshotGeneration(),f.snapshotSequence(),f.capturedAt(),f.currentMeasuredAt(),f.currentQuality(),f.stale(),f.reference(),f.string(),f.cells(),f.thresholds(),f.activeCalibration(),f.operatingMode(),f.currentDirectionMapping(),f.activeAlarms(),f.alarmMask(),f.alarmDetails(),f.qualityWarning());}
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
