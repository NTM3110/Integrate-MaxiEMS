package io.openems.edge.bms.service.modbus.implement;

import static io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.DEFAULT_BIND_ADDRESS;
import static io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.FACTORY_PID;
import static io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.LEGACY_FACTORY_PID;
import static org.osgi.service.component.annotations.ReferenceCardinality.OPTIONAL;
import static org.osgi.service.component.annotations.ReferencePolicy.DYNAMIC;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Dictionary;
import java.util.Hashtable;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import org.osgi.framework.Constants;
import org.osgi.framework.InvalidSyntaxException;
import org.osgi.service.cm.Configuration;
import org.osgi.service.cm.ConfigurationAdmin;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;

import io.openems.edge.bms.service.modbus.contracts.BmsModbusServerRuntime;
import io.openems.edge.bms.service.modbus.contracts.BmsModbusServerService;
import io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.RuntimeState;
import io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.SerialPort;
import io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.ServerState;
import io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.Transport;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringModbusMap;
import io.openems.edge.bms.service.serial.implement.SerialResourceGate;

/** ConfigAdmin-backed owner of the single BMS Modbus server and serial reservations. */
@Component(name = "io.openems.edge.bms.service.modbus.BmsModbusServerService", service = BmsModbusServerService.class,
		immediate = true)
public class BmsModbusServerServiceImpl implements BmsModbusServerService {

	public static final String SERVER_FACTORY = FACTORY_PID;
	public static final String SERVER_ID = "ctrlBmsModbusTcp0";
	public static final String SERIAL_FACTORY = "Bridge.Modbus.Serial";
	public static final String BMS_SERIAL_FACTORY = "Bridge.BmsModbus.Serial";
	public static final String RESERVED_BY = "maxiems.modbusServerReservedBy";
	public static final String PREVIOUS_ENABLED = "maxiems.modbusServerPreviousEnabled";
	private static final String DATA_ALARM_MASK = "dataAlarmMask";
	private static final List<String> PORT_IDS = List.of("modbus0", "modbus1", "modbus2");
	// j2mod can wait five seconds for its serial listener thread to exit.
	private static final long SERIAL_STOP_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(8);

	@Reference
	private ConfigurationAdmin configurationAdmin;
	private volatile BmsModbusServerRuntime runtime;

	@Activate
	void activate() throws IOException, InvalidSyntaxException {
		synchronized (SerialResourceGate.LOCK) {
			var legacy = this.configurationsById(LEGACY_FACTORY_PID);
			if (legacy.isEmpty()) {
				return;
			}
			var current = this.configurationsById(SERVER_FACTORY);
			for (var entry : legacy.entrySet()) {
				var id = entry.getKey();
				var source = entry.getValue();
				if (!current.containsKey(id)) {
					var properties = copy(source.properties());
					properties.remove(ConfigurationAdmin.SERVICE_BUNDLELOCATION);
					properties.put("id", id);
					var destination = this.configurationAdmin.getFactoryConfiguration(SERVER_FACTORY, id, "?");
					if (destination.getProperties() != null) {
						throw new IllegalStateException("Modbus server migration destination already exists for " + id);
					}
					destination.update(properties);
				}
				// ConfigAdmin cannot rename a factory PID. Remove the source only after the
				// replacement is persisted, so retrying after interruption keeps the latest settings.
				source.configuration().delete();
			}
		}
	}

	private Map<String, Snapshot> configurationsById(String factoryPid) throws IOException, InvalidSyntaxException {
		var entries = new TreeMap<String, Snapshot>();
		var configurations = this.factoryConfigurations(factoryPid);
		if (configurations != null) {
			for (var configuration : configurations) {
				var properties = configuration.getProperties();
				if (properties == null) {
					continue;
				}
				var id = componentId(properties);
				if (entries.putIfAbsent(id, new Snapshot(configuration, properties)) != null) {
					throw new IllegalStateException("Duplicate Modbus server configuration in " + factoryPid
							+ " for " + id);
				}
			}
		}
		return entries;
	}

	private Configuration[] factoryConfigurations(String factoryPid) throws IOException, InvalidSyntaxException {
		return this.configurationAdmin.listConfigurations("(" + ConfigurationAdmin.SERVICE_FACTORYPID + "=" + factoryPid
				+ ")");
	}

	private static String componentId(Dictionary<String, Object> properties) {
		var id = string(properties, "id");
		return id.isBlank() ? SERVER_ID : id;
	}

