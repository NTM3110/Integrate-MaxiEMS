package io.openems.edge.bms.service.persistence.implement;

import static org.junit.Assert.*;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.openems.edge.bms.service.calibration.implement.CalibrationTestFixtures;
import io.openems.edge.bms.service.calibration.implement.persistence.CalibrationConfigurationRepository;
import io.openems.edge.bms.service.calibration.implement.persistence.CalibrationRuntimeRepository;
import io.openems.edge.bms.service.calibration.implement.persistence.CalibrationStageSettingsRepository;
import io.openems.edge.bms.service.calculation.implement.checkpoint.AsyncSocEstimatorCheckpointStore;
import io.openems.edge.bms.service.calculation.implement.checkpoint.persistence.SocEstimatorCheckpointRepository;
import io.openems.edge.bms.service.calculation.model.SocEstimatorCheckpoint;
import io.openems.edge.bms.service.calculation.model.SocEstimatorCheckpoint.BaselineSelection;
import io.openems.edge.bms.service.discharge.model.DischargeCurrentDirection;

/** Full feature cutover fixture. Refuses destructive setup outside an actual bms_test_* database. */
public class TypedCalibrationSchemaPostgresTest {
	private PGSimpleDataSource dataSource;
	private boolean disposableValidated;
	private UUID actorId;
	private UUID stringId;
	private long eventId;
	private long stageId;
	private long processId;

	@Before public void setUp() throws Exception {
		var url=System.getenv("BMS_TEST_POSTGRES_URL");Assume.assumeTrue(url!=null&&!url.isBlank());
		this.dataSource=new PGSimpleDataSource();this.dataSource.setUrl(url);
		this.dataSource.setUser(System.getenv("BMS_TEST_POSTGRES_USER"));this.dataSource.setPassword(System.getenv("BMS_TEST_POSTGRES_PASSWORD"));
		try(var c=this.dataSource.getConnection();var sql=c.createStatement();var row=sql.executeQuery("SELECT current_database()")) {
			row.next();if(!row.getString(1).startsWith("bms_test_"))throw new IllegalStateException("Disposable bms_test_* database required");this.disposableValidated=true;
		}
		try(var c=this.dataSource.getConnection();var sql=c.createStatement()){sql.execute("DROP SCHEMA IF EXISTS bms CASCADE");}
		BmsSchema.migrate(this.dataSource);FeatureSchemaMigration.migrate(this.database());
		this.actorId=UUID.randomUUID();this.stringId=UUID.randomUUID();
	}
	@After public void tearDown() throws Exception {
		if(this.disposableValidated)try(var c=this.dataSource.getConnection();var sql=c.createStatement()){sql.execute("DROP SCHEMA IF EXISTS bms CASCADE");}
	}

	@Test public void fullFreshMigrationIsIdempotentAndStoresNoDocuments() throws Exception {
		FeatureSchemaMigration.migrate(this.database());
		try(var c=this.dataSource.getConnection()) {
			SchemaContractGuard.assertTypedStorage(c);
			try(var q=c.createStatement();var row=q.executeQuery("SELECT (SELECT count(*) FROM information_schema.tables WHERE table_schema='bms' AND table_type='BASE TABLE'),(SELECT count(*) FROM pg_constraint c JOIN pg_namespace n ON n.oid=c.connamespace WHERE n.nspname='bms' AND c.contype='f'),(SELECT count(*) FROM information_schema.views WHERE table_schema='bms')")) {row.next();System.out.println("Schema14 catalog tables="+row.getInt(1)+" FKs="+row.getInt(2)+" views="+row.getInt(3));}
			for(var retired:List.of("monitoring_raw","monitoring_5m","monitoring_10m","monitoring_hourly","calibration_process_runtime","calibration_curve_version","site_setting","calibration_charge_checkpoint","calibration_float_checkpoint","calibration_cooldown_checkpoint","calibration_inspection_checkpoint","calibration_voc_checkpoint","calibration_runtime_targets","calibration_runtime_endpoint")) {
				try(var q=c.prepareStatement("SELECT to_regclass(?)")){q.setString(1,"bms."+retired);try(var row=q.executeQuery()){row.next();assertNull(retired,row.getString(1));}}
			}
		}
	}

	@Test public void newerSchemaIsRejectedAfterTheMigrationLockIsAcquired() throws Exception {
		var entered=new CountDownLatch(1);var execute=Executors.newSingleThreadExecutor();
		try(var newer=this.connection();var lock=newer.prepareStatement("SELECT pg_advisory_xact_lock(7165463149021)")) {
			lock.execute();var pending=execute.submit(()->{entered.countDown();return assertThrows(SQLException.class,()->FeatureSchemaMigration.migrate(this.database()));});
			assertTrue(entered.await(5,TimeUnit.SECONDS));try(var sql=newer.createStatement()){sql.execute("INSERT INTO bms.schema_version(version) VALUES(15)");}newer.commit();
			assertTrue(pending.get(5,TimeUnit.SECONDS).getMessage().contains("newer"));
		} finally {execute.shutdownNow();}
	}

	@Test public void unknownJsonColumnBlocksCutoverWithoutDeletingItsData() throws Exception {
		try(var c=this.dataSource.getConnection();var sql=c.createStatement()) {
			sql.execute("CREATE TABLE bms.unclassified_legacy(id INTEGER PRIMARY KEY,payload JSONB NOT NULL)");
			sql.execute("INSERT INTO bms.unclassified_legacy VALUES(1,'{\"unknownFact\":17}')");
		}
		assertThrows(SQLException.class,()->FeatureSchemaMigration.migrate(this.database()));
		try(var c=this.dataSource.getConnection();var q=c.prepareStatement("SELECT payload->>'unknownFact' FROM bms.unclassified_legacy");var row=q.executeQuery()){assertTrue(row.next());assertEquals("17",row.getString(1));}
	}

