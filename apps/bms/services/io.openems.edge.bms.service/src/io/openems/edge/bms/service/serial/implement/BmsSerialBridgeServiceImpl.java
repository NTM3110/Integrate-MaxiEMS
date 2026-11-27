package io.openems.edge.bms.service.serial.implement;

import io.openems.edge.bms.service.serial.contracts.BmsSerialBridgeService;
import io.openems.edge.bms.service.serial.model.BmsSerialBridgeModels.SerialBridge;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Dictionary;
import java.util.Hashtable;
import java.util.List;

import org.osgi.service.cm.Configuration;
import org.osgi.service.cm.ConfigurationAdmin;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import io.openems.edge.bms.bridge.modbus.api.BatchLogMode;


/** Reads and updates the native OpenEMS Modbus/RTU bridge configurations. */
@Component(name = "io.openems.edge.bms.core.serial.BmsSerialBridgeRepository", service = BmsSerialBridgeService.class)
public class BmsSerialBridgeServiceImpl implements BmsSerialBridgeService {

	static final String LEGACY_FACTORY_PID = "Bridge.Modbus.Serial";
	static final String BMS_FACTORY_PID = "Bridge.BmsModbus.Serial";
	static final String RESERVED_BY = "maxiems.modbusServerReservedBy";

	@Reference
	private ConfigurationAdmin configurationAdmin;

	@Override
	public List<SerialBridge> list() throws Exception {
		synchronized (SerialResourceGate.LOCK) {
			return this.listLocked();
		}
	}

	private List<SerialBridge> listLocked() throws Exception {
		var configurations = this.configurationAdmin.listConfigurations(factoryFilter());
		var result = new ArrayList<SerialBridge>();
		if (configurations != null) for (var configuration : configurations) {
			var properties = configuration.getProperties();
			if (properties != null && !isIoOwned(properties)) result.add(toBridge(configuration));
		}
		result.sort(Comparator.comparing(SerialBridge::id));
		return result;
	}

	@Override
	public SerialBridge update(String id, String alias, int baudRate, int databits, String parity, String stopbits,
			Integer responseTimeoutMs, Integer moduleRestMs, String batchLogMode)
			throws Exception {
		synchronized (SerialResourceGate.LOCK) {
			return this.updateLocked(id, alias, baudRate, databits, parity, stopbits,
					responseTimeoutMs, moduleRestMs, batchLogMode);
		}
	}

	private SerialBridge updateLocked(String id, String alias, int baudRate, int databits, String parity,
			String stopbits, Integer responseTimeoutMs, Integer moduleRestMs, String batchLogMode) throws Exception {
		var configuration = this.find(id);
		if (isIoOwned(configuration.getProperties())) {
			throw new IllegalStateException("Serial bridge is managed by I/O Module; use its configuration page");
		}
		if (!string(configuration.getProperties(), SerialResourceGate.IO_RESERVED_BY).isBlank()) {
			throw new IllegalStateException("Serial port is reserved by I/O Module");
		}
		var batchAcquisition = BMS_FACTORY_PID.equals(configuration.getFactoryPid());
		if (responseTimeoutMs != null && !batchAcquisition) {
			throw new IllegalArgumentException("Response timeout is available only on a BMS batch bridge");
		}
		if (moduleRestMs != null && !batchAcquisition) {
			throw new IllegalArgumentException("Module rest is available only on a BMS batch bridge");
		}
		if (batchLogMode != null && !batchAcquisition) {
			throw new IllegalArgumentException("Batch log detail is available only on a BMS batch bridge");
		}
		if (SerialResourceGate.ioAssigned(this.configurationAdmin,id)
				&& !io.openems.edge.bms.service.io.model.IoModuleModels.supportsIoFormat(baudRate,databits,parity,stopbits)) {
			throw new IllegalArgumentException("Selected PORT is in I/O mode; use a supported I/O baud rate, 8 data bits, NONE/EVEN/ODD parity and ONE/TWO stop bits");
		}
		var parsedBatchLogMode = parseBatchLogMode(batchLogMode);
		if (responseTimeoutMs != null && (responseTimeoutMs < 10 || responseTimeoutMs > 10_000)) {
			throw new IllegalArgumentException("Response timeout must be between 10 and 10000 ms");
		}
		if (moduleRestMs != null && (moduleRestMs < 0 || moduleRestMs > 20_000)) {
			throw new IllegalArgumentException("Module rest must be between 0 and 20000 ms");
		}
		if (!string(configuration.getProperties(), RESERVED_BY).isBlank()) {
			throw new IllegalStateException("Serial port is reserved by the BMS Modbus Server");
		}
		var properties = copy(configuration.getProperties());
		properties.put("alias", alias == null ? "" : alias);
		properties.put("baudRate", baudRate);
		properties.put("databits", databits);
		properties.put("parity", parity);
		properties.put("stopbits", stopbits);
		if (responseTimeoutMs != null) properties.put("responseTimeoutMs", responseTimeoutMs);
		properties.remove("waitForResponseTimeout");
		properties.remove("waitUntilMs");
		if (moduleRestMs != null) properties.put("moduleRestMs", moduleRestMs);
		if (parsedBatchLogMode != null) properties.put("batchLogMode", parsedBatchLogMode.name());
		configuration.update(properties);
		return toBridge(configuration);
	}

	@Override
	public List<SerialBridge> updateBatchTiming(int responseTimeoutMs, int moduleRestMs, String batchLogMode)
			throws Exception {
		synchronized (SerialResourceGate.LOCK) {
			return this.updateBatchTimingLocked(responseTimeoutMs, moduleRestMs, batchLogMode);
		}
	}

