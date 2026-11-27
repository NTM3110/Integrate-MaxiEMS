package io.openems.edge.bms.service.io.implement;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.osgi.service.cm.Configuration;
import org.osgi.service.cm.ConfigurationAdmin;
import io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge;
import io.openems.edge.bms.service.io.model.IoModuleModels.*;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;
import io.openems.edge.bms.service.serial.implement.SerialResourceGate;

public class BmsIoModuleServiceImplTest {
	@Test public void getIsReadOnlyAndConnectionBindsExistingBaseWithoutMutation()throws Exception {
		try(var f=new Fixture()) {
			var initial=f.service.get();assertEquals(254,initial.config().unitId());assertEquals("/dev/ttyS9",initial.config().portName());assertEquals(0,f.updates.get());
			var before=f.baseProperties();var saved=f.service.saveConnection(0,new Connection(true,"/dev/ttyS9",254));
			assertEquals(before,f.baseProperties());assertEquals(1,saved.config().version());assertEquals(1,f.factoryCreates.get());
			var device=f.device();assertEquals("modbus2",device.props.get("modbus.id"));assertEquals("BMS.IoModule.Device",device.factory);
			assertFalse(f.items.values().stream().anyMatch(i->"modbusIo0".equals(i.props.get("id"))));
		}
	}
	@Test public void portSwitchChangesOnlyDeviceBindingAndPreservesBaseInstances()throws Exception {
		try(var f=new Fixture()) {
			var before=f.baseProperties();f.service.saveConnection(0,new Connection(true,"/dev/ttyS9",254));f.service.saveConnection(1,new Connection(true,"/dev/ttyS1",254));f.service.saveConnection(2,new Connection(true,"/dev/ttyS9",254));
			assertEquals("modbus2",f.device().props.get("modbus.id"));assertEquals(before,f.baseProperties());
			for(var b:f.bases.values()){verify(b,never()).setStartStop(any());}
		}
	}
	@Test public void controlSaveKeepsOldEpochReadbackAndNeverRecreatesDriver()throws Exception {
		try(var f=new Fixture()) {
			f.service.saveConnection(0,new Connection(true,"/dev/ttyS9",254));var device=f.device().configuration;var runtime=f.service.runtime();runtime.read(1,true,new boolean[]{true,false,false,false});runtime.read(1,false,new boolean[4]);
			for(int n=0;n<10;n++) {
				var state=f.service.get();var saved=f.service.saveControl(state.config().version(),n%2==0?Mode.MANUAL_TEST:Mode.AUTO,state.status().modeVersion(),List.of(new Slot("str1",List.of("LOW_SOC")),new Slot(null,List.of())));
				assertEquals("ONLINE",saved.status().connection());assertSame(device,f.device().configuration);runtime.read(1,true,new boolean[]{true,false,false,false});runtime.read(1,false,new boolean[4]);
			}
			f.service.deactivate();f.service.activate();runtime.read(1,true,new boolean[4]);runtime.read(1,false,new boolean[4]);assertEquals("ONLINE",runtime.status().connection());assertEquals(Mode.AUTO,runtime.status().mode());
		}
	}
	@Test public void manualIgnoresUnavailableMappingsAndStaleModeCannotSave()throws Exception {
		try(var f=new Fixture()) {
			f.service.saveConnection(0,new Connection(true,"/dev/ttyS9",254));f.strings=List.of();var e=f.service.get();
			var saved=f.service.saveControl(1,Mode.MANUAL_TEST,e.status().modeVersion(),List.of(new Slot("str999",List.of("LOW_SOC")),new Slot(null,List.of())));
			assertEquals("MANUAL",saved.status().outputs().get(0).sourceState());assertEquals("str999",saved.config().slots().get(0).stringKey());int updates=f.updates.get();
			assertThrows(IllegalStateException.class,()->f.service.saveControl(2,Mode.AUTO,e.status().modeVersion(),saved.config().slots()));assertEquals(updates,f.updates.get());
			assertThrows(IllegalArgumentException.class,()->f.service.saveControl(2,Mode.AUTO,saved.status().modeVersion(),saved.config().slots()));
		}
	}
	@Test public void disabledControlSaveDoesNotCreateTransportAndCanonicalFormatIsTruthful()throws Exception {
		try(var f=new Fixture()) {
			f.items.get("modbus2").props.put("baudRate",115200);f.items.get("modbus2").props.put("databits",7);f.items.get("modbus2").props.put("parity","MARK");f.items.get("modbus2").props.put("stopbits","ONE_POINT_FIVE");
			var e=f.service.get();assertEquals(115200,e.config().baudRate());assertEquals(7,e.config().dataBits());assertTrue(e.status().lastError().contains("unsupported"));
			int updates=f.updates.get();assertThrows(IllegalArgumentException.class,()->f.service.saveConnection(0,new Connection(true,"/dev/ttyS9",1)));assertEquals(updates,f.updates.get());
			f.service.saveControl(0,Mode.AUTO,e.status().modeVersion(),e.config().slots());assertEquals(0,f.factoryCreates.get());
		}
	}
	@Test public void unavailableOrBatteryOwnedPortRejectedBeforeMutation()throws Exception {
		try(var f=new Fixture()) {
			var ta=f.create("BMS.Huasu.TA","battery");var p=new Hashtable<String,Object>();p.put("id","bmsHuasuTa-str1-cell1");p.put("enabled",false);p.put("modbusId","modbus2");ta.update(p);int updates=f.updates.get();
			assertThrows(IllegalStateException.class,()->f.service.saveConnection(0,new Connection(true,"/dev/ttyS9",254)));assertEquals(updates,f.updates.get());assertEquals(0,f.factoryCreates.get());
		}
	}
	@Test public void legacyOwnedBridgeCleanupRestoresBaseThenBindsWithoutBaseRecreation()throws Exception {
		try(var f=new Fixture()) {
			var base=f.items.get("modbus2");base.props.put("enabled",false);base.props.put(IoPortProvider.RESERVED,"ioLonhand0");base.props.put(IoPortProvider.PREVIOUS_ENABLED,true);base.props.put(IoPortProvider.PREVIOUS_STOPPED,false);
			f.legacyBridge();f.items.get("legacy").props.put("baudRate",19200);f.items.get("legacy").props.put("databits",8);f.items.get("legacy").props.put("parity","EVEN");f.items.get("legacy").props.put("stopbits","TWO");var migrated=f.service.saveConnection(0,new Connection(true,"/dev/ttyS9",254));assertEquals(19200,migrated.config().baudRate());assertEquals("EVEN",migrated.config().parity());assertEquals(19200,base.props.get("baudRate"));
			assertEquals(true,base.props.get("enabled"));assertFalse(base.props.containsKey(IoPortProvider.RESERVED));assertFalse(f.items.containsKey("legacy"));assertEquals("modbus2",f.device().props.get("modbus.id"));
			assertEquals(1,f.factoryCreates.get());assertSame(base,f.items.get("modbus2"));
		}
	}
	@Test public void trulyDisabledAndUnknownLegacyOwnershipAreNotTakenOver()throws Exception {
		try(var f=new Fixture()) {
			f.items.get("modbus2").props.put("enabled",false);assertThrows(IllegalStateException.class,()->f.service.saveConnection(0,new Connection(true,"/dev/ttyS9",254)));assertEquals(0,f.updates.get());
			f.items.get("modbus2").props.put("enabled",true);f.legacyBridge();f.items.get("legacy").props.put(BmsIoModuleServiceImpl.OWNER,"foreign");int updates=f.updates.get();
			assertThrows(IllegalStateException.class,()->f.service.saveConnection(0,new Connection(true,"/dev/ttyS9",254)));assertEquals(updates,f.updates.get());assertTrue(f.items.containsKey("legacy"));
		}
	}
	@Test public void failedPersistenceRestoresFactoryUnderNewPidAndFailedRollbackSuspends()throws Exception {
		try(var f=new Fixture()) {
			f.service.saveConnection(0,new Connection(true,"/dev/ttyS9",254));String original=f.device().pid;var r=f.service.runtime();r.mode(Mode.MANUAL_TEST,r.status().modeVersion());
			f.failSettings=true;assertThrows(Exception.class,()->f.service.saveConnection(1,new Connection(true,"/dev/ttyS1",254)));
			assertEquals(1,r.config().version());assertEquals(Mode.MANUAL_TEST,r.status().mode());assertEquals("modbus2",f.device().props.get("modbus.id"));assertNotEquals(original,f.device().pid);
			assertEquals(io.openems.common.utils.ConfigUtils.generateReferenceTargetFilter(f.device().pid,"modbus2"),f.device().props.get("Modbus.target"));
			var settings=f.items.get(BmsIoModuleServiceImpl.SETTINGS);doThrow(new java.io.IOException("Cannot save or restore")).when(settings.configuration).update(any());
			assertThrows(java.io.IOException.class,()->f.service.saveControl(1,Mode.AUTO,r.status().modeVersion(),r.config().slots()));assertFalse(r.epoch(1));assertTrue(r.status().lastError().contains("rollback failed"));
		}
	}
	@Test public void diagnosticUsesSelectedBaseWorkerAndReportsMissingDriver()throws Exception {
		try(var f=new Fixture()) {
			f.service.saveConnection(0,new Connection(true,"/dev/ttyS9",254));assertEquals("FAILED",f.service.testConnection(1).status().connectionTest().status());
			f.service.driverStarted();assertEquals("RUNNING",f.service.testConnection(1).status().connectionTest().status());verify(f.bases.get("modbus2")).retryModbusCommunication("ioLonhand0");
			f.service.runtime().read(1,true,new boolean[4]);f.service.runtime().read(1,false,new boolean[4]);assertEquals("PASSED",f.service.get().status().connectionTest().status());f.service.driverStopped();
		}
	}
	@Test public void ioRoleIsRecognizedBySharedOwnershipGate()throws Exception {
		try(var f=new Fixture()) {
			f.service.saveConnection(0,new Connection(true,"/dev/ttyS9",254));assertTrue(SerialResourceGate.ioAssigned(f.cm,"modbus2"));assertFalse(SerialResourceGate.ioAssigned(f.cm,"modbus0"));
			f.service.saveConnection(1,new Connection(false,"/dev/ttyS9",254));assertFalse(SerialResourceGate.ioAssigned(f.cm,"modbus2"));
		}
	}
	static final class Item {final Configuration configuration;final String factory,pid;Hashtable<String,Object> props=new Hashtable<>();Item(Configuration c,String factory,String pid){this.configuration=c;this.factory=factory;this.pid=pid;}}
	static final class Fixture implements AutoCloseable {
		final ConfigurationAdmin cm=mock(ConfigurationAdmin.class);final Map<String,Item> items=new LinkedHashMap<>();final Map<String,BmsModbusBatchBridge> bases=new HashMap<>();final AtomicInteger updates=new AtomicInteger(),factoryCreates=new AtomicInteger();int sequence;boolean failSettings;
		List<StringOption> strings=List.of(new StringOption("str1","One"));
		final BmsIoModuleServiceImpl service=new BmsIoModuleServiceImpl(){
			@Override protected List<StringOption> strings(){return strings;}
			@Override protected IoPortProvider ports(){return new IoPortProvider(cm){@Override protected boolean device(String path){return true;}@Override protected List<String> externalOwners(String path){return List.of();}};}
		};
		Fixture()throws Exception {
			when(cm.listConfigurations(any())).thenAnswer(call->{String filter=call.getArgument(0);return items.values().stream().filter(i->filter==null||(filter.contains("service.pid=")?filter.contains(i.pid):i.factory!=null&&filter.contains(i.factory))).map(i->i.configuration).toArray(Configuration[]::new);});
			when(cm.createFactoryConfiguration(any(),any())).thenAnswer(c->{factoryCreates.incrementAndGet();return create(c.getArgument(0),"factory-"+(sequence++));});
			when(cm.getConfiguration(any(),any())).thenAnswer(c->{String pid=c.getArgument(0);return items.containsKey(pid)?items.get(pid).configuration:create(null,pid);});
			inject(service,"configurationAdmin",cm);inject(service,"database",mock(BmsDatabase.class));service.activate();
			for(int i=0;i<3;i++){String id="modbus"+i;create("Bridge.BmsModbus.Serial",id);var p=items.get(id).props;p.put("id",id);p.put("portName",List.of("/dev/ttyS1","/dev/ttyS7","/dev/ttyS9").get(i));p.put("enabled",true);var b=mock(BmsModbusBatchBridge.class);when(b.id()).thenReturn(id);bases.put(id,b);service.addBridge(b);}
		}
		Configuration create(String factory,String pid)throws Exception {
			var c=mock(Configuration.class);var item=new Item(c,factory,pid);items.put(pid,item);when(c.getProperties()).thenAnswer(call->item.props);when(c.getFactoryPid()).thenReturn(factory);when(c.getPid()).thenReturn(pid);
			doAnswer(call->{updates.incrementAndGet();if(failSettings&&factory==null){failSettings=false;throw new java.io.IOException("Settings write failed");}Dictionary<String,Object> values=call.getArgument(0);var p=new Hashtable<String,Object>();for(var keys=values.keys();keys.hasMoreElements();){String key=keys.nextElement();p.put(key,values.get(key));}item.props=p;return null;}).when(c).update(any());
			doAnswer(call->{items.remove(pid);return null;}).when(c).delete();return c;
		}
		void legacyBridge()throws Exception {create("Bridge.Modbus.Serial","legacy");var p=items.get("legacy").props;p.put("id","modbusIo0");p.put("portName","/dev/ttyS9");p.put("enabled",true);p.put(BmsIoModuleServiceImpl.OWNER,"ioLonhand0");}
		Item device(){return items.values().stream().filter(i->"ioLonhand0".equals(i.props.get("id"))).findFirst().orElseThrow();}
		Map<String,Hashtable<String,Object>> baseProperties(){var out=new HashMap<String,Hashtable<String,Object>>();for(String id:bases.keySet())out.put(id,new Hashtable<>(items.get(id).props));return out;}
		@Override public void close(){service.deactivate();}
	}
	private static void inject(Object o,String name,Object value)throws Exception{var f=BmsIoModuleServiceImpl.class.getDeclaredField(name);f.setAccessible(true);f.set(o,value);}
}