	@Reference(cardinality = OPTIONAL, policy = DYNAMIC, target = "(id=" + SERVER_ID + ")")
	protected void setRuntime(BmsModbusServerRuntime runtime) {
		this.runtime = runtime;
	}

	protected void unsetRuntime(BmsModbusServerRuntime runtime) {
		if (this.runtime == runtime) this.runtime = null;
	}

	@Override
	public ServerState get() throws Exception {
		synchronized (SerialResourceGate.LOCK) {
			var server = this.server(false);
			var properties = server == null ? null : server.getProperties();
			return this.state(properties);
		}
	}

	@Override
	public ServerState updateAlarmMapping(List<String> dataAlarmTypes) throws Exception {
		if (dataAlarmTypes == null) throw new IllegalArgumentException("Data alarm selection is required");
		var selection = new LinkedHashSet<>(dataAlarmTypes);
		if (selection.size() != dataAlarmTypes.size()) throw new IllegalArgumentException("Duplicate data alarm type");
		int mask = 0;
		for (var bit : BmsMonitoringModbusMap.alarmBits()) {
			if ((bit.mask() & BmsMonitoringModbusMap.ALL_DATA_ALARM_MASK) != 0 && selection.remove(bit.alarm().name())) {
				mask |= bit.mask();
			}
		}
		if (!selection.isEmpty()) throw new IllegalArgumentException("Invalid data alarm type");
		synchronized (SerialResourceGate.LOCK) {
			var server = this.server(false);
			var properties = copy(server == null ? null : server.getProperties());
			properties.put("id", SERVER_ID);
			if (server == null) properties.put("enabled", false);
			properties.put(DATA_ALARM_MASK, mask);
			var updated = this.state(properties);
			if (server == null) {
				server = this.server(true);
			}
			server.update(properties);
			return updated;
		}
	}

	@Override
	public ServerState update(boolean enabled, Transport transport, int unitId, String bindAddress, int tcpPort,
			String serialPortId) throws Exception {
		synchronized (SerialResourceGate.LOCK) {
			return this.updateLocked(enabled, transport, unitId, bindAddress, tcpPort, serialPortId);
		}
	}

	private ServerState updateLocked(boolean enabled, Transport transport, int unitId, String bindAddress, int tcpPort,
			String serialPortId) throws Exception {
		if (transport == null) throw new IllegalArgumentException("Transport is required");
		if (unitId < 1 || unitId > 247) throw new IllegalArgumentException("Unit ID must be between 1 and 247");
		var server = this.server(false);
		var oldServer = copy(server == null ? null : server.getProperties());
		if (bindAddress == null) bindAddress = configuredBindAddress(oldServer);
		if (transport == Transport.TCP) {
			if (tcpPort < 1 || tcpPort > 65535) {
				throw new IllegalArgumentException("TCP port must be between 1 and 65535");
			}
			validateBindAddress(bindAddress);
		} else {
			// TCP fields are hidden for RTU. Keep the persisted compatibility values valid
			// without making them prerequisites for saving a serial configuration.
			if (tcpPort < 1 || tcpPort > 65535) tcpPort = 1502;
			try {
				validateBindAddress(bindAddress);
			} catch (IllegalArgumentException e) {
				bindAddress = DEFAULT_BIND_ADDRESS;
			}
		}
		var useSerialPort = enabled && transport == Transport.SERIAL_RTU;
		if (useSerialPort && (serialPortId == null || !PORT_IDS.contains(serialPortId))) {
			throw new IllegalArgumentException("Serial port must be Port 1, Port 2 or Port 3");
		}

		var bridges = this.managedBridges();
		var createdServer = server == null;
		if (server == null) server = this.configurationAdmin.createFactoryConfiguration(SERVER_FACTORY, "?");
		var snapshots = new ArrayList<Snapshot>();
		for (var bridge : bridges) snapshots.add(new Snapshot(bridge, copy(bridge.getProperties())));
		try {
			var oldTransport = enumValue(oldServer, "transport", Transport.TCP);
			var oldPort = string(oldServer, "serialPortId");
			var mustReleaseOld = bool(oldServer, "enabled", false) && oldTransport == Transport.SERIAL_RTU
					&& (!enabled || transport != Transport.SERIAL_RTU || !oldPort.equals(serialPortId));
			if (mustReleaseOld) {
				var stopped = copy(oldServer);
				stopped.put("enabled", false);
				server.update(stopped);
				this.awaitStopped();
			}
			for (var bridge : bridges) {
				var properties = bridge.getProperties();
				if (SERVER_ID.equals(string(properties, RESERVED_BY))
						&& (transport != Transport.SERIAL_RTU || !string(properties, "id").equals(serialPortId) || !enabled)) {
					this.release(bridge, properties);
				}
			}
			if (useSerialPort) {
				if(SerialResourceGate.ioAssigned(this.configurationAdmin,serialPortId))throw new IllegalStateException("Serial port is assigned to I/O mode");
				var selected = exactBridge(bridges, serialPortId);
				var selectedProperties = selected.getProperties();
				if (!string(selectedProperties, SerialResourceGate.IO_RESERVED_BY).isBlank()) {
					throw new IllegalStateException("Serial port is reserved by I/O Module");
				}
				var owners = this.ownerIds(serialPortId);
				if (!owners.isEmpty()) throw new IllegalStateException(displayName(serialPortId) + " is used by " + String.join(", ", owners));
				var reservedBy = string(selectedProperties, RESERVED_BY);
				if (!reservedBy.isBlank() && !SERVER_ID.equals(reservedBy)) {
					throw new IllegalStateException(displayName(serialPortId) + " is reserved by " + reservedBy);
				}
				this.assertPhysicalPathAvailable(selected);
				this.reserve(selected, selectedProperties);
			}

			var properties = copy(server.getProperties());
			properties.put("id", SERVER_ID);
			properties.put("alias", "BMS Modbus Server");
			properties.put("enabled", enabled);
			properties.put("transport", transport.name());
			properties.put("unitId", unitId);
			properties.put("bindAddress", bindAddress);
			properties.put("port", tcpPort); // compatibility property; do not rename
			properties.put("serialPortId", useSerialPort ? serialPortId : "");
			if (useSerialPort) copySerialSettings(exactBridge(bridges, serialPortId).getProperties(), properties);
			server.update(properties);
			return this.state(properties);
		} catch (Exception e) {
			try {
				for (var snapshot : snapshots) snapshot.configuration().update(snapshot.properties());
				if (createdServer) server.delete(); else server.update(oldServer);
			} catch (Exception rollback) {
				e.addSuppressed(rollback);
			}
			throw e;
		}
	}