	@Test public void jsonDomainArrayAndCompositeCannotBypassTheStorageContract() throws Exception {
		try(var c=this.dataSource.getConnection();var sql=c.createStatement()) {
			sql.execute("CREATE DOMAIN bms.legacy_payload AS JSONB");
			sql.execute("CREATE TYPE bms.legacy_composite AS (value bms.legacy_payload[])");
			sql.execute("CREATE TABLE bms.unclassified_nested(id INTEGER PRIMARY KEY,payload bms.legacy_composite)");
			sql.execute("INSERT INTO bms.unclassified_nested VALUES(1,ROW(ARRAY['{\"fact\":9}'::bms.legacy_payload])::bms.legacy_composite)");
		}
		assertThrows(SQLException.class,()->FeatureSchemaMigration.migrate(this.database()));
		try(var c=this.dataSource.getConnection();var sql=c.createStatement();var row=sql.executeQuery("SELECT count(*) FROM bms.unclassified_nested")){row.next();assertEquals(1,row.getInt(1));}
	}

	@Test public void sixTypedRuntimeKindsRoundTripAndRejectAnExtraSubtype() throws Exception {
		this.seed("INITIAL_CHARGE");
		var kinds=List.of("CHARGE","FLOAT","COOLDOWN","INSPECTION","VOC","DISCHARGE");
		try(var c=this.connection()) {
			int order=0;
			for(var kind:kinds) {
				long stage=this.stage(c,kind.equals("CHARGE")?"INITIAL_CHARGE":kind.equals("FLOAT")?"POST_RECHARGE_FLOAT":kind.equals("COOLDOWN")?"PRE_DISCHARGE_FLOAT":kind.equals("INSPECTION")?"MONTHLY_INSPECTION":kind.equals("VOC")?"BASELINE_CAPTURE":"DISCHARGE",++order);
				var checkpoint=JsonParser.parseString(switch(kind) {
				case "CHARGE" -> "{\"maxChargeCurrentA\":20,\"durationMillis\":60000}";
				case "FLOAT" -> "{\"maxFloatCurrentA\":0.1,\"sampleCount\":6,\"invalidWindow\":false,\"stableDurationMillis\":30000,\"result\":\"PASS\"}";
				case "COOLDOWN" -> "{\"ambientTemperatureC\":25,\"maxCellTemperatureC\":25.2,\"temperatureDeltaC\":0.2}";
				case "INSPECTION" -> "{\"stringVoltageV\":240,\"floatCurrentPass\":true,\"ambientTemperaturePass\":false,\"previousMonthlyFloatCurrentA\":0.05}";
				case "VOC" -> "{\"vocCurrentDeadbandA\":0.2,\"currentMagnitudeA\":0.1,\"validCellCount\":3}";
				default -> "{\"rawUsedAh\":126.7,\"lastDomainCurrentA\":20,\"temperatureSampleCount\":5,\"safetyState\":\"CLEAR\"}";
				}).getAsJsonObject();checkpoint.addProperty("snapshotGeneration",UUID.randomUUID().toString());checkpoint.addProperty("snapshotSequence",order);
				var id=CalibrationRuntimeRepository.saveRaw(c,this.eventId,stage,0,null,null,kind,UUID.randomUUID(),(long)order,1_800_000_000_000L,null,null,null,"VALID","POSITIVE","CONTINUE",checkpoint,JsonNull.INSTANCE,"[]");
				try(var q=c.prepareStatement("SELECT bms.calibration_checkpoint_json(?)")){q.setLong(1,id);try(var row=q.executeQuery()){row.next();var restored=JsonParser.parseString(row.getString(1)).getAsJsonObject();for(var entry:checkpoint.entrySet())assertEquals(kind+"."+entry.getKey(),entry.getValue(),restored.get(entry.getKey()));}}
				c.commit();
				var save=c.setSavepoint();
				String wrongColumn=kind.equals("CHARGE")?"float_sample_count":"charge_duration_millis";
				assertThrows(SQLException.class,()->{try(var q=c.prepareStatement("UPDATE bms.calibration_runtime SET "+wrongColumn+"=1 WHERE id=?")){q.setLong(1,id);q.executeUpdate();}});c.rollback(save);
			}
		}
	}

	@Test public void terminalStageAndClosedEventProtectTypedChildren() throws Exception {
		this.seed("INITIAL_CHARGE");
		try(var c=this.connection();var sql=c.createStatement()) {
			var settings=new JsonObject();settings.addProperty("attemptNumber",0);CalibrationStageSettingsRepository.merge(c,this.stageId,settings);
			sql.execute("UPDATE bms.calibration_stage SET state='COMPLETED' WHERE id="+this.stageId);c.commit();
			var save=c.setSavepoint();assertThrows(SQLException.class,()->CalibrationStageSettingsRepository.merge(c,this.stageId,settings));c.rollback(save);
			sql.execute("UPDATE bms.calibration_event SET status='ABORTED',closed_at=now() WHERE id="+this.eventId);c.commit();
			var point=c.setSavepoint();assertThrows(SQLException.class,()->{try(var q=c.prepareStatement("INSERT INTO bms.calibration_stage_observation(stage_id) VALUES(?)")){q.setLong(1,this.stageId);q.executeUpdate();}});c.rollback(point);
		}
	}

