package io.openems.edge.bms.service.io.implement;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.osgi.service.cm.Configuration;
import org.osgi.service.cm.ConfigurationAdmin;
import com.ghgande.j2mod.modbus.io.ModbusTransaction;
import com.ghgande.j2mod.modbus.msg.*;
import io.openems.common.exceptions.OpenemsException;
import io.openems.edge.bms.service.io.model.IoModuleModels.*;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;
import io.openems.edge.bms.bridge.modbus.BridgeBmsModbusSerialImpl;
import io.openems.edge.common.test.DummyComponentContext;
import io.openems.edge.common.event.EdgeEventConstants;
import org.osgi.service.event.Event;

/** Production bridge/driver/worker lifecycle with asynchronous ConfigAdmin delivery; no physical port opens. */
public class IoConnectionLifecycleTest {
	@Test public void port3ToUnwiredPort1BackToPort3RecoversWithoutRestart() throws Exception {
		try(var f=new Fixture()) {
			f.save("/dev/ttyS9");f.awaitOnline();var originalBridge=f.bridges.get("modbus2");int originalCloses=originalBridge.closes.get();
			f.save("/dev/ttyS1");f.drain();
			assertNotEquals("Unwired PORT1 cannot report confirmed readback","ONLINE",f.service.get().status().connection());
			f.save("/dev/ttyS9");f.awaitOnline();
			assertSame("PORT changes must keep the live bridge and worker",originalBridge,f.bridges.get("modbus2"));
			assertNotNull(f.service.get().status().lastReadAt());assertEquals("I/O rebind must not close the existing BMS bus",originalCloses,originalBridge.closes.get());
		}
	}

	@Test public void separateControlsNeverRestartBridgeAndConnectionDisableEnableRestartsCleanly() throws Exception {
		try(var f=new Fixture()) {
			f.save("/dev/ttyS9");f.awaitOnline();var original=f.bridges.get("modbus2");
			for(int n=0;n<5;n++) {
				var e=f.service.get();f.service.saveControl(e.config().version(),Mode.MANUAL_TEST,e.status().modeVersion(),e.config().slots());f.awaitOnline();assertSame(original,f.bridges.get("modbus2"));
				e=f.service.get();f.service.saveControl(e.config().version(),Mode.AUTO,e.status().modeVersion(),e.config().slots());f.awaitOnline();assertSame(original,f.bridges.get("modbus2"));
			}
			for(int n=0;n<3;n++) {
				var e=f.service.get();f.service.saveConnection(e.config().version(),new Connection(false,"/dev/ttyS9",254));f.drain();assertEquals("DISABLED",f.service.get().status().connection());
				e=f.service.get();f.service.saveControl(e.config().version(),Mode.AUTO,e.status().modeVersion(),e.config().slots());
				f.service.saveConnection(f.service.get().config().version(),new Connection(true,"/dev/ttyS9",254));f.awaitOnline();
			}
		}
	}
	@Test public void reservedSerialFormatChangeUsesCanonicalBaseAndReturnsToWorkingFormat() throws Exception {
		try(var f=new Fixture()) {
			f.save("/dev/ttyS9");f.awaitOnline();var bridge=f.bridges.get("modbus2");
			var before=f.service.get();f.service.saveSerial(before.config().version(),new SerialSettings("modbus2",19200,8,"NONE","ONE"));f.drain();
			assertEquals(19200,f.service.get().config().baudRate());assertEquals(19200,f.items.get("modbus2").properties.get("baudRate"));assertEquals(true,f.items.get("modbus2").properties.get("enabled"));
			f.service.saveSerial(f.service.get().config().version(),new SerialSettings("modbus2",9600,8,"NONE","ONE"));f.awaitOnline();assertSame(bridge,f.bridges.get("modbus2"));
			assertThrows(IllegalArgumentException.class,()->f.service.saveSerial(f.service.get().config().version(),new SerialSettings("modbus0",9600,8,"NONE","ONE")));
		}
	}