	private void awaitStopped() throws InterruptedException {
		var runtime = this.runtime;
		if (runtime == null) return;
		var deadline = System.nanoTime() + SERIAL_STOP_TIMEOUT_NANOS;
		while (runtime.runtimeState() != RuntimeState.DISABLED && System.nanoTime() < deadline) Thread.sleep(25L);
		if (runtime.runtimeState() != RuntimeState.DISABLED) {
			throw new IllegalStateException("Timed out stopping the previous Serial RTU listener");
		}
	}

	private ServerState state(Dictionary<String, Object> properties) throws Exception {
		var enabled = properties != null && bool(properties, "enabled", false);
		var transport = enumValue(properties, "transport", Transport.TCP);
		var selected = properties == null ? "" : string(properties, "serialPortId");
		var ports = new ArrayList<SerialPort>();
		for (var bridge : this.managedBridges()) {
			var p = bridge.getProperties();
			var id = string(p, "id");
			var owners = this.ownerIds(id);
			var physicalOwners = this.physicalOwnerIds(bridge);
			owners.addAll(physicalOwners);
			var reservedBy = string(p, RESERVED_BY);
			var ioReservedBy = string(p, SerialResourceGate.IO_RESERVED_BY);
			var ioAssigned = SerialResourceGate.ioAssigned(this.configurationAdmin,id);
			var selectedHere = enabled && transport == Transport.SERIAL_RTU && selected.equals(id);
			var available = owners.isEmpty() && ioReservedBy.isBlank() && !ioAssigned
					&& (reservedBy.isBlank() || SERVER_ID.equals(reservedBy));
			var owner = !physicalOwners.isEmpty() ? "SERIAL_RESOURCE"
					: ioAssigned || !ioReservedBy.isBlank() ? "IO_MODULE"
					: !owners.isEmpty() ? "BMS_STRING" : !reservedBy.isBlank() ? "MODBUS_SERVER" : "NONE";
			if (ioAssigned) owners.add("ioLonhand0");
			if (!ioReservedBy.isBlank()) owners.add(ioReservedBy);
			ports.add(new SerialPort(id, displayName(id), string(p, "portName"), serialFormat(p), available,
					selectedHere, owner, List.copyOf(owners)));
		}
		var runtime = this.runtime;
		var runtimeState = runtime == null ? enabled ? RuntimeState.STARTING : RuntimeState.DISABLED : runtime.runtimeState();
		var runtimeError = runtime == null ? null : runtime.runtimeError();
		var mask = integer(properties, DATA_ALARM_MASK, BmsMonitoringModbusMap.ALL_DATA_ALARM_MASK);
		var dataAlarmTypes = BmsMonitoringModbusMap.alarmBits().stream()
				.filter(bit -> (bit.mask() & mask & BmsMonitoringModbusMap.ALL_DATA_ALARM_MASK) != 0)
				.map(bit -> bit.alarm().name()).toList();
		return new ServerState(enabled, transport, integer(properties, "unitId", 1), configuredBindAddress(properties),
				integer(properties, "port", 1502),
				selected, runtimeState, runtimeError, List.copyOf(ports), dataAlarmTypes);
	}

