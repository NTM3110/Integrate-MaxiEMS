package io.openems.edge.bms.service.io.implement;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.osgi.service.cm.Configuration;
import org.osgi.service.cm.ConfigurationAdmin;
import org.osgi.service.component.annotations.*;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import io.openems.edge.bms.service.io.contracts.BmsIoModuleService;
import io.openems.edge.bms.service.io.model.IoModuleModels;
import io.openems.edge.bms.service.io.model.IoModuleModels.*;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;
import io.openems.edge.bms.service.alarms.implement.persistence.MonitoringAlarmStore;
import io.openems.edge.bms.service.monitoring.contracts.BmsMonitoringSnapshotProvider;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot;
import io.openems.edge.bms.service.serial.implement.SerialResourceGate;
import io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge;
import io.openems.edge.bridge.modbus.api.BridgeModbusSerial;
import io.openems.edge.common.startstop.StartStop;

/** Owns the I/O protocol/configuration, never the existing BMS bridge or its physical port. */
@Component(name="io.openems.edge.bms.service.io.BmsIoModuleService",immediate=true,service={BmsIoModuleService.class,BmsIoModuleServiceImpl.class})
public class BmsIoModuleServiceImpl implements BmsIoModuleService {
	static final String SETTINGS="io.openems.edge.bms.service.io.settings";
	static final String BRIDGE_ID="modbusIo0",DEVICE_ID="ioLonhand0",OWNER="maxiems.ioModuleOwner";
	static final String DEVICE_FACTORY="BMS.IoModule.Device",BRIDGE_FACTORY="Bridge.Modbus.Serial";
	private static final Gson JSON=new GsonBuilder().serializeNulls().create();
	@Reference private ConfigurationAdmin configurationAdmin;
	@Reference private BmsDatabase database;
	private final IoRuntime runtime=new IoRuntime();
	private final CopyOnWriteArrayList<BmsMonitoringSnapshotProvider> providers=new CopyOnWriteArrayList<>();
	private final CopyOnWriteArrayList<BridgeModbusSerial> bridgeRuntimes=new CopyOnWriteArrayList<>();
	private final AtomicInteger activeDrivers=new AtomicInteger();
	private ScheduledExecutorService executor;
	@Reference(service=BmsMonitoringSnapshotProvider.class,cardinality=ReferenceCardinality.MULTIPLE,policy=ReferencePolicy.DYNAMIC)
	protected void addProvider(BmsMonitoringSnapshotProvider value){providers.addIfAbsent(value);}
	protected void removeProvider(BmsMonitoringSnapshotProvider value){providers.remove(value);}
	@Reference(service=BridgeModbusSerial.class,cardinality=ReferenceCardinality.MULTIPLE,policy=ReferencePolicy.DYNAMIC)
	protected void addBridge(BridgeModbusSerial value){bridgeRuntimes.addIfAbsent(value);}
	protected void removeBridge(BridgeModbusSerial value){bridgeRuntimes.remove(value);}
	IoRuntime runtime(){return runtime;}
	void driverStarted(){activeDrivers.incrementAndGet();}
	void driverStopped(){activeDrivers.decrementAndGet();}
	@Activate protected void activate()throws Exception {
		runtime.portValidator(c->{ports().requireLease(c.portName());});
		var settings=findSettings();Config c=Config.defaults();String invalid=null;long transport=0;
		try {
			if(settings!=null)c=Objects.requireNonNull(JSON.fromJson(text(settings.getProperties(),"configJson"),Config.class));
			transport=c.version();String saved=settings==null?"":text(settings.getProperties(),"transportVersion");
			if(!saved.isBlank()){transport=Long.parseLong(saved);if(transport<0||transport>c.version())throw new IllegalArgumentException();}
		}catch(RuntimeException e){invalid="Saved I/O configuration is invalid; output control is suspended";transport=c.version();}
		runtime.configure(c,transport);if(invalid!=null)runtime.suspend(invalid);
		executor=Executors.newSingleThreadScheduledExecutor(r->{var t=new Thread(r,"bms-io-alarm-source");t.setDaemon(true);return t;});
		executor.scheduleWithFixedDelay(this::refreshSources,0,1,TimeUnit.SECONDS);
	}
	@Deactivate protected void deactivate(){if(executor!=null)executor.shutdownNow();runtime.configure(Config.defaults());}
	@Override public Envelope get()throws Exception {synchronized(SerialResourceGate.LOCK){return snapshot();}}
	private Envelope snapshot()throws Exception {
		var c=runtime.config();var strings=strings();
		if(c.version()==0)c=new Config(0,false,ports().defaultPort(),9600,8,"NONE","ONE",254,c.slots());
		c=ports().canonical(c);var status=runtime.status();
		if(!c.enabled()&&!IoModuleModels.supportsIoFormat(c.baudRate(),c.dataBits(),c.parity(),c.stopBits()))status=new Status(status.mode(),status.modeVersion(),status.connection(),status.sourceReady(),status.lastReadAt(),"Selected PORT format is unsupported by I/O. Configure it in Serial & TCP before enabling I/O.",status.inputs(),status.outputs(),status.connectionTest());
		return new Envelope(c,status,ports().list(c.portName()),strings,IoModuleModels.DATA_ALARMS);
	}
	private void requireVersion(long expected){if(expected!=runtime.config().version())throw new IllegalStateException("I/O configuration has changed; refresh and try again");}
	private void validateSlots(Config c,Mode mode)throws Exception {
		if(!c.enabled()||mode==Mode.MANUAL_TEST)return;var keys=strings().stream().map(StringOption::stringKey).toList();
		for(var slot:c.slots())if(slot.stringKey()!=null&&!keys.contains(slot.stringKey()))throw new IllegalArgumentException("Selected string is unavailable");
	}
	@Override public Envelope save(long version,Config requested)throws Exception {return saveLegacy(version,requested,null,null);}
	@Override public Envelope save(long version,Config requested,Mode mode,long modeVersion)throws Exception {if(mode==null)throw new IllegalArgumentException("I/O mode is required");return saveLegacy(version,requested,mode,modeVersion);}
	private Envelope saveLegacy(long version,Config requested,Mode mode,Long modeVersion)throws Exception {
		synchronized(SerialResourceGate.LOCK) {
			requireVersion(version);if(modeVersion!=null)runtime.requireModeVersion(modeVersion);Mode target=mode==null?runtime.status().mode():mode;
			if(mode==Mode.MANUAL_TEST&&!requested.enabled())throw new IllegalArgumentException("Manual Test requires an enabled I/O module");
			var next=ports().canonical(requested).withVersion(Math.addExact(version,1));validateSlots(next,target);
			if(sameConnection(runtime.config(),next)&&managed(DEVICE_FACTORY,DEVICE_ID)!=null)return saveControlState(next,target);
			return applyConnection(next,target,null);
		}
	}
	@Override public Envelope saveConnection(long version,Connection requested)throws Exception {
		synchronized(SerialResourceGate.LOCK) {
			requireVersion(version);var old=runtime.config();var c=new Config(Math.addExact(version,1),requested.enabled(),requested.portName(),9600,8,"NONE","ONE",requested.unitId(),old.slots());
			return applyConnection(ports().canonical(c),runtime.status().mode(),null);
		}
	}
	@Override public Envelope saveControl(long version,Mode mode,long modeVersion,List<Slot> slots)throws Exception {
		synchronized(SerialResourceGate.LOCK) {
			requireVersion(version);runtime.requireModeVersion(modeVersion);var old=runtime.config();if(mode==null||mode==Mode.MANUAL_TEST&&!old.enabled())throw new IllegalArgumentException("Manual Test requires an enabled I/O module");
			var c=new Config(Math.addExact(version,1),old.enabled(),old.portName(),old.baudRate(),old.dataBits(),old.parity(),old.stopBits(),old.unitId(),slots);validateSlots(c,mode);return saveControlState(c,mode);
		}
	}
	private Envelope saveControlState(Config c,Mode mode)throws Exception {
		var settings=findSettings();boolean created=settings==null;if(created)settings=configurationAdmin.getConfiguration(SETTINGS,"?");var previous=copy(settings.getProperties());
		var properties=copy(previous);properties.put("configJson",JSON.toJson(c));properties.put("transportVersion",runtime.transportVersion());
		try{settings.update(properties);}catch(Exception e){try{if(created)settings.delete();else settings.update(previous);}catch(Exception rollback){runtime.suspend("I/O configuration rollback failed; output control is suspended");if(e!=rollback)e.addSuppressed(rollback);}throw e;}
		runtime.mapping(c,mode);refreshSources();return get();
	}
	@Override public Envelope saveSerial(long version,SerialSettings settings)throws Exception {
		synchronized(SerialResourceGate.LOCK) {
			requireVersion(version);var old=runtime.config();if(!old.enabled())throw new IllegalStateException("I/O must be enabled on the selected PORT");
			var base=ports().selected(old.portName());if(!base.id().equals(settings.portId()))throw new IllegalArgumentException("Only the selected I/O PORT can be configured");
			var c=new Config(Math.addExact(version,1),true,old.portName(),settings.baudRate(),settings.dataBits(),settings.parity(),settings.stopBits(),old.unitId(),old.slots());return applyConnection(c,runtime.status().mode(),settings);
		}
	}
	private Envelope applyConnection(Config next,Mode mode,SerialSettings serial)throws Exception {
		var old=runtime.config();Mode oldMode=runtime.status().mode();long oldTransport=runtime.transportVersion();
		if(next.enabled()){ports().requireAvailable(next.portName(),true);}
		var currentDevice=managed(DEVICE_FACTORY,DEVICE_ID);managed(BRIDGE_FACTORY,BRIDGE_ID);
		for(var port:ports().onboardPorts())if(port.configuration()!=null&&DEVICE_ID.equals(text(port.configuration().getProperties(),IoPortProvider.RESERVED)))ports().requireAvailable(port.path(),true);
		var snapshots=new ArrayList<ConfigSnapshot>();
		try {
			runtime.stage(next);var device=currentDevice;if(device!=null)retire(device,snapshots);
			awaitDriversStopped();cleanupLegacy(snapshots);
			if(serial==null) {next=ports().canonical(next);runtime.stage(next);}
			var selected=ports().selected(next.portName());
			if(next.enabled()) {ports().requireLease(next.portName());var bridge=liveBase(selected.id());if(bridge.isStopped())throw new IllegalStateException("Start the selected Modbus bridge before connecting I/O");}
			if(serial!=null) {
				var base=selected.configuration();if(base==null)throw new IllegalStateException("Selected BMS bridge is missing");snapshots.add(snapshot(base,false));
				var p=copy(base.getProperties());p.put("baudRate",next.baudRate());p.put("databits",next.dataBits());p.put("parity",next.parity());p.put("stopbits",next.stopBits());base.update(p);
			}
			device=configurationAdmin.createFactoryConfiguration(DEVICE_FACTORY,"?");snapshots.add(snapshot(device,true));var p=new Hashtable<String,Object>();
			p.put("id",DEVICE_ID);p.put("alias","Lonhand LH-IO404-485");p.put(OWNER,DEVICE_ID);p.put("enabled",next.enabled());p.put("modbus.id",selected.id());p.put("unitId",next.unitId());p.put("configVersion",next.version());
			p.put("Modbus.target",io.openems.common.utils.ConfigUtils.generateReferenceTargetFilter(device.getPid(),selected.id()));device.update(p);
			var settings=findSettings();boolean created=settings==null;if(created)settings=configurationAdmin.getConfiguration(SETTINGS,"?");snapshots.add(snapshot(settings,created));
			var values=copy(settings.getProperties());values.put("configJson",JSON.toJson(next));values.put("transportVersion",next.version());settings.update(values);
			runtime.commit(next.version());if(runtime.status().mode()!=mode)runtime.mapping(next,mode);
		}catch(Exception e){rollback(snapshots,old,oldMode,oldTransport,e);throw e;}
		refreshSources();return get();
	}
	private void cleanupLegacy(List<ConfigSnapshot> snapshots)throws Exception {
		var legacy=managed(BRIDGE_FACTORY,BRIDGE_ID);var legacyFormat=legacy==null?null:copy(legacy.getProperties());if(legacy!=null) {
			var live=bridgeRuntimes.stream().filter(b->BRIDGE_ID.equals(b.id())).toList();for(var b:live)b.setStartStop(StartStop.STOP);retire(legacy,snapshots);
			long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);while(live.stream().anyMatch(bridgeRuntimes::contains)&&System.nanoTime()<end)Thread.sleep(10);
			if(live.stream().anyMatch(bridgeRuntimes::contains))throw new IllegalStateException("Legacy I/O serial bridge did not stop/unbind");
		}
		for(var port:ports().onboardPorts()) {
			var base=port.configuration();if(base==null||!DEVICE_ID.equals(text(base.getProperties(),IoPortProvider.RESERVED)))continue;
			var p=copy(base.getProperties());if(!p.containsKey(IoPortProvider.PREVIOUS_ENABLED)||!p.containsKey(IoPortProvider.PREVIOUS_STOPPED))throw new IllegalStateException("Legacy I/O reservation has no prior bridge state");
			snapshots.add(snapshot(base,false));boolean stopped=Boolean.parseBoolean(text(p,IoPortProvider.PREVIOUS_STOPPED));p.put("enabled",Boolean.parseBoolean(text(p,IoPortProvider.PREVIOUS_ENABLED)));
			if(legacyFormat!=null&&io.openems.edge.bms.service.serial.implement.SerialResourceGate.samePort(port.path(),text(legacyFormat,"portName"))) {
				for(String key:List.of("baudRate","databits","parity","stopbits"))if(legacyFormat.get(key)!=null)p.put(key,legacyFormat.get(key));
			}
			p.remove(IoPortProvider.RESERVED);p.remove(IoPortProvider.PREVIOUS_ENABLED);p.remove(IoPortProvider.PREVIOUS_STOPPED);base.update(p);restoreRuntime(base,stopped);
		}
	}
	private void rollback(List<ConfigSnapshot> snapshots,Config old,Mode mode,long transport,Exception failure) {
		runtime.rollback(old,mode,transport);boolean failed=false;
		for(int i=snapshots.size()-1;i>=0;i--)if(snapshots.get(i).created())try{snapshots.get(i).configuration().delete();}catch(Exception e){if(e!=failure)failure.addSuppressed(e);failed=true;}
		try{awaitDriversStopped();}catch(Exception e){if(e!=failure)failure.addSuppressed(e);failed=true;}
		if(!failed)for(int i=snapshots.size()-1;i>=0;i--) {
			var state=snapshots.get(i);if(state.created())continue;
			try{if(state.retiredFactory()!=null)restoreRetired(state);else {state.configuration().update(state.properties());if(state.stopped()!=null)restoreRuntime(state.configuration(),state.stopped());}}
			catch(Exception e){if(e!=failure)failure.addSuppressed(e);failed=true;}
		}
		if(failed)runtime.suspend("I/O configuration rollback failed; output control is suspended");else runtime.commit(old.version());
	}
	private void awaitDriversStopped()throws Exception {long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);while(activeDrivers.get()>0&&System.nanoTime()<end)Thread.sleep(10);if(activeDrivers.get()>0)throw new IllegalStateException("Previous I/O protocol did not stop/unregister");}
	private BridgeModbusSerial liveBase(String id){var matches=bridgeRuntimes.stream().filter(b->id.equals(b.id())&&b instanceof BmsModbusBatchBridge).toList();if(matches.size()!=1)throw new IllegalStateException("No single active BMS serial bridge for "+id);return matches.get(0);}
	@Override public Envelope testConnection(long version)throws Exception {
		synchronized(SerialResourceGate.LOCK) {
			runtime.beginConnectionTest(version);try{runtime.validatePort();runtime.testLog("LEASE","Selected BMS bridge is available for its exclusive I/O role.");
				if(activeDrivers.get()!=1)throw new IllegalStateException("No single active I/O auxiliary protocol is registered (count "+activeDrivers.get()+").");
				var bridge=liveBase(ports().selected(runtime.config().portName()).id());if(bridge.isStopped())throw new IllegalStateException("Selected BMS bridge is stopped");bridge.retryModbusCommunication(DEVICE_ID);runtime.testLog("QUEUED","Requested fresh FC01/FC02 reads on the existing BMS port worker.");
			}catch(Exception e){runtime.testFailure(runtime.transportVersion(),e);}return get();
		}
	}
	@Override public Envelope setMode(Mode mode,long version)throws Exception {synchronized(SerialResourceGate.LOCK){runtime.mode(mode,version);refreshSources();return get();}}
	@Override public Envelope setOutput(int channel,boolean value,long version)throws Exception {synchronized(SerialResourceGate.LOCK){runtime.manual(channel,value,version);return get();}}
	private static boolean sameConnection(Config a,Config b){return a.enabled()==b.enabled()&&a.portName().equals(b.portName())&&a.unitId()==b.unitId()&&a.baudRate()==b.baudRate()&&a.dataBits()==b.dataBits()&&a.parity().equals(b.parity())&&a.stopBits().equals(b.stopBits());}
	private void refreshSources() {
		runtime.expireConnectionTest();Config c=runtime.config();if(!c.enabled())return;
		if(runtime.status().mode()==Mode.MANUAL_TEST) {
			runtime.sources(c.version(),new Boolean[4],new String[]{"MANUAL","MANUAL","MANUAL","MANUAL"},List.of(List.of(),List.of(),List.of(),List.of()),true,null);return;
		}
		Boolean[] targets=new Boolean[4];String[] states={"UNKNOWN","UNKNOWN","UNKNOWN","UNKNOWN"};
		var active=new ArrayList<List<String>>(List.of(List.of(),List.of(),List.of(),List.of()));boolean ready=true;String failure=null;
		try {
			if(!database.isAvailable()) throw new IllegalStateException("Alarm database is unavailable");
			var store=new MonitoringAlarmStore(database);
			for(int slotIndex=0;slotIndex<2;slotIndex++) {
				var slot=c.slots().get(slotIndex);int i=slotIndex*2;
				if(slot.stringKey()==null) {targets[i]=false;targets[i+1]=false;states[i]="UNASSIGNED";states[i+1]="UNASSIGNED";continue;}
				var matching=providers.stream().filter(p->slot.stringKey().equals(p.stringKey())).toList();
				var frame=matching.size()==1?matching.get(0).latestFrame():null;
				boolean source=frame!=null&&slot.stringKey().equals(frame.stringKey())&&!BmsMonitoringSnapshot.NO_SOURCE_GENERATION.equals(frame.snapshotGeneration());
				var value=store.ioOutputSource(slot.stringKey(),slot.alarms(),source?frame.publicationGeneration():null,source?frame.publicationRevision():-1,java.time.Instant.now(),matching.size()==1?matching.get(0).snapshotFreshnessSeconds():60);
				if(!value.configured()) {targets[i]=false;targets[i+1]=false;states[i]="UNASSIGNED";states[i+1]="UNASSIGNED";continue;}
				if(!value.known() || frame==null || frame.capturedAt()==null
						|| (!value.sensorActive() && frame.capturedAt().isBefore(java.time.Instant.now().minusSeconds(matching.get(0).snapshotFreshnessSeconds())))) {ready=false;continue;}
				targets[i]=value.dataActive();targets[i+1]=value.sensorActive();
				states[i]=value.dataActive()?"ACTIVE":"INACTIVE";states[i+1]=value.sensorActive()?"ACTIVE":"INACTIVE";
				active.set(i,value.activeDataAlarms());active.set(i+1,value.sensorActive()?List.of("SENSOR_MODULE_FAILURE"):List.of());
			}
		}catch(Exception e) {ready=false;targets=new Boolean[4];states=new String[]{"UNKNOWN","UNKNOWN","UNKNOWN","UNKNOWN"};failure="Alarm source unavailable: "+IoRuntime.safe(e);}
		runtime.sources(c.version(),targets,states,active,ready,failure);
	}
	protected List<StringOption> strings() throws Exception {
		if(!database.isAvailable())return List.of();
		try(var c=database.getConnection();var q=c.prepareStatement(database.usesR3Schema()?
				"SELECT s.string_key,v.display_name FROM bms.battery_string s JOIN bms.battery_string_config_version v ON (v.string_id,v.id)=(s.id,s.current_config_version_id) WHERE s.config_present ORDER BY s.string_key":
				"SELECT string_key,display_name FROM bms.bms_string ORDER BY string_key");var rows=q.executeQuery()) {
			var result=new ArrayList<StringOption>();while(rows.next()) result.add(new StringOption(rows.getString(1),rows.getString(2)));return List.copyOf(result);
		}catch(java.sql.SQLException e) {return List.of();}
	}
	protected IoPortProvider ports() { return new IoPortProvider(configurationAdmin); }

	private record ConfigSnapshot(Configuration configuration,Dictionary<String,Object> properties,boolean created,String retiredFactory,Boolean stopped) {}
	private ConfigSnapshot snapshot(Configuration c,boolean created){Boolean stopped=null;if("Bridge.BmsModbus.Serial".equals(c.getFactoryPid()))for(var b:bridgeRuntimes)if(b.id().equals(text(c.getProperties(),"id")))stopped=b.isStopped();return new ConfigSnapshot(c,copy(c.getProperties()),created,null,stopped);}
	private void retire(Configuration c,List<ConfigSnapshot> snapshots)throws Exception {snapshots.add(new ConfigSnapshot(c,copy(c.getProperties()),false,c.getFactoryPid(),null));c.delete();}
	private void restoreRetired(ConfigSnapshot state)throws Exception {
		var p=copy(state.properties());String id=text(p,"id");var c=managed(state.retiredFactory(),id);if(c==null)c=configurationAdmin.createFactoryConfiguration(state.retiredFactory(),"?");
		p.remove("service.pid");p.remove("service.factoryPid");p.remove("service.bundleLocation");
		if(DEVICE_FACTORY.equals(state.retiredFactory()))p.put("Modbus.target",io.openems.common.utils.ConfigUtils.generateReferenceTargetFilter(c.getPid(),text(p,"modbus.id")));c.update(p);
	}
	private Configuration findSettings()throws Exception {var all=configurationAdmin.listConfigurations("(service.pid="+SETTINGS+")");return all==null||all.length==0?null:all[0];}
	private Configuration managed(String factory,String id)throws Exception {var all=configurationAdmin.listConfigurations("(service.factoryPid="+factory+")");Configuration found=null;if(all!=null)for(var c:all)if(id.equals(text(c.getProperties(),"id"))){if(found!=null||!DEVICE_ID.equals(text(c.getProperties(),OWNER)))throw new IllegalStateException("I/O component ID is already owned");found=c;}return found;}
	protected void restoreRuntime(Configuration base,boolean stopped)throws Exception {String id=text(base.getProperties(),"id");for(var b:bridgeRuntimes)if(id.equals(b.id()))b.setStartStop(stopped?StartStop.STOP:StartStop.START);}
	private static Hashtable<String,Object> copy(Dictionary<String,Object> p){var out=new Hashtable<String,Object>();if(p!=null)for(var keys=p.keys();keys.hasMoreElements();){String k=keys.nextElement();out.put(k,p.get(k));}return out;}
	private static String text(Dictionary<String,Object> p,String key){return IoPortProvider.text(p,key);}
}