	@Test public void serviceCanDeleteUnauditedDraftWithTypedConfigurationAndLegacyStageSettings() throws Exception {
		this.seed("INITIAL_CHARGE");
		try(var c=this.connection()) {var settings=new JsonObject();settings.addProperty("attemptNumber",0);CalibrationStageSettingsRepository.merge(c,this.stageId,settings);c.commit();}
		var store=new io.openems.edge.bms.service.calibration.implement.persistence.CalibrationEventStore();set(store,"database",this.database());
		var result=store.deleteDraft(new io.openems.edge.bms.service.calibration.model.CalibrationEventModels.DeleteDraftCommand(this.eventId,0));assertEquals(this.eventId,result.calibrationEventId());
		try(var c=this.dataSource.getConnection();var q=c.prepareStatement("SELECT count(*) FROM bms.calibration_event WHERE id=?")){q.setLong(1,this.eventId);try(var row=q.executeQuery()){row.next();assertEquals(0,row.getInt(1));}}
	}

	@Test public void abortFailedCurrentStageKeepsOriginalStageAndAuditSemantics() throws Exception {
		this.assertTerminalAbort("FAILED",true);
	}

	@Test public void abortCompletedCurrentStageKeepsOriginalStageAndAuditSemantics() throws Exception {
		this.assertTerminalAbort("COMPLETED",true);
	}

	@Test public void abortSkippedLegacyCurrentStageCanCreateOnlyAcceptanceFields() throws Exception {
		this.assertTerminalAbort("SKIPPED",false);
	}

	private void assertTerminalAbort(String previousState,boolean typedProperties)throws Exception {
		this.seed("INITIAL_CHARGE");
		var abortActorId=UUID.randomUUID();
		try(var c=this.connection();var sql=c.createStatement()) {
			try(var q=c.prepareStatement("INSERT INTO bms.auth_user(id,username,display_name,password_hash,salt) VALUES(?,'typed-abort','Abort Operator',decode('00','hex'),decode('00','hex'))")){q.setObject(1,abortActorId);q.executeUpdate();}
			if(typedProperties) {
				var properties=new JsonObject();properties.addProperty("attemptNumber",0);properties.addProperty("acceptedAction","FAIL_STAGE");properties.addProperty("acceptedReason","previous action");properties.addProperty("rawUsedAh",17);
				properties.add("endpoint",JsonParser.parseString("{\"type\":\"CELL_CUTOFF\",\"rawUsedAh\":17}"));
				properties.add("acknowledgedEvidence",JsonParser.parseString("[\"PREVIOUS_ACK\"]"));
				CalibrationStageSettingsRepository.merge(c,this.stageId,properties);
			}
			try(var q=c.prepareStatement("UPDATE bms.calibration_stage SET state=?,result=?,started_at='2020-01-01T00:00:00Z',started_by=?,completed_at='2020-01-02T00:00:00Z',completed_by=?,blocker_code='SNAPSHOT_STALE' WHERE id=?")){q.setString(1,previousState);q.setString(2,previousState.equals("FAILED")?"FAIL":previousState.equals("SKIPPED")?"NOT_APPLICABLE":"PASS");q.setObject(3,this.actorId);q.setObject(4,this.actorId);q.setLong(5,this.stageId);q.executeUpdate();}
			sql.execute("UPDATE bms.calibration_event SET status='BLOCKED',current_stage_id="+this.stageId+",started_at='2020-01-01T00:00:00Z' WHERE id="+this.eventId);
			// An authorized abort must still be unable to alter historical readings,
			// process state, settings, or unrelated stage-header fields.
			sql.execute("SELECT set_config('bms.calibration.abort_event_id','"+this.eventId+"',true),set_config('bms.calibration.abort_stage_id','"+this.stageId+"',true),set_config('bms.calibration.abort_actor_id','"+abortActorId+"',true)");
			for(var statement:List.of(
					"UPDATE bms.calibration_stage SET stage_type='RECHARGE',state='FAILED',result='FAIL',completed_by='"+abortActorId+"',completed_at=now() WHERE id="+this.stageId,
					"INSERT INTO bms.calibration_stage_observation(stage_id,raw_used_ah,has_raw_used_ah) VALUES("+this.stageId+",99,true) ON CONFLICT(stage_id) DO UPDATE SET raw_used_ah=99",
					"INSERT INTO bms.calibration_stage_endpoint(stage_id,raw_used_ah) VALUES("+this.stageId+",99) ON CONFLICT(stage_id) DO UPDATE SET raw_used_ah=99",
					"UPDATE bms.calibration_process SET state='FAILED' WHERE id="+this.processId,
					"INSERT INTO bms.calibration_stage_settings(stage_id,attempt_number,has_attempt_number,accepted_action,has_accepted_action,has_accepted_reason) VALUES("+this.stageId+",9,true,'ABORT_EVENT',true,true) ON CONFLICT(stage_id) DO UPDATE SET attempt_number=9")) {
				var save=c.setSavepoint();assertThrows(statement,SQLException.class,()->sql.execute(statement));c.rollback(save);
			}
			sql.execute("SELECT set_config('bms.calibration.abort_event_id','',true),set_config('bms.calibration.abort_stage_id','',true),set_config('bms.calibration.abort_actor_id','',true)");c.commit();
		}
		var store=new io.openems.edge.bms.service.calibration.implement.persistence.CalibrationEventStore();set(store,"database",this.database());
		var service=new io.openems.edge.bms.service.calibration.implement.CalibrationEventService();set(service,"store",store);
		var before=store.get(this.eventId);var beforeStage=before.stages().get(0);
		var actor=new io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal(abortActorId,"typed-abort","Abort Operator",java.util.Set.of(io.openems.edge.bms.service.auth.model.PlatformRole.BMS_OPERATOR));
		var command=new io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ExecuteActionCommand(this.eventId,this.stageId,io.openems.edge.bms.service.calibration.model.CalibrationEventModels.ActionCode.ABORT_EVENT,0,"Stop unavailable telemetry run",List.of("ABORT_IS_FINAL"));
		var after=service.executeAction(command,actor);var stage=after.stages().get(0);
		assertEquals(io.openems.edge.bms.service.calibration.model.CalibrationEventModels.EventStatus.ABORTED,after.event().status());assertNull(after.event().currentStageId());assertNotNull(after.event().closedAt());assertEquals(1,after.event().eventVersion());
		assertEquals(io.openems.edge.bms.service.calibration.model.CalibrationEventModels.StageState.FAILED,stage.state());assertEquals("FAIL",stage.result());assertEquals(abortActorId,stage.completedBy());assertTrue(stage.completedAt().isAfter(beforeStage.completedAt()));
		assertEquals(beforeStage.startedAt(),stage.startedAt());assertEquals(beforeStage.blockerCode(),stage.blockerCode());assertEquals("ABORT_EVENT",stage.acceptedAction());assertEquals(command.reason(),stage.acceptedReason());assertEquals("Abort Operator",stage.acceptedActor());assertNotNull(stage.acceptedAt());assertEquals(command.acknowledgedEvidence(),stage.acknowledgedGaps());
		assertEquals("ABORT_EVENT",stage.properties().getAsJsonObject().get("acceptedAction").getAsString());assertEquals(command.reason(),stage.properties().getAsJsonObject().get("acceptedReason").getAsString());assertEquals(JsonParser.parseString("[\"ABORT_IS_FINAL\"]"),stage.properties().getAsJsonObject().get("acknowledgedEvidence"));
		if(typedProperties){assertEquals(beforeStage.properties().getAsJsonObject().get("endpoint"),stage.properties().getAsJsonObject().get("endpoint"));assertEquals(17,stage.properties().getAsJsonObject().get("rawUsedAh").getAsInt());}
		var transitions=store.history(this.eventId).transitions();assertEquals(1,transitions.size());var transition=transitions.get(0);assertEquals(previousState,transition.fromState());assertEquals("FAILED",transition.toState());assertEquals("ABORT_EVENT",transition.action());assertEquals(1,transition.resultingEventVersion());assertEquals(abortActorId,transition.actorId());
		try(var c=this.connection();var sql=c.createStatement()) {var save=c.setSavepoint();assertThrows(SQLException.class,()->sql.execute("UPDATE bms.calibration_stage SET result='PASS' WHERE id="+this.stageId));c.rollback(save);save=c.setSavepoint();assertThrows(SQLException.class,()->sql.execute("UPDATE bms.calibration_stage_settings SET accepted_reason='rewrite' WHERE stage_id="+this.stageId));c.rollback(save);}
	}

