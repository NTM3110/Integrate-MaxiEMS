package io.openems.edge.bms.service.io.implement;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import com.ghgande.j2mod.modbus.io.ModbusTransaction;
import com.ghgande.j2mod.modbus.msg.*;
import io.openems.edge.bridge.modbus.api.AbstractModbusBridge;
import io.openems.edge.bridge.modbus.api.AbstractOpenemsModbusComponent;
import io.openems.edge.bridge.modbus.api.task.Task.ExecuteState;
import io.openems.edge.bms.service.io.model.IoModuleModels.Mode;

public class LonhandIoDeviceTest {
	@Test public void requestsUseConfigured254AndFourBitsAtZero() throws Exception {
		var runtime=IoRuntimeTest.ready();var bridge=bridge();var tx=mock(ModbusTransaction.class);
		when(bridge.getNewModbusTransaction()).thenReturn(tx);
		var coils=new ReadCoilsResponse(4);coils.setUnitID(254);coils.setCoilStatus(0,true);when(tx.getResponse()).thenReturn(coils);
		var task=new LonhandIoDevice.IoReadTask(runtime,1,true);task.setParent(parent(254));
		assertTrue(task.execute(bridge) instanceof ExecuteState.Ok);
		var request=ArgumentCaptor.forClass(ModbusRequest.class);verify(tx).setRequest(request.capture());
		assertTrue(request.getValue() instanceof ReadCoilsRequest);assertEquals(254,request.getValue().getUnitID());
		var read=(ReadCoilsRequest)request.getValue();assertEquals(0,read.getReference());assertEquals(4,read.getBitCount());
		read.setHeadless();var bytes=new ByteArrayOutputStream();read.writeTo(new DataOutputStream(bytes));assertEquals(254,bytes.toByteArray()[0]&255);
		verify(tx).setRetries(0);verify(tx,times(1)).execute();
	}
	@Test public void inputsUseFc2AndConfiguredAlternativeAddress() throws Exception {
		var runtime=IoRuntimeTest.ready();var c=runtime.config();runtime.configure(new io.openems.edge.bms.service.io.model.IoModuleModels.Config(1,true,c.portName(),9600,8,"NONE","ONE",7,c.slots()));runtime.read(1,true,new boolean[4]);
		var bridge=bridge();var tx=mock(ModbusTransaction.class);when(bridge.getNewModbusTransaction()).thenReturn(tx);
		var response=new ReadInputDiscretesResponse(4);response.setUnitID(7);response.setDiscreteStatus(2,true);when(tx.getResponse()).thenReturn(response);
		var task=new LonhandIoDevice.IoReadTask(runtime,1,false);task.setParent(parent(7));assertTrue(task.execute(bridge) instanceof ExecuteState.Ok);
		var request=ArgumentCaptor.forClass(ModbusRequest.class);verify(tx).setRequest(request.capture());assertTrue(request.getValue() instanceof ReadInputDiscretesRequest);assertEquals(7,request.getValue().getUnitID());
		assertTrue(runtime.status().inputs().get(2).value());
	}
	@Test public void manualWriteHasNoRetryAndEchoMustMatchAddressChannelAndValue() throws Exception {
		var runtime=IoRuntimeTest.ready();runtime.mode(Mode.MANUAL_TEST,runtime.status().modeVersion());runtime.manual(4,true,runtime.status().modeVersion());
		var bridge=bridge();var tx=mock(ModbusTransaction.class);when(bridge.getNewModbusTransaction()).thenReturn(tx);
		var response=new WriteCoilResponse(3,true);response.setUnitID(254);when(tx.getResponse()).thenReturn(response);
		var task=new LonhandIoDevice.IoWriteTask(runtime,1);task.setParent(parent(254));assertTrue(task.execute(bridge) instanceof ExecuteState.Ok);
		var request=ArgumentCaptor.forClass(ModbusRequest.class);verify(tx).setRequest(request.capture());assertEquals(3,((WriteCoilRequest)request.getValue()).getReference());
		verify(tx).setRetries(0);verify(tx,times(1)).execute();assertFalse(runtime.status().outputs().get(3).confirmed());assertNull(runtime.status().outputs().get(3).actual());
		runtime.read(1,true,new boolean[4]);runtime.read(1,false,new boolean[4]);runtime.manual(1,true,runtime.status().modeVersion());
		assertTrue(task.execute(bridge) instanceof ExecuteState.Error);verify(tx,times(2)).execute();
		assertFalse(runtime.writeOne(1,(i,v)->fail("Rejected echo was retried")));
	}
	@Test public void wrongUnitAndExceptionBecomeUnknownNotOff() throws Exception {
		var runtime=IoRuntimeTest.ready();var bridge=bridge();var tx=mock(ModbusTransaction.class);when(bridge.getNewModbusTransaction()).thenReturn(tx);
		var wrong=new ReadCoilsResponse(4);wrong.setUnitID(1);when(tx.getResponse()).thenReturn(wrong);
		var task=new LonhandIoDevice.IoReadTask(runtime,1,true);task.setParent(parent(254));assertTrue(task.execute(bridge) instanceof ExecuteState.Error);
		assertNull(runtime.status().outputs().get(0).actual());assertFalse(runtime.status().outputs().get(0).confirmed());
	}
	@Test public void noTaskCanSendWhileActualBridgeStillHasOldConnectionSettings() throws Exception {
		var runtime=IoRuntimeTest.ready();runtime.mode(Mode.MANUAL_TEST,runtime.status().modeVersion());runtime.manual(1,true,runtime.status().modeVersion());
		var bridge=bridge();var serial=(io.openems.edge.bridge.modbus.api.BridgeModbusSerial)bridge;
		when(serial.getPortName()).thenReturn("/dev/ttyOLD");
		var read=new LonhandIoDevice.IoReadTask(runtime,1,true);read.setParent(parent(254));
		var write=new LonhandIoDevice.IoWriteTask(runtime,1);write.setParent(parent(254));
		assertTrue(read.execute(bridge) instanceof ExecuteState.NoOp);assertTrue(write.execute(bridge) instanceof ExecuteState.NoOp);
		verify(bridge,never()).getNewModbusTransaction();assertFalse(runtime.status().outputs().get(0).pending());
		when(serial.getPortName()).thenReturn("/dev/ttyUSB0");when(serial.getBaudrate()).thenReturn(19200);
		assertTrue(write.execute(bridge) instanceof ExecuteState.NoOp);verify(bridge,never()).getNewModbusTransaction();
	}
	@Test public void actualSendRevalidatesPortAndCancelsManualIntentWhenOwnershipChanged() throws Exception {
		var runtime=IoRuntimeTest.ready();runtime.mode(Mode.MANUAL_TEST,runtime.status().modeVersion());runtime.manual(1,true,runtime.status().modeVersion());
		runtime.portValidator(c->{throw new IllegalStateException("Now owned by another component");});
		var bridge=bridge();var task=new LonhandIoDevice.IoWriteTask(runtime,1);task.setParent(parent(254));
		assertTrue(task.execute(bridge) instanceof ExecuteState.Error);verify(bridge,never()).getNewModbusTransaction();
		assertNull(runtime.status().outputs().get(0).actual());assertFalse(runtime.status().outputs().get(0).pending());
		runtime.portValidator(c->{});runtime.read(1,true,new boolean[4]);runtime.read(1,false,new boolean[4]);
		assertFalse(runtime.writeOne(1,(i,v)->fail("Manual command survived a lost ownership lease")));
	}
	@Test public void staleDriverActivationCannotReplaceRestoredProtocol()throws Exception {
		var owner=new BmsIoModuleServiceImpl();owner.runtime().configure(IoRuntimeTest.ready().config());var device=new LonhandIoDevice();
		var field=LonhandIoDevice.class.getDeclaredField("owner");field.setAccessible(true);field.set(device,owner);
		var c=mock(IoDeviceConfig.class);when(c.id()).thenReturn("ioLonhand0");when(c.modbus_id()).thenReturn("modbus2");when(c.unitId()).thenReturn(254);when(c.enabled()).thenReturn(true);when(c.configVersion()).thenReturn(2L);
		var failure=assertThrows(IllegalStateException.class,()->device.activate(new io.openems.edge.common.test.DummyComponentContext(),c));assertTrue(failure.getMessage().contains("Stale I/O driver activation"));
	}
	@Test public void retiredDriverTasksCannotReopenBridgeOrPoisonRestoredEpoch() throws Exception {
		var r=IoRuntimeTest.ready();var active=new java.util.concurrent.atomic.AtomicBoolean(true);var bridge=bridge();
		var read=new LonhandIoDevice.IoReadTask(r,1,true,active::get);read.setParent(parent(254));
		var write=new LonhandIoDevice.IoWriteTask(r,1,active::get);write.setParent(parent(254));
		active.set(false);r.configure(r.config().withVersion(2));r.rollback(r.config().withVersion(1),Mode.AUTO,1);r.commit(1);
		r.read(1,true,new boolean[]{true,false,false,false});r.read(1,false,new boolean[4]);r.beginConnectionTest(1);
		assertTrue(read.execute(bridge) instanceof ExecuteState.NoOp);assertTrue(write.execute(bridge) instanceof ExecuteState.NoOp);
		verify(bridge,never()).getNewModbusTransaction();assertEquals(Boolean.TRUE,r.status().outputs().get(0).actual());assertEquals("RUNNING",r.status().connectionTest().status());
	}
	@Test public void nativeSupportedSerialFormatIsFollowedWithoutReplayingOldManualRequest()throws Exception {
		var r=IoRuntimeTest.ready();var b=bridge();r.observeTransport(1,LonhandIoDevice.signature(b));r.mode(Mode.MANUAL_TEST,r.status().modeVersion());r.manual(1,true,r.status().modeVersion());
		when(((io.openems.edge.bridge.modbus.api.BridgeModbusSerial)b).getBaudrate()).thenReturn(19200);
		var write=new LonhandIoDevice.IoWriteTask(r,1);write.setParent(parent(254));assertTrue(write.execute(b) instanceof ExecuteState.NoOp);verify(b,never()).getNewModbusTransaction();
		var tx=mock(ModbusTransaction.class);when(b.getNewModbusTransaction()).thenReturn(tx);var response=new ReadCoilsResponse(4);response.setUnitID(254);when(tx.getResponse()).thenReturn(response);
		var read=new LonhandIoDevice.IoReadTask(r,1,true);read.setParent(parent(254));assertTrue(read.execute(b) instanceof ExecuteState.Ok);assertEquals(Mode.MANUAL_TEST,r.status().mode());
	}
	@Test public void standardWorkerResumesBothReadsAfterDisconnectAndModeChangesWithoutManualReplay() throws Exception {
		var r=IoRuntimeTest.ready();var b=bridge();var tx=mock(ModbusTransaction.class);
		var disconnected=new java.util.concurrent.atomic.AtomicBoolean();var relay=new java.util.concurrent.atomic.AtomicBoolean();
		var writes=new java.util.concurrent.atomic.AtomicInteger();var reads=new java.util.concurrent.atomic.AtomicInteger();
		var request=new java.util.concurrent.atomic.AtomicReference<ModbusRequest>();
		when(b.getNewModbusTransaction()).thenAnswer(c->{if(disconnected.get())throw new io.openems.common.exceptions.OpenemsException("Fixture disconnected");return tx;});
		doAnswer(c->{request.set(c.getArgument(0));return null;}).when(tx).setRequest(any());
		when(tx.getResponse()).thenAnswer(c->{ModbusResponse response;var q=request.get();
			if(q instanceof WriteCoilRequest w){relay.set(w.getCoil());writes.incrementAndGet();response=new WriteCoilResponse(w.getReference(),w.getCoil());}
			else if(q instanceof ReadCoilsRequest){var value=new ReadCoilsResponse(4);value.setCoilStatus(0,relay.get());response=value;reads.incrementAndGet();}
			else {response=new ReadInputDiscretesResponse(4);reads.incrementAndGet();}
			response.setUnitID(254);return response;
		});
		var parent=parent(254);when(parent.id()).thenReturn("ioLonhand0");
		var protocol=new io.openems.edge.bridge.modbus.api.ModbusProtocol(parent,new LonhandIoDevice.IoReadTask(r,1,true),new LonhandIoDevice.IoReadTask(r,1,false),new LonhandIoDevice.IoWriteTask(r,1));
		var log=new io.openems.edge.bridge.modbus.api.Config("fixture","fixture",true,io.openems.edge.bridge.modbus.api.LogVerbosity.NONE,1).log;
		var worker=new io.openems.edge.bridge.modbus.api.worker.ModbusWorker(t->t.execute(b),e->{},v->{},v->{},()->log);
		var pump=java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
		try {
			worker.addProtocol("ioLonhand0",protocol);worker.activate("io-mode-reconnect-fixture");
			pump.scheduleWithFixedDelay(()->{worker.onBeforeProcessImage();worker.onExecuteWrite();},0,25,java.util.concurrent.TimeUnit.MILLISECONDS);
			waitFor(()->reads.get()>=2&&"ONLINE".equals(r.status().connection()));
			r.mode(Mode.MANUAL_TEST,r.status().modeVersion());r.manual(1,true,r.status().modeVersion());
			waitFor(()->Boolean.TRUE.equals(r.status().outputs().get(0).actual()));assertEquals(1,writes.get());
			disconnected.set(true);waitFor(()->r.status().lastError()!=null);int oldReads=reads.get();
			disconnected.set(false);r.beginConnectionTest(1);worker.retryModbusCommunication("ioLonhand0");
			waitFor(()->"PASSED".equals(r.status().connectionTest().status()));assertTrue(reads.get()>=oldReads+2);assertEquals(1,writes.get());
			r.mode(Mode.AUTO,r.status().modeVersion());IoRuntimeTest.targets(r,false,false,false,false);
			waitFor(()->Boolean.FALSE.equals(r.status().outputs().get(0).actual()));
			r.mode(Mode.MANUAL_TEST,r.status().modeVersion());r.manual(1,true,r.status().modeVersion());
			waitFor(()->Boolean.TRUE.equals(r.status().outputs().get(0).actual()));assertEquals(3,writes.get());
		}finally {pump.shutdownNow();worker.deactivate();}
	}
	private static void waitFor(java.util.function.BooleanSupplier ready) throws Exception {
		long end=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(4);
		while(!ready.getAsBoolean()&&System.nanoTime()<end)Thread.sleep(5);
		assertTrue("Owned standard worker did not recover readback in time",ready.getAsBoolean());
	}
	private static AbstractModbusBridge bridge() {var b=mock(AbstractModbusBridge.class,withSettings().extraInterfaces(io.openems.edge.bridge.modbus.api.BridgeModbusSerial.class));var s=(io.openems.edge.bridge.modbus.api.BridgeModbusSerial)b;when(s.getPortName()).thenReturn("/dev/ttyUSB0");when(s.getBaudrate()).thenReturn(9600);when(s.getDatabits()).thenReturn(8);when(s.getParity()).thenReturn(io.openems.edge.bridge.modbus.api.Parity.NONE);when(s.getStopbits()).thenReturn(io.openems.edge.bridge.modbus.api.Stopbit.ONE);return b;}
	private static AbstractOpenemsModbusComponent parent(int unit) {var p=mock(AbstractOpenemsModbusComponent.class);when(p.getUnitId()).thenReturn(unit);return p;}
}
