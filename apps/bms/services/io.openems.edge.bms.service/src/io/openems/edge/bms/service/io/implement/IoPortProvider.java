package io.openems.edge.bms.service.io.implement;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.osgi.service.cm.Configuration;
import org.osgi.service.cm.ConfigurationAdmin;
import io.openems.edge.bms.service.io.model.IoModuleModels.*;
import io.openems.edge.bms.service.serial.implement.SerialResourceGate;

/** Canonical onboard BMS bridges; each existing worker has an exclusive Battery or I/O role. */
class IoPortProvider {
	static final String RESERVED="maxiems.ioModuleReservedBy", PREVIOUS_ENABLED="maxiems.ioModulePreviousEnabled",PREVIOUS_STOPPED="maxiems.ioModulePreviousStopped";
	private final ConfigurationAdmin cm;
	record OnboardPort(String id,String label,String path,Configuration configuration) {}
	IoPortProvider(ConfigurationAdmin cm){this.cm=cm;}
	List<OnboardPort> onboardPorts()throws Exception {
		var all=cm.listConfigurations(null);var result=new ArrayList<OnboardPort>();
		for(int i=0;i<3;i++) {
			String id="modbus"+i;Configuration found=null;
			if(all!=null)for(var c:all)if(List.of("Bridge.BmsModbus.Serial","Bridge.Modbus.Serial").contains(Objects.toString(c.getFactoryPid(),""))&&id.equals(text(c.getProperties(),"id"))){if(found!=null)throw new IllegalStateException("Duplicate onboard bridge "+id);found=c;}
			String path=found==null?"":text(found.getProperties(),"portName");if(path.isBlank())path=List.of("/dev/ttyS1","/dev/ttyS7","/dev/ttyS9").get(i);
			result.add(new OnboardPort(id,"PORT"+(i+1),path,found));
		}return List.copyOf(result);
	}
	String defaultPort()throws Exception{return onboardPorts().get(2).path();}
	OnboardPort selected(String path)throws Exception{return onboardPorts().stream().filter(p->SerialResourceGate.samePort(p.path(),path)).findFirst().orElseThrow(()->new IllegalArgumentException("Select PORT1, PORT2 or PORT3"));}
	protected boolean device(String path){try{return path.startsWith("/dev/")&&((Integer)Files.getAttribute(Path.of(path),"unix:mode")&0170000)==0020000;}catch(Exception e){return false;}}
	Config canonical(Config c)throws Exception {
		var base=selected(c.portName()).configuration();var p=base==null?null:base.getProperties();String parity=text(p,"parity"),stop=text(p,"stopbits");
		return new Config(c.version(),c.enabled(),c.portName(),number(p,"baudRate",9600),number(p,"databits",8),parity.isBlank()?"NONE":parity,stop.isBlank()?"ONE":stop,c.unitId(),c.slots());
	}
	List<Port> list(String selected)throws Exception {
		var result=new ArrayList<Port>();for(var p:onboardPorts()) {
			String reason=unavailable(p,false);var owners=foreignOwners(p);
			result.add(new Port(p.path(),p.label(),reason==null,selected!=null&&SerialResourceGate.samePort(p.path(),selected),owners,reason));
		}return List.copyOf(result);
	}
	void requireAvailable(String path)throws Exception {requireAvailable(path,false);}
	void requireAvailable(String path,boolean allowLegacy)throws Exception {String reason=unavailable(selected(path),allowLegacy);if(reason!=null)throw new IllegalStateException(reason);}
	void requireLease(String path)throws Exception {requireAvailable(path);}

	private String unavailable(OnboardPort p,boolean allowLegacy)throws Exception {
		if(SerialResourceGate.maintenanceAssigned(p.path()))return "PORT is in use by maintenance";
		if(!device(p.path()))return "Onboard serial device is unavailable: "+p.path();
		var base=p.configuration();if(base==null||!"Bridge.BmsModbus.Serial".equals(base.getFactoryPid()))return "Selected PORT requires an existing Bridge.BmsModbus.Serial bridge";
		var values=base.getProperties();String reservation=text(values,RESERVED);
		if(!reservation.isBlank()&&!"ioLonhand0".equals(reservation))return "Selected PORT is reserved by "+reservation;
		if("ioLonhand0".equals(reservation)&&!allowLegacy)return "Legacy I/O reservation must be migrated; save the connection first";
		boolean enabled=enabled(values);if("ioLonhand0".equals(reservation)&&allowLegacy)enabled=Boolean.parseBoolean(text(values,PREVIOUS_ENABLED));
		if(!enabled)return "Enable the selected Modbus bridge before connecting the I/O module";
		var owners=foreignOwners(p);if(!owners.isEmpty())return "PORT is used by "+String.join(", ",owners);
		return null;
	}
	private List<String> foreignOwners(OnboardPort selected)throws Exception {
		var result=new LinkedHashSet<>(externalOwners(selected.path()));var all=cm.listConfigurations(null);
		if(all!=null)for(var c:all) {
			var p=c.getProperties();if(p==null)continue;String id=text(p,"id");
			if(selected.configuration()!=null&&Objects.equals(c.getPid(),selected.configuration().getPid())) {String server=text(p,"maxiems.modbusServerReservedBy");if(!server.isBlank())result.add(server);continue;}
			if("modbusIo0".equals(id)&&"ioLonhand0".equals(text(p,"maxiems.ioModuleOwner")))continue;
			// Configured battery/controller references retain the PORT role, even if temporarily disabled.
			if(!"ioLonhand0".equals(id)&&List.of("modbusId","modbus.id","modbus_id","serialPortId").stream().anyMatch(key->selected.id().equals(text(p,key))))result.add(id.isBlank()?c.getPid():id);
			if(!enabled(p))continue;
			for(var keys=p.keys();keys.hasMoreElements();) {
				String key=keys.nextElement();Object v=p.get(key);if(key.startsWith("service."))continue;
				if(v instanceof String path&&path.startsWith("/dev/")&&SerialResourceGate.samePort(path,selected.path()))result.add(id.isBlank()?c.getPid():id);
			}
		}return List.copyOf(result);
	}
	protected List<String> externalOwners(String path) {
		var result=new LinkedHashSet<String>();
		try(var processes=Files.list(Path.of("/proc"))) {for(var process:processes.toList()) {
			String pid=process.getFileName().toString();if(!pid.matches("[0-9]+")||pid.equals(Long.toString(ProcessHandle.current().pid())))continue;
			try(var fds=Files.list(process.resolve("fd"))) {for(var fd:fds.toList())try{if(SerialResourceGate.samePort(Files.readSymbolicLink(fd).toString(),path)){result.add("PID "+pid);break;}}catch(Exception ignored){}}
			catch(Exception ignored){}
		}}catch(Exception ignored){}return List.copyOf(result);
	}
	private static int number(Dictionary<String,Object> p,String key,int fallback){String value=text(p,key);return value.isBlank()?fallback:Integer.parseInt(value);}
	static boolean enabled(Dictionary<String,Object> p){Object value=p==null?null:p.get("enabled");return value==null||Boolean.TRUE.equals(value)||value instanceof String s&&Boolean.parseBoolean(s);}
	static String text(Dictionary<String,Object> p,String key){Object value=p==null?null:p.get(key);return value==null?"":value.toString();}
}