	@Test public void queuedCheckpointCannotSurviveSameResultRepublishOrAba() throws Exception {
		this.seed("DISCHARGE");this.createResults();
		var repository=new SocEstimatorCheckpointRepository(this.database());
		this.selectBaseline(0);var before=this.checkpoint(50);
		assertTrue(repository.save(before));
		this.selectBaseline(0);assertFalse(repository.save(before));assertTrue(repository.loadAll().isEmpty());
		var after=this.checkpoint(60);assertNotEquals(before.baseline().selectedAt(),after.baseline().selectedAt());assertTrue(repository.save(after));
		var execute=Executors.newSingleThreadExecutor();var ready=new CountDownLatch(1);var release=new CountDownLatch(1);
		try {
			var delayed=execute.submit(()->{ready.countDown();if(!release.await(5,TimeUnit.SECONDS))throw new IllegalStateException("checkpoint release timeout");return repository.save(after);});
			assertTrue(ready.await(5,TimeUnit.SECONDS));this.selectBaseline(1);this.selectBaseline(0);release.countDown();
			assertFalse(delayed.get(5,TimeUnit.SECONDS));assertTrue(repository.loadAll().isEmpty());assertTrue(repository.save(this.checkpoint(70)));
		} finally {release.countDown();execute.shutdownNow();}
	}

	@Test public void incompleteCheckpointCannotBeCommittedThroughTheRepository() throws Exception {
		this.seed("DISCHARGE");this.createResults();this.selectBaseline(0);var complete=this.checkpoint(50);
		var incomplete=new SocEstimatorCheckpoint(complete.schemaVersion(),complete.stringKey(),complete.cellCount(),complete.sourceGeneration(),complete.sourceSequence(),complete.measurementTimestamp(),complete.baseline(),Map.of(1,complete.cells().get(1)));
		var repository=new SocEstimatorCheckpointRepository(this.database());assertThrows(SQLException.class,()->repository.save(incomplete));assertTrue(repository.loadAll().isEmpty());
	}