	private static String configuredBindAddress(Dictionary<String, Object> properties) {
		var address = string(properties, "bindAddress");
		return address.isBlank() ? DEFAULT_BIND_ADDRESS : address;
	}

	private static void validateBindAddress(String value) {
		try {
			io.openems.edge.bms.service.modbus.model.IpLiteral.parse(value);
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("Bind address must be an IPv4 or IPv6 literal", e);
		}
	}

	private Configuration server(boolean create) throws Exception {
		var configurations = this.factoryConfigurations(SERVER_FACTORY);
		Configuration result = null;
		if (configurations != null) for (var configuration : configurations) {
			var p = configuration.getProperties();
			if (p != null && SERVER_ID.equals(componentId(p))) {
				if (result != null) throw new IllegalStateException("Duplicate managed BMS Modbus server configuration");
				result = configuration;
			} else if (p != null && bool(p, "enabled", false)) {
				throw new IllegalStateException("Another BMS Modbus server configuration is enabled");
			}
		}
		if (result == null && create) result = this.configurationAdmin.createFactoryConfiguration(SERVER_FACTORY, "?");
		return result;
	}

	private List<Configuration> managedBridges() throws Exception {
		var all = this.configurationAdmin.listConfigurations("(|(" + ConfigurationAdmin.SERVICE_FACTORYPID + "="
				+ SERIAL_FACTORY + ")(" + ConfigurationAdmin.SERVICE_FACTORYPID + "=" + BMS_SERIAL_FACTORY + "))");
		var result = new ArrayList<Configuration>();
		if (all != null) for (var configuration : all) {
			var id = string(configuration.getProperties(), "id");
			if (PORT_IDS.contains(id)) result.add(configuration);
		}
		result.sort(Comparator.comparing(c -> string(c.getProperties(), "id")));
		// Managed ports may be a configured subset; duplicates remain invalid.
		for (var bridge : result) exactBridge(result, string(bridge.getProperties(), "id"));
		return result;
	}

	private Set<String> ownerIds(String bridgeId) throws Exception {
		var owners = new LinkedHashSet<String>();
		var configurations = this.configurationAdmin.listConfigurations("(modbusId=*)");
		if (configurations != null) for (var configuration : configurations) {
			var p = configuration.getProperties();
			if (p == null || !bridgeId.equals(string(p, "modbusId"))) continue;
			var id = string(p, "id");
			if (!id.isBlank()) owners.add(ownerLabel(id));
		}
		return owners;
	}

	private void reserve(Configuration bridge, Dictionary<String, Object> source) throws Exception {
		if (SERVER_ID.equals(string(source, RESERVED_BY))) return;
		var p = copy(source);
		p.put(RESERVED_BY, SERVER_ID);
		p.put(PREVIOUS_ENABLED, bool(source, "enabled", false));
		p.put("enabled", false);
		bridge.update(p);
	}

	private void release(Configuration bridge, Dictionary<String, Object> source) throws Exception {
		var p = copy(source);
		p.put("enabled", bool(source, PREVIOUS_ENABLED, false));
		p.remove(RESERVED_BY);
		p.remove(PREVIOUS_ENABLED);
		bridge.update(p);
	}

	private void assertPhysicalPathAvailable(Configuration selected) throws Exception {
		var selectedPath = string(selected.getProperties(), "portName");
		if (selectedPath.isBlank()) throw new IllegalStateException("Selected serial port has no device path");
		var owners = this.physicalOwnerIds(selected);
		if (!owners.isEmpty()) throw new IllegalStateException("Physical serial path is already owned by "
				+ String.join(", ", owners));
	}

