package io.openems.edge.bms.service.serial.implement;

import java.io.IOException;
import java.nio.file.Path;

/** Serializes managed serial configuration checks and claims within this bundle. */
public final class SerialResourceGate {

	public static final Object LOCK = new Object();
	public static final String IO_OWNER = "maxiems.ioModuleOwner";
	public static final String IO_BRIDGE_ID = "modbusIo0";
	public static final String IO_RESERVED_BY = "maxiems.ioModuleReservedBy";
	public static final String IO_PREVIOUS_ENABLED = "maxiems.ioModulePreviousEnabled";

	private static final java.util.concurrent.ConcurrentMap<String,Object> MAINTENANCE = new java.util.concurrent.ConcurrentHashMap<>();

	public static boolean maintenanceAssigned(String path) { return MAINTENANCE.containsKey(canonicalPort(path)); }
	public static void claimMaintenance(org.osgi.service.cm.ConfigurationAdmin cm,String bridgeId,String path,Object owner)throws Exception {
		synchronized(LOCK) {
			if(ioAssigned(cm,bridgeId))throw new IllegalStateException("Serial port is assigned to I/O mode");
			if(MAINTENANCE.putIfAbsent(canonicalPort(path),owner)!=null)throw new IllegalStateException("Serial port is in use by maintenance");
		}
	}
	public static void releaseMaintenance(String path,Object owner) {
		synchronized(LOCK) { MAINTENANCE.remove(canonicalPort(path),owner); }
	}

	private SerialResourceGate() {
	}

	/** Enabled I/O device binding is the PORT role; the base bridge itself is never reserved/disabled. */
	public static boolean ioAssigned(org.osgi.service.cm.ConfigurationAdmin cm,String bridgeId)throws Exception {
		var all=cm.listConfigurations(null);if(all==null)return false;
		var aliases=new java.util.HashSet<String>();aliases.add(bridgeId);String path="";
		for(var c:all){var p=c.getProperties();if(p!=null&&bridgeId.equals(text(p,"id")))path=text(p,"portName");}
		if(!path.isBlank())for(var c:all){var p=c.getProperties();if(p!=null&&!text(p,"portName").isBlank()&&samePort(path,text(p,"portName")))aliases.add(text(p,"id"));}
		for(var c:all) {
			var p=c.getProperties();if(p==null||!"BMS.IoModule.Device".equals(c.getFactoryPid())||!"ioLonhand0".equals(text(p,"id"))||!"ioLonhand0".equals(text(p,IO_OWNER)))continue;
			Object enabled=p.get("enabled");if(Boolean.FALSE.equals(enabled)||enabled instanceof String str&&!Boolean.parseBoolean(str))continue;
			for(String key:java.util.List.of("modbus.id","modbusId","modbus_id"))if(aliases.contains(text(p,key)))return true;
		}return false;
	}
	private static String text(java.util.Dictionary<String,Object> p,String key){Object value=p.get(key);return value==null?"":value.toString();}
	/** Resolve aliases without requiring a temporarily disconnected port to exist. */
	public static String canonicalPort(String value) {
		var path = Path.of(value).toAbsolutePath().normalize();
		try {
			return path.toRealPath().toString();
		} catch (IOException e) {
			return path.toString();
		}
	}

	public static boolean samePort(String first, String second) {
		return !first.isBlank() && !second.isBlank() && canonicalPort(first).equals(canonicalPort(second));
	}
}