	@Test public void runtimeOnlyStageProgressIsReadableWithoutHistoryOrRevisionChanges() throws Exception {
		this.seed("DISCHARGE",true);
		try(var c=this.connection();var q=c.prepareStatement("UPDATE bms.calibration_stage SET state='ACTIVE',started_at=now() WHERE id=?")){q.setLong(1,this.stageId);q.executeUpdate();try(var event=c.prepareStatement("UPDATE bms.calibration_event SET status='ACTIVE',current_stage_id=?,started_at=now() WHERE id=?")){event.setLong(1,this.stageId);event.setLong(2,this.eventId);event.executeUpdate();}c.commit();}
		var store=new io.openems.edge.bms.service.calibration.implement.persistence.CalibrationEventStore();set(store,"database",this.database());
		var config=CalibrationTestFixtures.periodic(DischargeCurrentDirection.POSITIVE,50d);
		for(int sequence=1;sequence<=2;sequence++) {
			var owner=store.activeWorkerEvents().stream().filter(value->value.eventId()==this.eventId).findFirst().orElseThrow();
			var measurement=CalibrationTestFixtures.measurement(config,sequence,CalibrationTestFixtures.BASE_TIME+(sequence-1)*10_000L,360,25,2.1,2.0,1.9);
			var evaluation=io.openems.edge.bms.service.calibration.implement.CalibrationWorkerTestAccess.evaluate(owner,measurement,measurement.capturedAt());
			assertEquals(sequence==1,store.persistWorkerEvaluation(owner,new io.openems.edge.bms.service.calibration.model.CalibrationEventModels.SampleWrite(measurement,evaluation,"VALID",null,measurement.capturedAt())));
		}
		var detail=store.get(this.eventId);assertEquals(0,detail.event().eventVersion());assertEquals(1,detail.event().measurementRevision());
		assertEquals(1,detail.stages().get(0).properties().getAsJsonObject().get("rawUsedAh").getAsDouble(),1e-9);
		assertEquals(2,detail.stages().get(0).properties().getAsJsonObject().get("snapshotSequence").getAsLong());assertEquals(1,store.samples(this.eventId).size());
	}

	@Test public void stageOnlyDischargeKeepsFivePercentMilestonesAndFinalEvidenceOutsideOperatingHistory() throws Exception {
		this.seed("DISCHARGE",true);
		try(var c=this.connection();var q=c.prepareStatement("UPDATE bms.calibration_stage SET state='ACTIVE',started_at=now() WHERE id=?")){q.setLong(1,this.stageId);q.executeUpdate();try(var event=c.prepareStatement("UPDATE bms.calibration_event SET status='ACTIVE',current_stage_id=?,started_at=now() WHERE id=?")){event.setLong(1,this.stageId);event.setLong(2,this.eventId);event.executeUpdate();}c.commit();}
		var store=new io.openems.edge.bms.service.calibration.implement.persistence.CalibrationEventStore();set(store,"database",this.database());
		var config=CalibrationTestFixtures.periodic(DischargeCurrentDirection.POSITIVE,50d);
		for(int sequence=1;sequence<=3;sequence++) {
			var owner=store.activeWorkerEvents().stream().filter(value->value.eventId()==this.eventId).findFirst().orElseThrow();assertNull(owner.processId());
			var measurement=CalibrationTestFixtures.measurement(config,sequence,CalibrationTestFixtures.BASE_TIME+(sequence-1)*30_000L,3600,25,2.1,2.0,1.9);
			var evaluation=io.openems.edge.bms.service.calibration.implement.CalibrationWorkerTestAccess.evaluate(owner,measurement,measurement.capturedAt());
			store.persistWorkerEvaluation(owner,new io.openems.edge.bms.service.calibration.model.CalibrationEventModels.SampleWrite(measurement,evaluation,"VALID",null,measurement.capturedAt()));
		}
		try(var c=this.dataSource.getConnection();var sql=c.createStatement()) {
			try (var row = sql.executeQuery("SELECT count(*) FROM bms.section14_record_reason WHERE stage_id=" + this.stageId)) {
				assertTrue(row.next());
				assertEquals(0, row.getInt(1));
			}
			try (var row = sql.executeQuery("""
					SELECT count(*),count(DISTINCT s.id),min(r.milestone_value),max(r.milestone_value)
					FROM bms.calibration_sample_reason r JOIN bms.calibration_sample s ON s.id=r.calibration_sample_id
					WHERE r.persistence_reason='RATED_CAPACITY_MILESTONE' AND s.calibration_stage_id=
					""" + this.stageId)) {
				assertTrue(row.next());
				assertEquals(12, row.getInt(1));
				assertEquals(2, row.getInt(2));
				assertEquals(5.0, row.getDouble(3), 0.0);
				assertEquals(60.0, row.getDouble(4), 0.0);
			}
			try (var row = sql.executeQuery("""
					SELECT count(*) FROM bms.calibration_sample_reason r
					JOIN bms.calibration_sample s ON s.id=r.calibration_sample_id
					WHERE r.persistence_reason='FINAL_SNAPSHOT' AND s.calibration_stage_id=
					""" + this.stageId)) {
				assertTrue(row.next());
				assertEquals(1, row.getInt(1));
			}
		}
	}