	private Set<String> physicalOwnerIds(Configuration selected) throws Exception {
		var selectedPath = string(selected.getProperties(), "portName");
		var selectedId = string(selected.getProperties(), "id");
		var result = new LinkedHashSet<String>();
		if (selectedPath.isBlank()) return result;
		var configurations = this.configurationAdmin.listConfigurations("(portName=*)");
		if (configurations == null) return result;
		for (var configuration : configurations) {
			var properties = configuration.getProperties();
			if (properties == null || !SerialResourceGate.samePort(selectedPath, string(properties, "portName"))) continue;
			if (configuration == selected || SERVER_FACTORY.equals(configuration.getFactoryPid())
					|| ((SERIAL_FACTORY.equals(configuration.getFactoryPid())
							|| BMS_SERIAL_FACTORY.equals(configuration.getFactoryPid()))
							&& selectedId.equals(string(properties, "id")))) continue;
			if (bool(properties, "enabled", false) || !string(properties, RESERVED_BY).isBlank()
					|| !string(properties, SerialResourceGate.IO_RESERVED_BY).isBlank()) {
				var id = string(properties, "id");
				result.add(id.isBlank() ? configuration.getPid() : id);
			}
		}
		return result;
	}

	private static void copySerialSettings(Dictionary<String, Object> source, Dictionary<String, Object> target) {
		target.put("portName", string(source, "portName"));
		target.put("baudRate", integer(source, "baudRate", 9600));
		target.put("databits", integer(source, "databits", 8));
		target.put("parity", string(source, "parity").isBlank() ? "NONE" : string(source, "parity"));
		target.put("stopbits", string(source, "stopbits").isBlank() ? "ONE" : string(source, "stopbits"));
	}

	private static Configuration exactBridge(List<Configuration> bridges, String id) {
		var matches = bridges.stream().filter(c -> id.equals(string(c.getProperties(), "id"))).toList();
		if (matches.size() != 1) throw new IllegalStateException("Expected exactly one managed serial bridge " + id);
		return matches.get(0);
	}

	private static String displayName(String id) { return "Port " + (PORT_IDS.indexOf(id) + 1); }
	private static String ownerLabel(String id) {
		var marker = id.indexOf("-str");
		if (marker >= 0) return id.substring(marker + 1).replace("bmsHuasuTc-", "");
		return id;
	}
	private static String serialFormat(Dictionary<String, Object> p) {
		return integer(p, "baudRate", 9600) + " " + integer(p, "databits", 8) + parityShort(string(p, "parity")) + stopShort(string(p, "stopbits"));
	}
	private static String parityShort(String value) { return switch (value) { case "EVEN" -> "E"; case "ODD" -> "O"; default -> "N"; }; }
	private static String stopShort(String value) { return switch (value) { case "TWO" -> "2"; case "ONE_POINT_FIVE" -> "1.5"; default -> "1"; }; }
	private static <T extends Enum<T>> T enumValue(Dictionary<String, Object> p, String key, T fallback) {
		if (p == null) return fallback;
		try { return Enum.valueOf(fallback.getDeclaringClass(), string(p, key)); } catch (Exception e) { return fallback; }
	}
	private static String string(Dictionary<String, Object> p, String key) { var v = p == null ? null : p.get(key); return v == null ? "" : v.toString(); }
	private static int integer(Dictionary<String, Object> p, String key, int fallback) { var v = p == null ? null : p.get(key); if (v == null) return fallback; return v instanceof Number n ? n.intValue() : Integer.parseInt(v.toString()); }
	private static boolean bool(Dictionary<String, Object> p, String key, boolean fallback) { var v = p == null ? null : p.get(key); return v == null ? fallback : v instanceof Boolean b ? b : Boolean.parseBoolean(v.toString()); }
	private static Dictionary<String, Object> copy(Dictionary<String, Object> source) {
		Dictionary<String, Object> target = new Hashtable<>();
		if (source != null) for (var keys = source.keys(); keys.hasMoreElements();) { var key = keys.nextElement(); if (!Constants.SERVICE_PID.equals(key) && !ConfigurationAdmin.SERVICE_FACTORYPID.equals(key)) target.put(key, source.get(key)); }
		return target;
	}
	private record Snapshot(Configuration configuration, Dictionary<String, Object> properties) {}
}
