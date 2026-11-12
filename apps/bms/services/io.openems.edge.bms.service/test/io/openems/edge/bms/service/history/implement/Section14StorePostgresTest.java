package io.openems.edge.bms.service.history.implement;

import static org.junit.Assert.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import org.junit.*;
import org.postgresql.ds.PGSimpleDataSource;
import io.openems.edge.bms.service.persistence.implement.*;
import io.openems.edge.bms.service.history.implement.persistence.OperatingHistoryRetentionStore;
import io.openems.edge.bms.service.history.implement.persistence.Section14Store;
import io.openems.edge.bms.service.history.contracts.Section14HistoryService.Filter;
import io.openems.edge.bms.service.history.model.Section14Selection.*;
import io.openems.edge.bms.service.monitoring.model.*;
import io.openems.edge.bms.service.calculation.model.BmsCalculationSnapshot.CurrentQuality;
import io.openems.edge.bms.service.measurement.implement.persistence.*;
import io.openems.edge.bms.service.alarms.implement.AlarmPolicyServiceImpl;
import io.openems.edge.bms.service.monitoring.model.AlarmPolicy;
import io.openems.edge.bms.service.email.implement.persistence.AlarmEmailStore;
import io.openems.edge.bms.service.email.contracts.EmailAlertService;

/** Refuses any destructive fixture unless PostgreSQL confirms bms_test_* database. */
public class Section14StorePostgresTest {
    private PGSimpleDataSource source;private boolean safe;private BmsDatabase database;private UUID stringId,generation;
    private static final Instant AT=Instant.parse("2026-10-29T01:00:00Z");
    @Before public void setUp()throws Exception{
        var url=System.getenv("BMS_TEST_POSTGRES_URL");Assume.assumeTrue(url!=null&&!url.isBlank());
        source=new PGSimpleDataSource();source.setUrl(url);source.setUser(System.getenv("BMS_TEST_POSTGRES_USER"));source.setPassword(System.getenv("BMS_TEST_POSTGRES_PASSWORD"));
        try(var c=source.getConnection();var s=c.createStatement();var r=s.executeQuery("SELECT current_database()")){r.next();if(!r.getString(1).startsWith("bms_test_"))throw new IllegalStateException("Disposable database required");safe=true;}
        database=new BmsDatabase(){public Connection getConnection()throws SQLException{return source.getConnection();}public boolean isAvailable(){return true;}};
        stringId=UUID.randomUUID();generation=UUID.randomUUID();
        try(var c=source.getConnection();var s=c.createStatement()){
            c.setAutoCommit(false);s.execute("DROP SCHEMA IF EXISTS bms CASCADE");s.execute("CREATE SCHEMA bms");
            s.execute("CREATE TABLE bms.bms_string(id UUID PRIMARY KEY,string_key TEXT UNIQUE,cell_count INTEGER,capacity_ah NUMERIC,float_voltage NUMERIC)");
            s.execute("CREATE TABLE bms.calibration_event(id BIGINT PRIMARY KEY,string_id UUID)");
            s.execute("CREATE TABLE bms.calibration_stage(id BIGINT PRIMARY KEY,calibration_event_id BIGINT)");
            s.execute("CREATE TABLE bms.calibration_stage_attempt(calibration_stage_id BIGINT,attempt_number INTEGER,PRIMARY KEY(calibration_stage_id,attempt_number))");
            s.execute("CREATE TABLE bms.calibration_process(id BIGINT PRIMARY KEY,calibration_event_id BIGINT)");
            s.execute("CREATE TABLE bms.calibration_process_attempt(calibration_process_id BIGINT,attempt_number INTEGER,PRIMARY KEY(calibration_process_id,attempt_number))");
            s.execute("CREATE TABLE bms.monitoring_alarm_occurrence(id BIGINT PRIMARY KEY,string_id UUID,alarm_type TEXT,cell_index INTEGER,trigger_observed_value DOUBLE PRECISION,trigger_threshold_value DOUBLE PRECISION,trigger_reason TEXT,cleared_at TIMESTAMPTZ,raised_at TIMESTAMPTZ)");
            s.execute("CREATE TABLE bms.monitoring_alarm_transition(id BIGINT PRIMARY KEY,occurrence_id BIGINT,transition_type TEXT,observed_value DOUBLE PRECISION,threshold_value DOUBLE PRECISION,reason TEXT)");
            MeasurementSchemaMigration.migrate(c);MonitoringTypedSchemaMigration.migrate(c);MonitoringTypedSchemaMigration.installAttemptOwnership(c);
            s.execute("CREATE TABLE bms.calibration_sample(id BIGSERIAL PRIMARY KEY,measurement_sample_id BIGINT REFERENCES bms.measurement_sample(id))");
            MeasurementSchemaMigration.installOwnershipGuard(c);
            try(var insert=c.prepareStatement("INSERT INTO bms.bms_string VALUES(?,'str1',1,150,2.3)")){insert.setObject(1,stringId);insert.executeUpdate();}c.commit();
        }
    }
    @After public void cleanup()throws Exception{if(safe)try(var c=source.getConnection();var s=c.createStatement()){s.execute("DROP SCHEMA IF EXISTS bms CASCADE");}}
    @Test public void selectedReasonsAndWatermarkCommitWithoutRawOrCatchupRows()throws Exception{
        var store=new Section14Store(database);store.persist(frame(1,AT,1.),.2,60,AT);store.persist(frame(1,AT,1.),.2,60,AT);
        store.persist(frame(2,AT.plusSeconds(10),1.),.2,60,AT.plusSeconds(10));
        var first=store.list(filter(null,null,500,null));assertEquals(1,first.records().size());assertTrue(first.records().get(0).reasons().size()>1);
        assertEquals("CURRENT_INFERRED",first.records().get(0).eligibilitySource());
        store.persist(frame(3,AT.plusSeconds(300),1.),.2,60,AT.plusSeconds(300));
        assertEquals(1,store.list(filter(null,null,500,null)).records().size());
        store.persist(frame(4,AT.plusSeconds(1800),1.),.2,60,AT.plusSeconds(1800));
        var page=store.list(filter(null,null,1,null));assertEquals(1,page.records().size());assertNotNull(page.nextCursor());
        assertEquals(1,store.list(filter(null,null,1,page.nextCursor())).records().size());
        assertEquals(2,store.list(filter("PERIODIC_30M",null,500,null)).records().size());
        var detail=store.get(first.records().get(0).id());assertTrue(detail.cells().isEmpty());assertNull(detail.record().measurements().batterySohAveragePct());
    }
    @Test
    public void retentionDeletesOnlyExpiredPeriodicRecordsAndPreservesCalibrationEvidence() throws Exception {
        var store = new Section14Store(database);
        store.persist(frame(1, AT, 0.0), .2, 60, AT);
        var mixedAt = AT.plusSeconds(1800);
        store.persist(frame(2, mixedAt, 16.0), .2, 60, mixedAt);
        var sharedAt = AT.plusSeconds(3600);
        store.persist(frame(3, sharedAt, 0.0), .2, 60, sharedAt);
        var retention = new OperatingHistoryRetentionStore(database);
        var cutoff = mixedAt.plusSeconds(1);
        assertEquals(1, retention.countExpired(cutoff));
        assertEquals(1, retention.deleteExpired(cutoff));
        var remaining = store.list(filter(null, null, 500, null)).records();
        assertEquals(2, remaining.size());
        assertTrue(remaining.stream().anyMatch(row -> row.measuredAt().equals(mixedAt) && row.reasons().size() > 1));
        long sharedId = remaining.stream().filter(row -> row.measuredAt().equals(sharedAt)).findFirst().orElseThrow().id();
        try (var connection = source.getConnection(); var insert = connection.prepareStatement(
                "INSERT INTO bms.calibration_sample(measurement_sample_id) VALUES (?)")) {
            insert.setLong(1, sharedId);
            insert.executeUpdate();
        }
        assertEquals(0, retention.deleteExpired(sharedAt.plusSeconds(1)));
        assertNotNull(store.get(sharedId));
    }