	@Test public void clearDuringInflightSaveDoesNotRepopulateTheLatestCache() throws Exception {
		this.seed("DISCHARGE");this.createResults();this.selectBaseline(0);
		var started=new CountDownLatch(1);var executor=Executors.newSingleThreadExecutor();var store=new AsyncSocEstimatorCheckpointStore();
		var wrapped=new BmsDatabase(){public boolean isAvailable(){return true;}public Connection getConnection()throws SQLException{started.countDown();return dataSource.getConnection();}};
		set(store,"repository",new SocEstimatorCheckpointRepository(wrapped));set(store,"executor",executor);
		try(var lock=this.connection();var q=lock.prepareStatement("SELECT id FROM bms.bms_string WHERE id=? FOR UPDATE")) {
			q.setObject(1,this.stringId);q.executeQuery().close();store.publish(this.checkpoint(50));assertTrue(started.await(5,TimeUnit.SECONDS));store.clear("str1");lock.commit();
			executor.submit(()->{}).get(5,TimeUnit.SECONDS);assertTrue(store.latest("str1").isEmpty());
			assertTrue(new SocEstimatorCheckpointRepository(this.database()).loadAll().isEmpty());
		} finally {executor.shutdownNow();executor.awaitTermination(5,TimeUnit.SECONDS);}
	}

	@Test public void version13ChargeCheckpointMigratesFrozenValuesAndDiscardsOnlyTransientCache()throws Exception {
		this.seed("INITIAL_CHARGE");long runtime;
		var generation=UUID.randomUUID();
		var checkpoint=JsonParser.parseString("{\"maxChargeCurrentA\":20.5,\"startedAt\":1700000000000,\"durationMillis\":60000,\"snapshotGeneration\":\""+generation+"\",\"snapshotSequence\":950,\"lastMeasurementTime\":1700000060000,\"targets\":{\"boostStringVoltageV\":265.1}}");
		String expected;
		try(var c=this.connection();var sql=c.createStatement()) {
			runtime=CalibrationRuntimeRepository.saveRaw(c,this.eventId,this.stageId,0,this.processId,0,"CHARGE",generation,951L,1700000061000L,null,null,null,"VALID","POSITIVE","CONTINUE",checkpoint,null,"[]");
			try(var q=sql.executeQuery("SELECT bms.calibration_checkpoint_json("+runtime+")::text")){q.next();expected=q.getString(1);}
			// Reconstruct the schema-13 source tables with an already frozen historical checkpoint.
			sql.execute("CREATE TABLE bms.calibration_charge_checkpoint AS SELECT id AS runtime_id,charge_max_charge_current_a AS max_charge_current_a,charge_started_at AS started_at,charge_duration_millis AS duration_millis,checkpoint_snapshot_generation AS snapshot_generation,checkpoint_snapshot_sequence AS snapshot_sequence,checkpoint_last_measurement_time AS last_measurement_time FROM bms.calibration_runtime");
			sql.execute("CREATE TABLE bms.calibration_runtime_targets AS SELECT id AS runtime_id,target_average_cell_temperature_c AS average_cell_temperature_c,target_float_cell_voltage_v AS float_cell_voltage_v,target_float_string_voltage_v AS float_string_voltage_v,target_boost_cell_voltage_v AS boost_cell_voltage_v,target_boost_string_voltage_v AS boost_string_voltage_v FROM bms.calibration_runtime WHERE targets_present");
			sql.execute("UPDATE bms.calibration_runtime SET charge_max_charge_current_a=NULL,charge_started_at=NULL,charge_duration_millis=NULL,checkpoint_snapshot_generation=NULL,checkpoint_snapshot_sequence=NULL,checkpoint_last_measurement_time=NULL,target_boost_string_voltage_v=NULL,targets_present=false");
			sql.execute("ALTER TABLE bms.calibration_runtime_measurement DISABLE TRIGGER discharge_runtime_owner");
			sql.execute("INSERT INTO bms.calibration_runtime_measurement(runtime_id,string_voltage_v) VALUES("+runtime+",264.9)");
			sql.execute("UPDATE bms.calibration_stage SET state='COMPLETED' WHERE id="+this.stageId);
			sql.execute("DELETE FROM bms.schema_version WHERE version=14");c.commit();
		}
		FeatureSchemaMigration.migrate(this.database());FeatureSchemaMigration.migrate(this.database());
		try(var c=this.dataSource.getConnection();var sql=c.createStatement()) {
			try(var row=sql.executeQuery("SELECT bms.calibration_checkpoint_json("+runtime+")::text,bms.calibration_measurement_json("+runtime+")")) {row.next();assertEquals(expected,row.getString(1));assertNull(row.getString(2));}
			try(var row=sql.executeQuery("SELECT snapshot_sequence,checkpoint_snapshot_sequence FROM bms.calibration_runtime WHERE id="+runtime)) {row.next();assertEquals(951,row.getInt(1));assertEquals(950,row.getInt(2));}
			try(var row=sql.executeQuery("SELECT count(*) FROM pg_trigger t JOIN pg_class c ON c.oid=t.tgrelid JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='bms' AND t.tgenabled='D' AND NOT t.tgisinternal")) {row.next();assertEquals(0,row.getInt(1));}
			assertThrows(SQLException.class,()->sql.execute("UPDATE bms.calibration_runtime SET charge_max_charge_current_a=999 WHERE id="+runtime));
		}
	}

