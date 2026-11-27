package io.openems.edge.bms.service.io.implement;

import static org.junit.Assert.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import io.openems.edge.bms.service.io.model.IoModuleModels.*;

public class IoRuntimeTest {
	static IoRuntime ready() {
		var runtime=new IoRuntime();runtime.configure(new Config(1,true,"/dev/ttyUSB0",9600,8,"NONE","ONE",254,
				List.of(new Slot("str1",List.of("LOW_SOC")),new Slot("str2",List.of("LOW_SOC")))));
		runtime.read(1,true,new boolean[4]);runtime.read(1,false,new boolean[4]);return runtime;
	}
	static void targets(IoRuntime r,Boolean...values) {r.sources(1,values,new String[]{"ACTIVE","INACTIVE","ACTIVE","INACTIVE"},
			List.of(List.of("LOW_SOC"),List.of(),List.of("LOW_SOC"),List.of()),true,null);}
	@Test public void echoIsNotReadbackAndUnknownNeverBecomesFalse() throws Exception {
		var r=ready();targets(r,true,false,false,false);
		assertTrue(r.writeOne(1,(i,v)->{assertEquals(0,i);assertTrue(v);}));
		assertNull(r.status().outputs().get(0).actual());assertFalse(r.status().outputs().get(0).confirmed());
		r.read(1,false,new boolean[4]);assertNull(r.status().outputs().get(0).actual());
		r.read(1,true,new boolean[]{true,false,false,false});assertTrue(r.status().outputs().get(0).confirmed());
		r.sources(1,new Boolean[4],new String[]{"UNKNOWN","UNKNOWN","UNKNOWN","UNKNOWN"},List.of(List.of(),List.of(),List.of(),List.of()),false,"No source");
		assertFalse(r.writeOne(1,(i,v)->fail("Unknown source must not write clear")));assertTrue(r.status().outputs().get(0).actual());
	}
	@Test public void modeAcknowledgementFencesInFlightAutomaticWriteAndQueuedIntents() throws Exception {
		var r=ready();targets(r,true,true,true,true);var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
		var pool=Executors.newFixedThreadPool(2);
		try {
			long expected=r.status().modeVersion();
			var write=pool.submit(()->r.writeOne(1,(i,v)->{entered.countDown();if(!release.await(3,TimeUnit.SECONDS))throw new Exception("test timeout");}));
			assertTrue(entered.await(1,TimeUnit.SECONDS));var mode=pool.submit(()->{r.mode(Mode.MANUAL_TEST,expected);return true;});
			Thread.sleep(50);assertFalse(mode.isDone());release.countDown();assertTrue(write.get(1,TimeUnit.SECONDS));assertTrue(mode.get(1,TimeUnit.SECONDS));
			r.read(1,true,new boolean[4]);r.read(1,false,new boolean[4]);assertFalse(r.writeOne(1,(i,v)->fail("Old automatic intent survived Manual ACK")));
		}finally{release.countDown();pool.shutdownNow();}
	}
	@Test public void manualCanTurnOffActiveAlarmAndAutoCancelsQueuedManual() throws Exception {
		var r=ready();targets(r,true,false,true,false);r.mode(Mode.MANUAL_TEST,r.status().modeVersion());
		r.manual(1,false,r.status().modeVersion());assertTrue(r.writeOne(1,(i,v)->assertFalse(v)));
		r.read(1,true,new boolean[4]);r.read(1,false,new boolean[4]);r.manual(2,true,r.status().modeVersion());
		r.mode(Mode.AUTO,r.status().modeVersion());assertFalse(r.writeOne(1,(i,v)->fail("Old manual intent survived Auto ACK")));
		targets(r,true,false,true,false);assertTrue(r.writeOne(1,(i,v)->{assertEquals(0,i);assertTrue(v);}));
	}
	@Test public void ambiguousManualFailureNeverReplaysAfterReconnect() throws Exception {
		var r=ready();r.mode(Mode.MANUAL_TEST,r.status().modeVersion());r.manual(1,true,r.status().modeVersion());
		var count=new AtomicInteger();assertThrows(Exception.class,()->r.writeOne(1,(i,v)->{count.incrementAndGet();throw new Exception("CRC/timeout");}));
		r.read(1,true,new boolean[4]);r.read(1,false,new boolean[4]);assertFalse(r.writeOne(1,(i,v)->count.incrementAndGet()));assertEquals(1,count.get());
		assertThrows(IllegalStateException.class,()->r.manual(1,true,r.status().modeVersion()-1));
	}
	@Test public void configEpochRejectsOldReadAndWriteAndRestartModeIsAuto() throws Exception {
		var r=ready();r.mode(Mode.MANUAL_TEST,r.status().modeVersion());r.manual(1,true,r.status().modeVersion());
		r.configure(r.config().withVersion(2));r.read(1,true,new boolean[]{true,true,true,true});
		assertEquals(Mode.AUTO,r.status().mode());assertNull(r.status().outputs().get(0).actual());
		assertFalse(r.writeOne(1,(i,v)->fail("Old config sent wire transaction")));
	}
	@Test public void connectionTestNeedsBothFreshReadsAndDoesNotChangeModeOrWrite() throws Exception {
		var r=ready();r.mode(Mode.MANUAL_TEST,r.status().modeVersion());long modeVersion=r.status().modeVersion();
		r.beginConnectionTest(1);assertEquals("RUNNING",r.status().connectionTest().status());
		assertThrows(IllegalStateException.class,()->r.beginConnectionTest(1));
		r.read(1,true,new boolean[4]);assertEquals("RUNNING",r.status().connectionTest().status());
		r.read(0,false,new boolean[4]);assertEquals("RUNNING",r.status().connectionTest().status());
		r.read(1,false,new boolean[4]);assertEquals("PASSED",r.status().connectionTest().status());
		assertNotNull(r.status().connectionTest().finishedAt());assertEquals(modeVersion,r.status().modeVersion());
		assertEquals(Mode.MANUAL_TEST,r.status().mode());assertFalse(r.writeOne(1,(i,v)->fail("Test created relay write")));
	}
	@Test public void connectionTestTimesOutWithoutWorkerAndCancelsOnReconfigure() {
		var nanos=new java.util.concurrent.atomic.AtomicLong();var r=new IoRuntime(nanos::get);r.configure(ready().config());
		r.beginConnectionTest(1);nanos.addAndGet(TimeUnit.SECONDS.toNanos(10));r.expireConnectionTest();
		assertEquals("FAILED",r.status().connectionTest().status());assertEquals("TIMEOUT",r.status().connectionTest().log().getLast().step());
		r.beginConnectionTest(1);r.configure(r.config().withVersion(2));
		assertEquals("FAILED",r.status().connectionTest().status());assertEquals("CANCELLED",r.status().connectionTest().log().getLast().step());
		assertThrows(IllegalStateException.class,()->r.beginConnectionTest(1));
	}
	@Test public void connectionTestCapturesBoundedSanitizedCauseWithoutFakingReadback() {
		var r=ready();r.beginConnectionTest(1);
		for(int n=0;n<100;n++)r.testLog("READ","Repeated read attempt");
		r.testFailure(1,new IllegalStateException("Serial connection failed\npassword=hidden token=private",new java.io.IOException("Device or resource busy")));
		var result=r.status().connectionTest();assertEquals("FAILED",result.status());
		String message=result.log().getLast().message();assertTrue(message.contains("IOException"));assertTrue(message.contains("Device or resource busy"));
		assertFalse(message.contains("hidden"));assertFalse(message.contains("private"));assertFalse(message.contains("\n"));assertTrue(message.length()<=900);assertTrue(result.log().size()<=20);
		for(int n=0;n<100;n++)r.testLog("EXTRA","Do not change finished diagnostic");assertEquals(result,r.status().connectionTest());
	}
	@Test public void nativeSerialSignatureChangeFencesOldManualIntentAndDiagnostic()throws Exception {
		var r=ready();r.observeTransport(1,"modbus2|9600|8|NONE|ONE");r.mode(Mode.MANUAL_TEST,r.status().modeVersion());long mode=r.status().modeVersion();r.manual(1,true,mode);r.beginConnectionTest(1);
		r.observeTransport(1,"modbus2|19200|8|NONE|ONE");assertEquals(Mode.MANUAL_TEST,r.status().mode());assertNull(r.status().outputs().get(0).actual());assertEquals("FAILED",r.status().connectionTest().status());assertEquals("SERIAL_CHANGED",r.status().connectionTest().log().getLast().step());
		assertFalse(r.writeOne(1,(i,v)->fail("Old manual request crossed native PORT format change")));assertThrows(IllegalStateException.class,()->r.manual(1,true,mode));
		r.read(1,true,new boolean[4]);r.read(1,false,new boolean[4]);r.manual(1,true,r.status().modeVersion());assertTrue(r.writeOne(1,(i,v)->assertTrue(v)));
	}
	@Test public void validationDefaultAndIndependentSlots() {
		assertEquals(254,Config.defaults().unitId());assertFalse(Config.defaults().enabled());
		assertThrows(IllegalArgumentException.class,()->new Slot("str1",List.of("SENSOR_MODULE_FAILURE")));
		assertThrows(IllegalArgumentException.class,()->new Config(0,true,"x",9600,8,"NONE","ONE",255,List.of(new Slot("str1",List.of()),new Slot("str2",List.of()))));
	}
}