    @Test public void emptyRecordOrRemovingLastReasonRollsBackAtCommit()throws Exception{
        var store=new Section14Store(database);store.persist(frame(1,AT,1.),.2,60,AT);long id=store.list(filter(null,null,500,null)).records().get(0).id();
        try(var c=source.getConnection();var s=c.createStatement()){c.setAutoCommit(false);s.execute("DELETE FROM bms.section14_record_reason WHERE record_id="+id);assertThrows(SQLException.class,c::commit);c.rollback();}
        assertFalse(store.get(id).record().reasons().isEmpty());
    }
    @Test public void policySaveVersionAndDefaultReadbackAreAuthoritative()throws Exception{
        var service=new AlarmPolicyServiceImpl();var field=AlarmPolicyServiceImpl.class.getDeclaredField("database");field.setAccessible(true);field.set(service,database);
        assertEquals(0,service.get("str1").version());
        var value=service.save("str1",0,AlarmPolicy.Mode.CUSTOM,new AlarmPolicy.Thresholds(.12,.08,195,245,1.3,5,7,3,.2,75,41,3),"operator");
        assertEquals(1,value.version());assertEquals(.08,service.cached("str1").policy().highCellDeviationFraction(),0);
        assertThrows(IllegalArgumentException.class,()->service.save("str1",0,AlarmPolicy.Mode.DEFAULT,AlarmPolicy.Thresholds.defaults(),"operator"));
        assertEquals(.1,service.save("str1",1,AlarmPolicy.Mode.DEFAULT,AlarmPolicy.Thresholds.defaults(),"operator").policy().highCellDeviationFraction(),0);
    }
    @Test public void emailQueuesEachCommittedTransitionOnceAndRetriesDurably()throws Exception{
        var settings=new EmailAlertService.Settings(true,"mail.example.com",25,"plain","",false,"bms@example.com","BMS",List.of("one@example.com","two@example.com"),List.of("LOW_SOC"),true,60);
        var store=new AlarmEmailStore(database);store.enqueue(settings,AT);
        try(var c=source.getConnection();var s=c.prepareStatement("INSERT INTO bms.monitoring_alarm_occurrence(id,string_id,alarm_type,cell_index,trigger_observed_value,trigger_threshold_value,trigger_reason,cleared_at,raised_at) VALUES(1,?,'LOW_SOC',NULL,60,70,'low',NULL,?)")){s.setObject(1,stringId);s.setTimestamp(2,Timestamp.from(AT));s.executeUpdate();}
        try(var c=source.getConnection();var s=c.createStatement()){s.execute("INSERT INTO bms.monitoring_alarm_transition(id,occurrence_id,transition_type) VALUES(1,1,'RAISED')");}
        store.enqueue(settings,AT);store.enqueue(settings,AT);assertEquals(2,store.statuses().size());
        var first=store.claim(AT);assertNotNull(first);store.complete(first,false,AT);
        var second=store.claim(AT);assertNotNull(second);assertNotEquals(first.id(),second.id());store.complete(second,true,AT);
        var retry=store.claim(AT.plusSeconds(120));assertEquals(first.id(),retry.id());assertEquals(2,retry.attempts());
    }
    @Test public void emailDoesNotSkipLowerSequenceTransitionWhichCommitsLater()throws Exception {
        var settings=new EmailAlertService.Settings(true,"mail.example.com",25,"plain","",false,"bms@example.com","BMS",List.of("one@example.com"),List.of("LOW_SOC"),true,60);
        var store=new AlarmEmailStore(database);store.enqueue(settings,AT);
        try(var c=source.getConnection();var q=c.prepareStatement("INSERT INTO bms.monitoring_alarm_occurrence(id,string_id,alarm_type,trigger_observed_value,trigger_threshold_value,trigger_reason,raised_at) VALUES(1,?,'LOW_SOC',60,70,'low',?)")){q.setObject(1,stringId);q.setTimestamp(2,Timestamp.from(AT));q.executeUpdate();}
        try(var pending=source.getConnection()) {
            pending.setAutoCommit(false);
            try(var q=pending.createStatement()){q.execute("INSERT INTO bms.monitoring_alarm_transition(id,occurrence_id,transition_type) VALUES(1,1,'RAISED')");}
            try(var c=source.getConnection();var q=c.createStatement()){q.execute("INSERT INTO bms.monitoring_alarm_transition(id,occurrence_id,transition_type) VALUES(2,1,'CLEARED')");}
            store.enqueue(settings,AT);assertEquals(1,store.statuses().size());
            pending.commit();store.enqueue(settings,AT);assertEquals(2,store.statuses().size());
        }
    }
    @Test public void concurrentPolicySavesCannotBothWinTheSameExpectedVersion()throws Exception {
        var successes=new java.util.concurrent.atomic.AtomicInteger();var conflicts=new java.util.concurrent.atomic.AtomicInteger();
        var start=new java.util.concurrent.CountDownLatch(1);var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var tasks=new ArrayList<java.util.concurrent.Future<?>>();
            for(int index=0;index<2;index++)tasks.add(pool.submit(()->{
                try {var service=new AlarmPolicyServiceImpl();var field=AlarmPolicyServiceImpl.class.getDeclaredField("database");field.setAccessible(true);field.set(service,database);
                    start.await();service.save("str1",0,AlarmPolicy.Mode.CUSTOM,AlarmPolicy.Thresholds.defaults(),"operator");successes.incrementAndGet();
                }catch(IllegalArgumentException conflict){if(!conflict.getMessage().contains("VERSION_CONFLICT"))throw conflict;conflicts.incrementAndGet();}
                catch(Exception error){throw new IllegalStateException(error);}
            }));
            start.countDown();for(var task:tasks)task.get(10,java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(1,successes.get());assertEquals(1,conflicts.get());
        }finally{pool.shutdownNow();}
    }