	@Test public void nonDischargeWritesNoLatestCacheAndDatabaseRejectsDischargeExtension()throws Exception {
		this.seed("INITIAL_CHARGE");
		try(var c=this.connection();var sql=c.createStatement()) {
			var checkpoint=JsonParser.parseString("{\"maxChargeCurrentA\":20}");
			var latest=JsonParser.parseString("{\"stringVoltageV\":265,\"cells\":{\"1\":{\"cellId\":1,\"voltageV\":2.4}}}");
			long runtime=CalibrationRuntimeRepository.saveRaw(c,this.eventId,this.stageId,0,this.processId,0,"CHARGE",UUID.randomUUID(),1L,1700000000000L,null,null,null,"VALID","POSITIVE","CONTINUE",checkpoint,latest,"[]");
			c.commit();
			try(var row=sql.executeQuery("SELECT bms.calibration_measurement_json("+runtime+"),(SELECT count(*) FROM bms.calibration_runtime_cell WHERE runtime_id="+runtime+")")){row.next();assertNull(row.getString(1));assertEquals(0,row.getInt(2));}
			var save=c.setSavepoint();assertThrows(SQLException.class,()->sql.execute("INSERT INTO bms.calibration_runtime_measurement(runtime_id) VALUES("+runtime+")"));c.rollback(save);
			save=c.setSavepoint();assertThrows(SQLException.class,()->sql.execute("INSERT INTO bms.calibration_discharge_checkpoint(runtime_id) VALUES("+runtime+")"));c.rollback(save);
		}
	}

	@Test public void mismatchedLegacyCheckpointBlocksMigrationWithoutDroppingSource()throws Exception {
		this.seed("INITIAL_CHARGE");
		try(var c=this.connection();var sql=c.createStatement()) {
			long runtime=CalibrationRuntimeRepository.saveRaw(c,this.eventId,this.stageId,0,this.processId,0,"CHARGE",UUID.randomUUID(),1L,1700000000000L,null,null,null,"VALID","POSITIVE","CONTINUE",new JsonObject(),null,"[]");
			sql.execute("CREATE TABLE bms.calibration_voc_checkpoint(runtime_id BIGINT PRIMARY KEY)");sql.execute("INSERT INTO bms.calibration_voc_checkpoint VALUES("+runtime+")");c.commit();
		}
		assertThrows(SQLException.class,()->FeatureSchemaMigration.migrate(this.database()));
		try(var c=this.dataSource.getConnection();var sql=c.createStatement();var row=sql.executeQuery("SELECT count(*) FROM bms.calibration_voc_checkpoint")){row.next();assertEquals(1,row.getInt(1));}
	}

	@Test public void version13DischargeEndpointMigratesWithoutLosingSafetyOrPhysicalBracket()throws Exception {
		this.seed("DISCHARGE");long runtime;String expected;
		var checkpoint=JsonParser.parseString("{\"rawUsedAh\":126.7,\"frozenUsedAh\":126.7,\"safetyState\":\"LATCHED\",\"endpoint\":{\"type\":\"CELL_CUTOFF\",\"cellId\":1,\"cellVoltageV\":1.8,\"rawUsedAh\":126.7},\"perCellState\":{\"1\":{\"cutoffReached\":true,\"cellUsableCapacityAh\":126.7}},\"safetyTriggers\":[{\"cellIndex\":1,\"voltageV\":1.7}]}");
		var latest=JsonParser.parseString("{\"stringVoltageV\":220,\"cells\":{\"1\":{\"cellId\":1,\"voltageV\":1.82}}}");
		try(var c=this.connection();var sql=c.createStatement()) {
			runtime=CalibrationRuntimeRepository.saveRaw(c,this.eventId,this.stageId,0,this.processId,0,"DISCHARGE",UUID.randomUUID(),950L,1700000000000L,null,null,null,"VALID","POSITIVE","CONTINUE",checkpoint,latest,"[]");
			try(var row=sql.executeQuery("SELECT bms.calibration_checkpoint_json("+runtime+")::text")){row.next();expected=row.getString(1);}
			sql.execute("CREATE TABLE bms.calibration_runtime_endpoint AS SELECT runtime_id,endpoint_type AS type,endpoint_cell_id AS cell_id,endpoint_cell_voltage_v AS cell_voltage_v,endpoint_snapshot_generation AS snapshot_generation,endpoint_snapshot_sequence AS snapshot_sequence,endpoint_measurement_time AS measurement_time,endpoint_raw_used_ah AS raw_used_ah,endpoint_representative_temperature_c AS representative_temperature_c,endpoint_kc_factor AS kc_factor,endpoint_corrected_ah AS corrected_ah,endpoint_result_method AS result_method,endpoint_capacity_soh_percent AS capacity_soh_percent FROM bms.calibration_discharge_checkpoint");
			sql.execute("UPDATE bms.calibration_discharge_checkpoint SET endpoint_type=NULL,endpoint_cell_id=NULL,endpoint_cell_voltage_v=NULL,endpoint_raw_used_ah=NULL,endpoint_present=false");
			sql.execute("UPDATE bms.calibration_stage SET state='COMPLETED' WHERE id="+this.stageId);c.commit();
		}
		FeatureSchemaMigration.migrate(this.database());FeatureSchemaMigration.migrate(this.database());
		try(var c=this.dataSource.getConnection();var sql=c.createStatement();var row=sql.executeQuery("SELECT bms.calibration_checkpoint_json("+runtime+")::text,bms.calibration_measurement_json("+runtime+")->'cells'->'1'->>'voltageV'")) {
			row.next();assertEquals(expected,row.getString(1));assertEquals("1.82",row.getString(2));
		}
	}