	@Test public void delayedOldDriverUnbindCannotRemoveNewSameIdRegistration() throws Exception {
		try(var f=new Fixture()) {
			f.save("/dev/ttyS9");f.awaitOnline();var old=f.drivers.values().iterator().next();var bridge=f.bridges.get("modbus2");
			f.save("/dev/ttyS9");f.awaitOnline();old.unsetModbus(bridge);
			var test=f.service.testConnection(f.service.get().config().version());assertEquals("RUNNING",test.status().connectionTest().status());
			long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);while(!"PASSED".equals(f.service.get().status().connectionTest().status())&&System.nanoTime()<end)Thread.sleep(10);
			assertEquals("PASSED",f.service.get().status().connectionTest().status());
		}
	}

	private static final class Item {
		final Configuration config;final String pid,factory;
		volatile Hashtable<String,Object> properties=new Hashtable<>();
		Item(Configuration config,String pid,String factory){this.config=config;this.pid=pid;this.factory=factory;}
	}
	private static final class Fixture implements AutoCloseable {
		final ConfigurationAdmin cm=mock(ConfigurationAdmin.class);
		final Map<String,Item> items=new ConcurrentHashMap<>();
		final Map<String,LiveBridge> bridges=new ConcurrentHashMap<>();
		final Map<String,LonhandIoDevice> drivers=new ConcurrentHashMap<>();
		final ExecutorService delivery=Executors.newSingleThreadExecutor();
		final ScheduledExecutorService clock=Executors.newSingleThreadScheduledExecutor();
		final AtomicReference<Throwable> failure=new AtomicReference<>();
		final BmsIoModuleServiceImpl service=new BmsIoModuleServiceImpl(){
			@Override protected List<StringOption> strings(){return List.of();}
			@Override protected IoPortProvider ports(){return new IoPortProvider(cm){
				@Override protected boolean device(String path){return true;}
				@Override protected List<String> externalOwners(String path){return List.of();}
			};}
		};
		int serial;
		Fixture() throws Exception {
			when(cm.listConfigurations(any())).thenAnswer(c->{String filter=c.getArgument(0);return items.values().stream().filter(i->filter==null || (filter.contains("service.pid=")?filter.contains(i.pid):i.factory!=null&&filter.contains(i.factory))).map(i->i.config).toArray(Configuration[]::new);});
			when(cm.createFactoryConfiguration(any(),any())).thenAnswer(c->create(c.getArgument(0),"fixture-"+(serial++)));
			when(cm.getConfiguration(any(),any())).thenAnswer(c->{String pid=c.getArgument(0);return items.containsKey(pid)?items.get(pid).config:create(null,pid);});
			inject(service,"configurationAdmin",cm);var db=mock(BmsDatabase.class);inject(service,"database",db);service.activate();
			for(int i=0;i<3;i++) {var c=create("Bridge.BmsModbus.Serial","modbus"+i);var p=new Hashtable<String,Object>();p.put("id","modbus"+i);p.put("portName",List.of("/dev/ttyS1","/dev/ttyS7","/dev/ttyS9").get(i));p.put("enabled",false);p.put("baudRate",9600);p.put("databits",8);p.put("parity","NONE");p.put("stopbits","ONE");p.put("enabled",true);c.update(p);}
			drain();
			clock.scheduleWithFixedDelay(()->bridges.values().forEach(b->{
				try {b.handleEvent(new Event(EdgeEventConstants.TOPIC_CYCLE_BEFORE_PROCESS_IMAGE,Map.of()));b.handleEvent(new Event(EdgeEventConstants.TOPIC_CYCLE_AFTER_PROCESS_IMAGE,Map.of()));}
				catch(Throwable e){failure.compareAndSet(null,e);}
			}),0,25,TimeUnit.MILLISECONDS);
		}
		Configuration create(String factory,String pid) throws Exception {
			var c=mock(Configuration.class);var item=new Item(c,pid,factory);items.put(pid,item);
			when(c.getProperties()).thenAnswer(v->item.properties);when(c.getPid()).thenReturn(pid);when(c.getFactoryPid()).thenReturn(factory);
			doAnswer(v->{Dictionary<String,Object> dictionary=v.getArgument(0);var p=new Hashtable<String,Object>();for(var k=dictionary.keys();k.hasMoreElements();){String key=k.nextElement();p.put(key,dictionary.get(key));}item.properties=p;
				delivery.submit(()->{try{deliver(item,p);}catch(Throwable e){failure.compareAndSet(null,e);}});return null;
			}).when(c).update(any());
			doAnswer(v->{assertFalse("Base bridge configs must never be deleted by I/O",List.of("modbus0","modbus1","modbus2").contains(pid));items.remove(pid);delivery.submit(()->{try{retire(item);}catch(Throwable e){failure.compareAndSet(null,e);}});return null;}).when(c).delete();return c;
		}
		void deliver(Item item,Hashtable<String,Object> values) throws Exception {
			if(values.get("id") instanceof String id&&List.of("modbus0","modbus1","modbus2").contains(id)) {
				var bridge=bridges.get(item.pid);
				if(bridge==null){bridge=new LiveBridge();bridge.lifecycle("activate",item.pid,values);bridges.put(item.pid,bridge);service.addBridge(bridge);}
				else bridge.lifecycle("modified",item.pid,values);
			}else if("ioLonhand0".equals(values.get("id"))) {
				var previous=drivers.remove(item.pid);if(previous!=null)previous.deactivate();
				var bridge=bridges.get(values.get("modbus.id"));if(bridge==null)throw new IllegalStateException("Base bridge not active");
				var driver=new LonhandIoDevice();inject(driver,"configurationAdmin",cm);inject(driver,"owner",service);driver.setModbus(bridge);
				driver.activate(context(item.pid,values),proxy(IoDeviceConfig.class,values));drivers.put(item.pid,driver);
			}
		}
		void retire(Item item) {
			var driver=drivers.remove(item.pid);if(driver!=null)driver.deactivate();
			var bridge=bridges.remove(item.pid);if(bridge!=null){bridge.closeForFixture();service.removeBridge(bridge);}
		}
		void save(String port) throws Exception {
			long version=service.get().config().version();service.saveConnection(version,new Connection(true,port,254));
		}
		void drain() throws Exception {delivery.submit(()->{}).get(3,TimeUnit.SECONDS);if(failure.get()!=null)throw new AssertionError("ConfigAdmin delivery failed",failure.get());}
		void awaitOnline() throws Exception {
			drain();long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
			while(!"ONLINE".equals(service.get().status().connection())&&System.nanoTime()<end){assertNull("Lifecycle failure: "+failure.get(),failure.get());Thread.sleep(10);}
			assertEquals("Production worker failed to resume after connection Save","ONLINE",service.get().status().connection());
		}
		@Override public void close() throws Exception {clock.shutdownNow();delivery.shutdown();delivery.awaitTermination(3,TimeUnit.SECONDS);drivers.values().forEach(LonhandIoDevice::deactivate);bridges.values().forEach(LiveBridge::closeForFixture);service.deactivate();}
	}
	private static final class LiveBridge extends BridgeBmsModbusSerialImpl {
		final java.util.concurrent.atomic.AtomicInteger closes=new java.util.concurrent.atomic.AtomicInteger();
		@Override public synchronized void closeModbusConnection(){closes.incrementAndGet();super.closeModbusConnection();}
		void lifecycle(String method,String pid,Hashtable<String,Object> values) throws Exception {
			Class<?> type=Class.forName("io.openems.edge.bms.bridge.modbus.ConfigBmsSerial");var call=BridgeBmsModbusSerialImpl.class.getDeclaredMethod(method,org.osgi.service.component.ComponentContext.class,type);call.setAccessible(true);call.invoke(this,context(pid,values),proxy(type,values));
		}
		void closeForFixture(){super.deactivate();}
		@Override public synchronized ModbusTransaction getNewModbusTransaction() throws OpenemsException {
			if(!"/dev/ttyS9".equals(getPortName())||getBaudrate()!=9600)throw new OpenemsException("Fixture timeout: module remains on PORT3");
			var tx=mock(ModbusTransaction.class);var request=new AtomicReference<ModbusRequest>();
			doAnswer(c->{request.set(c.getArgument(0));return null;}).when(tx).setRequest(any());
			when(tx.getResponse()).thenAnswer(c->{ModbusResponse response=request.get() instanceof ReadCoilsRequest?new ReadCoilsResponse(4):new ReadInputDiscretesResponse(4);response.setUnitID(254);return response;});return tx;
		}
	}
	private static DummyComponentContext context(String pid,Hashtable<String,Object> values){var c=new DummyComponentContext();c.addProperty("service.pid",pid);for(var e:values.entrySet())c.addProperty(e.getKey(),e.getValue());return c;}
	@SuppressWarnings({"unchecked","rawtypes"}) private static <T>T proxy(Class<T> type,Hashtable<String,Object> values){return (T)Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},(object,method,args)->{
		Object value=values.get(method.getName().replace('_','.'));if(value==null)value=method.getDefaultValue();if(value instanceof String text&&method.getReturnType().isEnum())return Enum.valueOf((Class)method.getReturnType(),text);return value;
	});}
	private static void inject(Object object,String field,Object value)throws Exception {var f=(object instanceof BmsIoModuleServiceImpl?BmsIoModuleServiceImpl.class:object.getClass()).getDeclaredField(field);f.setAccessible(true);f.set(object,value);}
}