    @Test public void initialDischargeAttemptZeroKeepsEveryActualTenAhMilestoneOnOneSample()throws Exception {
        long sampleId;
        try(var connection=source.getConnection()) {
            connection.setAutoCommit(false);
            try(var insert=connection.createStatement()){insert.execute("INSERT INTO bms.calibration_process VALUES(7,9)");insert.execute("INSERT INTO bms.calibration_process_attempt VALUES(7,0)");
                try(var event=connection.prepareStatement("INSERT INTO bms.calibration_event VALUES(9,?)")){event.setObject(1,stringId);event.executeUpdate();}}
            var reason=new Reason(Code.DISCHARGE_10AH,1,null,null,null,null,10D);
            var sample=Section14Store.project(stringId,frame(1,AT,21D),1,List.of(reason),true,true,60,AT);
            sampleId=MeasurementSampleStore.findOrInsert(connection,sample);
            Section14Store.recordDischarge(connection,sampleId,7,0,10D,false,AT);
            Section14Store.recordDischarge(connection,sampleId,7,0,10D,false,AT);
            Section14Store.recordDischarge(connection,sampleId,7,0,20D,false,AT);
            connection.commit();
        }
        var detail=new Section14Store(database).get(sampleId);
        assertEquals(1,detail.cells().size());assertEquals(2,detail.record().reasons().size());
        assertEquals(List.of(10D,20D),detail.record().reasons().stream().map(Reason::milestoneAh).toList());
        try(var connection=source.getConnection();var query=connection.createStatement();var row=query.executeQuery("SELECT count(*),min(attempt_number),max(attempt_number) FROM bms.section14_record_reason")){
            row.next();assertEquals(2,row.getInt(1));assertEquals(0,row.getInt(2));assertEquals(0,row.getInt(3));
        }
    }