	private void seed(String stageType)throws Exception {this.seed(stageType,false);}
	private void seed(String stageType,boolean stageOnly)throws Exception {
		try(var c=this.connection()) {
			try(var q=c.prepareStatement("INSERT INTO bms.auth_user(id,username,display_name,password_hash,salt) VALUES(?,'typed-test','Typed test',decode('00','hex'),decode('00','hex'))")){q.setObject(1,this.actorId);q.executeUpdate();}
			try(var q=c.prepareStatement("INSERT INTO bms.bms_string(id,string_key,display_name,cell_count) VALUES(?,'str1','String 1',3)")){q.setObject(1,this.stringId);q.executeUpdate();}
			try(var q=c.prepareStatement("INSERT INTO bms.calibration_event(string_id,event_type,created_by,created_by_name) VALUES(?,?,?,'Typed test') RETURNING id")){q.setObject(1,this.stringId);q.setString(2,stageOnly?"PERIODIC_DISCHARGE":"INITIAL_BASELINE");q.setObject(3,this.actorId);try(var row=q.executeQuery()){row.next();this.eventId=row.getLong(1);}}
			CalibrationConfigurationRepository.insert(c,this.eventId,stageOnly?CalibrationTestFixtures.periodic(DischargeCurrentDirection.POSITIVE,50d):CalibrationTestFixtures.initial(DischargeCurrentDirection.POSITIVE));this.stageId=this.stage(c,stageType,0);
			if(!stageOnly)try(var q=c.prepareStatement("INSERT INTO bms.calibration_process(calibration_event_id,calibration_stage_id,process_order,process_type,sampling_policy) VALUES(?,?,0,'CONTROLLED_DISCHARGE','CONTINUOUS') RETURNING id")){q.setLong(1,this.eventId);q.setLong(2,this.stageId);try(var row=q.executeQuery()){row.next();this.processId=row.getLong(1);}}
			c.commit();
		}
	}
	private long stage(Connection c,String type,int order)throws SQLException {
		try(var q=c.prepareStatement("INSERT INTO bms.calibration_stage(calibration_event_id,stage_order,stage_type) VALUES(?,?,?) RETURNING id")){q.setLong(1,this.eventId);q.setInt(2,order);q.setString(3,type);try(var row=q.executeQuery()){row.next();return row.getLong(1);}}
	}
	private void createResults()throws SQLException {
		try(var c=this.connection()) {
			try(var q=c.prepareStatement("INSERT INTO bms.calibration_stage_attempt VALUES(?,0,?)")){q.setLong(1,this.stageId);q.setLong(2,this.eventId);q.executeUpdate();}
			for(int attempt=0;attempt<2;attempt++) {
				try(var q=c.prepareStatement("INSERT INTO bms.calibration_process_attempt VALUES(?,?,?,0,?)")){q.setLong(1,this.processId);q.setInt(2,attempt);q.setLong(3,this.stageId);q.setLong(4,this.eventId);q.executeUpdate();}
				try(var q=c.prepareStatement("INSERT INTO bms.calibration_discharge_result(process_id,attempt_number,calibration_event_id,string_id,calibration_stage_id,result_schema_version,capacity_reference_ah,string_safe_usable_capacity_ah,all_cells_endpoint_ah,cell_count,point_count) VALUES(?,?,?,?,?,1,100,90,95,3,0)")){q.setLong(1,this.processId);q.setInt(2,attempt);q.setLong(3,this.eventId);q.setObject(4,this.stringId);q.setLong(5,this.stageId);q.executeUpdate();}
			}c.commit();
		}
	}
	private void selectBaseline(int attempt)throws SQLException {
		try(var c=this.connection()) {
			try(var q=c.prepareStatement("SELECT id FROM bms.bms_string WHERE id=? FOR UPDATE")){q.setObject(1,this.stringId);q.executeQuery().close();}
			try(var q=c.prepareStatement("INSERT INTO bms.calibration_active_baseline(string_id,calibration_event_id,process_id,process_attempt_number) VALUES(?,?,?,?) ON CONFLICT(string_id) DO UPDATE SET calibration_event_id=EXCLUDED.calibration_event_id,process_id=EXCLUDED.process_id,process_attempt_number=EXCLUDED.process_attempt_number")){q.setObject(1,this.stringId);q.setLong(2,this.eventId);q.setLong(3,this.processId);q.setInt(4,attempt);q.executeUpdate();}c.commit();
		}
	}
	private SocEstimatorCheckpoint checkpoint(double soc)throws SQLException {
		try(var c=this.dataSource.getConnection();var q=c.prepareStatement("SELECT process_attempt_number,activated_at FROM bms.calibration_active_baseline WHERE string_id=?")) {
			q.setObject(1,this.stringId);try(var row=q.executeQuery()){row.next();return new SocEstimatorCheckpoint(2,"str1",3,UUID.randomUUID(),10,1_800_000_000_000L,new BaselineSelection(this.eventId,this.processId,row.getInt(1),row.getTimestamp(2).toInstant()),Map.of(1,new SocEstimatorCheckpoint.CellState(soc,1_800_000_000_000L),2,new SocEstimatorCheckpoint.CellState(60,1_800_000_000_000L),3,new SocEstimatorCheckpoint.CellState(70,1_800_000_000_000L)));}
		}
	}
	private static void set(Object instance,String field,Object value)throws Exception {var declared=instance.getClass().getDeclaredField(field);declared.setAccessible(true);declared.set(instance,value);}
	private Connection connection()throws SQLException {var c=this.dataSource.getConnection();c.setAutoCommit(false);return c;}
	private BmsDatabase database(){return new BmsDatabase(){public boolean isAvailable(){return true;}public Connection getConnection()throws SQLException{return dataSource.getConnection();}};}
}