	private List<SerialBridge> updateBatchTimingLocked(int responseTimeoutMs, int moduleRestMs, String batchLogMode)
			throws Exception {
		if (responseTimeoutMs < 10 || responseTimeoutMs > 10_000) {
			throw new IllegalArgumentException("Response timeout must be between 10 and 10000 ms");
		}
		if (moduleRestMs < 0 || moduleRestMs > 20_000) {
			throw new IllegalArgumentException("Module rest must be between 0 and 20000 ms");
		}
		var parsedBatchLogMode = parseBatchLogMode(batchLogMode);
		var configurations = new ArrayList<Configuration>();
		var originals = new ArrayList<Dictionary<String, Object>>();
		for (var id : List.of("modbus0", "modbus1", "modbus2")) {
			var configuration = this.find(id);
			if (!BMS_FACTORY_PID.equals(configuration.getFactoryPid())) {
				throw new IllegalStateException(id + " is not a BMS batch bridge");
			}
			if (!string(configuration.getProperties(), SerialResourceGate.IO_RESERVED_BY).isBlank()) {
				throw new IllegalStateException(id + " is reserved by I/O Module");
			}
			if (!string(configuration.getProperties(), RESERVED_BY).isBlank()) {
				throw new IllegalStateException(id + " is reserved by the BMS Modbus Server");
			}
			configurations.add(configuration);
			originals.add(copy(configuration.getProperties()));
		}
		int applied = 0;
		try {
			for (int i = 0; i < configurations.size(); i++) {
				var properties = copy(originals.get(i));
				properties.put("responseTimeoutMs", responseTimeoutMs);
				properties.remove("waitForResponseTimeout");
				properties.remove("waitUntilMs");
				properties.put("moduleRestMs", moduleRestMs);
				if (parsedBatchLogMode != null) properties.put("batchLogMode", parsedBatchLogMode.name());
				applied = i + 1;
				configurations.get(i).update(properties);
			}
		} catch (Exception failure) {
			for (int i = applied - 1; i >= 0; i--) {
				try {
					configurations.get(i).update(originals.get(i));
				} catch (Exception rollbackFailure) {
					failure.addSuppressed(rollbackFailure);
				}
			}
			throw failure;
		}
		return configurations.stream().map(BmsSerialBridgeServiceImpl::toBridge).toList();
	}

	private Configuration find(String id) throws Exception {
		var configurations = this.configurationAdmin.listConfigurations("(&" + factoryFilter()
				+ "(id=" + escape(id) + "))");
		if (configurations == null || configurations.length != 1) throw new IllegalArgumentException("Unknown serial bridge " + id);
		return configurations[0];
	}

	private static boolean isIoOwned(Dictionary<String, Object> properties) {
		return SerialResourceGate.IO_BRIDGE_ID.equals(string(properties, "id"))
				|| !string(properties, SerialResourceGate.IO_OWNER).isBlank();
	}

	private static String factoryFilter() {
		return "(|(" + ConfigurationAdmin.SERVICE_FACTORYPID + "=" + LEGACY_FACTORY_PID + ")("
				+ ConfigurationAdmin.SERVICE_FACTORYPID + "=" + BMS_FACTORY_PID + "))";
	}

	private static SerialBridge toBridge(Configuration configuration) {
		var properties = configuration.getProperties();
		var batchAcquisition = BMS_FACTORY_PID.equals(configuration.getFactoryPid());
		return new SerialBridge(string(properties, "id"), string(properties, "alias"), bool(properties, "enabled"),
				string(properties, "portName"), integer(properties, "baudRate"), integer(properties, "databits"),
				string(properties, "parity"), string(properties, "stopbits"), batchAcquisition,
				integer(properties, "responseTimeoutMs", 100), integer(properties, "moduleRestMs", 0),
				string(properties, "batchLogMode", BatchLogMode.SUMMARY_AND_FAILURES.name()));
	}

	private static BatchLogMode parseBatchLogMode(String value) {
		if (value == null) return null;
		try {
			return BatchLogMode.valueOf(value);
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("Batch log detail must be ALL_CELL_RESULTS or SUMMARY_AND_FAILURES", e);
		}
	}

	private static Dictionary<String, Object> copy(Dictionary<String, Object> source) {
		Dictionary<String, Object> target = new Hashtable<>();
		if (source != null) for (var keys = source.keys(); keys.hasMoreElements();) {
			var key = keys.nextElement();
			target.put(key, source.get(key));
		}
		return target;
	}

	private static String string(Dictionary<String, Object> properties, String key) {
		var value = properties.get(key);
		return value == null ? "" : value.toString();
	}

	private static String string(Dictionary<String, Object> properties, String key, String fallback) {
		var value = properties.get(key);
		return value == null ? fallback : value.toString();
	}

	private static int integer(Dictionary<String, Object> properties, String key) {
		var value = properties.get(key);
		return value instanceof Number number ? number.intValue() : Integer.parseInt(value.toString());
	}

	private static int integer(Dictionary<String, Object> properties, String key, int fallback) {
		var value = properties.get(key);
		return value == null ? fallback : value instanceof Number number ? number.intValue() : Integer.parseInt(value.toString());
	}

	private static boolean bool(Dictionary<String, Object> properties, String key) {
		var value = properties.get(key);
		return value instanceof Boolean bool ? bool.booleanValue() : Boolean.parseBoolean(String.valueOf(value));
	}

	private static String escape(String value) {
		return value.replace("\\", "\\5c").replace("*", "\\2a").replace("(", "\\28").replace(")", "\\29").replace("\u0000", "\\00");
	}
}