    @Test public void reminderRequiresSuccessfulRaiseAndCannotBeClaimedAfterOccurrenceClears()throws Exception {
        var settings=new EmailAlertService.Settings(true,"mail.example.com",25,"plain","",false,"bms@example.com","BMS",List.of("one@example.com"),List.of("LOW_SOC"),true,60);
        var store=new AlarmEmailStore(database);store.enqueue(settings,AT);
        try(var connection=source.getConnection();var query=connection.prepareStatement("INSERT INTO bms.monitoring_alarm_occurrence(id,string_id,alarm_type,trigger_observed_value,trigger_threshold_value,trigger_reason,raised_at) VALUES(1,?,'LOW_SOC',60,70,'low',?)")){
            query.setObject(1,stringId);query.setTimestamp(2,Timestamp.from(AT));query.executeUpdate();}
        try(var connection=source.getConnection();var query=connection.createStatement()){query.execute("INSERT INTO bms.monitoring_alarm_transition(id,occurrence_id,transition_type) VALUES(1,1,'RAISED')");}
        var firstAttempt = AT.plusSeconds(3600);
        store.enqueue(settings, firstAttempt);
        assertEquals(1, store.statuses().size());
        var raised = store.claim(firstAttempt);
        assertEquals("RAISED", raised.kind());
        store.complete(raised, false, firstAttempt);
        var retry = store.statuses().getFirst();
        assertEquals("RETRY", retry.lastDeliveryStatus());
        assertEquals("one@example.com", retry.recipient());
        assertEquals("LOW_SOC", retry.alarmType());
        assertEquals("1", retry.occurrenceId());
        assertEquals("SMTP_DELIVERY_FAILED", retry.errorCode());
        assertEquals(1, retry.attempts());
        var retryAt = firstAttempt.plusSeconds(60);
        assertEquals(Long.valueOf(retryAt.toEpochMilli()), retry.nextAttemptAt());
        assertNull(store.claim(retryAt.minusSeconds(1)));
        store.complete(store.claim(retryAt), true, retryAt);
        var reminderAt = firstAttempt.plusSeconds(3600);
        store.enqueue(settings, reminderAt);
        store.enqueue(settings, reminderAt);
        assertEquals(2, store.statuses().size());
        var reminder = store.statuses().getFirst();
        assertEquals("REMINDER", reminder.kind());
        assertEquals(Long.valueOf(reminderAt.toEpochMilli()), reminder.reminderDueAt());
        try(var connection=source.getConnection();var query=connection.prepareStatement("UPDATE bms.monitoring_alarm_occurrence SET cleared_at=? WHERE id=1")){
            query.setTimestamp(1,Timestamp.from(reminderAt.plusSeconds(1)));query.executeUpdate();}
        assertNull(store.claim(reminderAt.plusSeconds(2)));
        assertTrue(store.statuses().stream().anyMatch(status->"CANCELLED".equals(status.lastDeliveryStatus())));
    }

    @Test public void initialEmailCutoverDoesNotDiscardAStillUncommittedLowerTransitionId()throws Exception {
        var settings=new EmailAlertService.Settings(true,"mail.example.com",25,"plain","",false,"bms@example.com","BMS",List.of("one@example.com"),List.of("LOW_SOC"),true,60);
        try(var connection=source.getConnection();var query=connection.prepareStatement("INSERT INTO bms.monitoring_alarm_occurrence(id,string_id,alarm_type,trigger_observed_value,trigger_threshold_value,trigger_reason,raised_at) VALUES(1,?,'LOW_SOC',60,70,'low',?)")){
            query.setObject(1,stringId);query.setTimestamp(2,Timestamp.from(AT));query.executeUpdate();}
        var store=new AlarmEmailStore(database);
        try(var pending=source.getConnection()){
            pending.setAutoCommit(false);try(var query=pending.createStatement()){query.execute("INSERT INTO bms.monitoring_alarm_transition(id,occurrence_id,transition_type) VALUES(1,1,'RAISED')");}
            try(var connection=source.getConnection();var query=connection.createStatement()){query.execute("INSERT INTO bms.monitoring_alarm_transition(id,occurrence_id,transition_type) VALUES(2,1,'CLEARED')");}
            try(var connection=source.getConnection()){
                connection.setAutoCommit(false);try(var reset=connection.createStatement()){reset.execute("DELETE FROM bms.alarm_email_cursor");}
                MonitoringTypedSchemaMigration.initializeEmailCutover(connection);connection.commit();
            }
            store.enqueue(settings,AT);assertTrue(store.statuses().isEmpty());
            pending.commit();store.enqueue(settings,AT);
        }
        assertEquals(1,store.statuses().size());assertEquals("RAISED",store.claim(AT).kind());
    }

    @Test public void firstAlarmAfterMigrationIsNotLostBeforeTheFirstEmailTimerPoll()throws Exception {
        var settings=new EmailAlertService.Settings(true,"mail.example.com",25,"plain","",false,"bms@example.com","BMS",List.of("one@example.com"),List.of("LOW_SOC"),true,60);
        try(var connection=source.getConnection();var occurrence=connection.prepareStatement("INSERT INTO bms.monitoring_alarm_occurrence(id,string_id,alarm_type,raised_at) VALUES(1,?,'LOW_SOC',?)")){
            occurrence.setObject(1,stringId);occurrence.setTimestamp(2,Timestamp.from(AT));occurrence.executeUpdate();
            try(var transition=connection.createStatement()){transition.execute("INSERT INTO bms.monitoring_alarm_transition(id,occurrence_id,transition_type) VALUES(1,1,'RAISED')");}
        }
        var store=new AlarmEmailStore(database);store.enqueue(settings,AT.plusSeconds(15));
        assertEquals(1,store.statuses().size());assertEquals("RAISED",store.claim(AT.plusSeconds(15)).kind());
    }
    @Test public void recoveryEmailUsesClearTransitionFactsAndPreservesUnknownObservedValue()throws Exception {
        var settings=new EmailAlertService.Settings(true,"mail.example.com",25,"plain","",false,"bms@example.com","BMS",List.of("one@example.com"),List.of("LOW_SOC"),true,60);
        try(var connection=source.getConnection();var occurrence=connection.prepareStatement("INSERT INTO bms.monitoring_alarm_occurrence(id,string_id,alarm_type,trigger_observed_value,trigger_threshold_value,trigger_reason,trigger_unit,raised_at,cleared_at) VALUES(1,?,'LOW_SOC',60,70,'below threshold','%',?,?)")){
            occurrence.setObject(1,stringId);occurrence.setTimestamp(2,Timestamp.from(AT));occurrence.setTimestamp(3,Timestamp.from(AT.plusSeconds(30)));occurrence.executeUpdate();
            try(var transition=connection.createStatement()){transition.execute("INSERT INTO bms.monitoring_alarm_transition(id,occurrence_id,transition_type,observed_value,threshold_value,reason,unit) VALUES(1,1,'CLEARED',NULL,72,'condition recovered','%')");}
        }
        var store=new AlarmEmailStore(database);store.enqueue(settings,AT.plusSeconds(30));var recovery=store.claim(AT.plusSeconds(30));
        assertEquals("CLEARED",recovery.kind());assertNull(recovery.observedValue());assertEquals(72D,recovery.thresholdValue(),0D);
        assertEquals("condition recovered",recovery.reason());assertEquals("%",recovery.unit());
    }
    @Test public void stageOnlyDischargeUsesRealStageAttemptAndSupportsEventFilter()throws Exception {
        long id;
        try(var connection=source.getConnection()){
            connection.setAutoCommit(false);MeasurementSampleStore.lockString(connection,stringId);
            try(var event=connection.prepareStatement("INSERT INTO bms.calibration_event VALUES(9,?)")){event.setObject(1,stringId);event.executeUpdate();}
            try(var stage=connection.createStatement()){stage.execute("INSERT INTO bms.calibration_stage VALUES(8,9)");stage.execute("INSERT INTO bms.calibration_stage_attempt VALUES(8,0)");}
            var reason=new Reason(Code.DISCHARGE_10AH,1,null,null,null,null,10D);
            id=MeasurementSampleStore.findOrInsert(connection,Section14Store.project(stringId,frame(1,AT,21D),1,List.of(reason),true,true,60,AT));
            Section14Store.recordStageDischarge(connection,id,9,8,0,10D,false,AT);
            Section14Store.recordStageDischarge(connection,id,9,8,0,20D,false,AT);
            Section14Store.recordStageDischarge(connection,id,9,8,0,0D,true,AT);connection.commit();
        }
        var store=new Section14Store(database);assertEquals(3,store.get(id).record().reasons().size());
        assertEquals(1,store.list(new Filter("str1",null,null,null,null,9L,500,null)).records().size());
        assertTrue(store.list(new Filter("str1",null,null,null,null,10L,500,null)).records().isEmpty());
    }

    @Test public void reminderClearedBetweenCancellationAndClaimSelectIsNeverReturned()throws Exception {
        try(var connection=source.getConnection();var occurrence=connection.prepareStatement("INSERT INTO bms.monitoring_alarm_occurrence(id,string_id,alarm_type,raised_at) VALUES(1,?,'LOW_SOC',?)")){
            occurrence.setObject(1,stringId);occurrence.setTimestamp(2,Timestamp.from(AT));occurrence.executeUpdate();
            try(var delivery=connection.prepareStatement("INSERT INTO bms.alarm_email_delivery(occurrence_id,recipient,kind,reminder_due_at,status,attempt_count,next_attempt_at) VALUES(1,'one@example.com','REMINDER',?,'PENDING',0,?)")){
                delivery.setTimestamp(1,Timestamp.from(AT));delivery.setTimestamp(2,Timestamp.from(AT));delivery.executeUpdate();}
        }
        var interleaved=new java.util.concurrent.atomic.AtomicBoolean();
        BmsDatabase racing=new BmsDatabase(){
            public boolean isAvailable(){return true;}
            public Connection getConnection()throws SQLException{
                var delegate=source.getConnection();
                return (Connection)java.lang.reflect.Proxy.newProxyInstance(Connection.class.getClassLoader(),new Class<?>[]{Connection.class},(proxy,method,args)->{
                    if(method.getName().equals("prepareStatement")&&args[0] instanceof String sql&&sql.contains("SELECT d.id")&&interleaved.compareAndSet(false,true)){
                        try(var connection=source.getConnection();var clear=connection.prepareStatement("UPDATE bms.monitoring_alarm_occurrence SET cleared_at=? WHERE id=1")){
                            clear.setTimestamp(1,Timestamp.from(AT));clear.executeUpdate();}
                    }
                    try{return method.invoke(delegate,args);}catch(java.lang.reflect.InvocationTargetException error){throw error.getCause();}
                });
            }
        };
        assertNull(new AlarmEmailStore(racing).claim(AT));assertTrue(interleaved.get());
    }

    private Filter filter(String reason,String quality,int limit,String cursor){return new Filter("str1",null,null,reason,quality,null,limit,cursor);}
    private BmsMonitoringSnapshot frame(long sequence,Instant at,double current){return new BmsMonitoringSnapshot("str1",generation,sequence,at,at.toEpochMilli(),CurrentQuality.FRESH,false,null,
        new BmsMonitoringSnapshot.StringMeasurements(2.3,1.15,current,2.3*current,null,2.3,2.3,2.3,1000,1000.,25.,25.,25.,70.,20.,60.,60.),
        Map.of(1,new BmsMonitoringSnapshot.CellMeasurements(1,2.3,1000.,25.,70.,60.,null)),null,ActiveCalibrationContext.none(),BmsMonitoringSnapshot.ModeEvidence.unknown(generation,sequence,at,"test"),BmsCurrentDirectionMapping.POSITIVE,Set.of(),0,List.of(),null);}
}
