package io.openems.edge.bms.controllers.modbus;

import static org.osgi.service.component.annotations.ReferenceCardinality.MULTIPLE;
import static org.osgi.service.component.annotations.ReferencePolicy.DYNAMIC;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import org.osgi.service.component.ComponentContext;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Modified;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.metatype.annotations.Designate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.ghgande.j2mod.modbus.util.SerialParameters;

import io.openems.edge.bms.service.modbus.contracts.BmsModbusServerRuntime;
import io.openems.edge.bms.service.modbus.model.BmsModbusServerModels;
import io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.RuntimeState;
import io.openems.edge.bms.service.modbus.model.BmsModbusServerModels.Transport;
import io.openems.edge.bms.service.modbus.model.IpLiteral;
import io.openems.edge.bms.service.monitoring.contracts.BmsMonitoringSnapshotProvider;
import io.openems.edge.bms.service.monitoring.model.BmsMonitoringModbusMap;
import io.openems.edge.bms.controllers.modbus.BmsModbusProcessImage.MonitoringData;
import io.openems.edge.common.component.AbstractOpenemsComponent;
import io.openems.edge.common.component.OpenemsComponent;
import io.openems.edge.controller.api.Controller;
import io.openems.edge.controller.modbus.server.ModbusServer;
import io.openems.edge.bridge.modbus.api.Parity;
import io.openems.edge.bridge.modbus.api.Stopbit;

/** BMS register mapping and configuration for the shared Modbus server. */
@Designate(ocd = Config.class, factory = true)
@Component(name = BmsModbusServerModels.FACTORY_PID, immediate = true, configurationPolicy = ConfigurationPolicy.REQUIRE)
public class ModbusServerImpl extends AbstractOpenemsComponent
		implements OpenemsComponent, Controller, BmsModbusServerRuntime {
	private static final Logger LOG = LoggerFactory.getLogger(ModbusServerImpl.class);
	private final Map<BmsMonitoringSnapshotProvider, Integer> monitoringProviders = new ConcurrentHashMap<>();
	private volatile int dataAlarmSelection = BmsMonitoringModbusMap.ALL_DATA_ALARM_MASK;
	private final ModbusServer server = new ModbusServer(
			new BmsModbusProcessImage(this::monitoringFrames, () -> this.dataAlarmSelection));
	private ListenerSettings listenerSettings;
	private volatile RuntimeState runtimeState = RuntimeState.DISABLED;
	private volatile String runtimeError;

	public ModbusServerImpl() {
		super(OpenemsComponent.ChannelId.values(), Controller.ChannelId.values());
	}

	@Activate
	protected synchronized void activate(ComponentContext context, Config config) {
		super.activate(context, config.id(), config.alias(), config.enabled());
		this.listenerSettings = ListenerSettings.from(config);
		this.dataAlarmSelection = config.dataAlarmMask();
		this.start(config);
	}

	@Modified
	protected synchronized void modified(ComponentContext context, Config config) {
		var settings = ListenerSettings.from(config);
		if (settings.equals(this.listenerSettings)
				&& (this.runtimeState != RuntimeState.ERROR || this.dataAlarmSelection != config.dataAlarmMask())) {
			this.dataAlarmSelection = config.dataAlarmMask();
			return;
		}
		if (!this.stop()) return;
		super.modified(context, config.id(), config.alias(), config.enabled());
		this.listenerSettings = settings;
		this.dataAlarmSelection = config.dataAlarmMask();
		this.start(config);
	}

	private record ListenerSettings(String id, String alias, boolean enabled, Transport transport, int unitId,
			String bindAddress, int port, String serialPortId, String portName, int baudRate, int databits,
			String parity, String stopbits) {

		private static ListenerSettings from(Config config) {
			return new ListenerSettings(config.id(), config.alias(), config.enabled(), config.transport(),
					config.unitId(), config.bindAddress(), config.port(), config.serialPortId(), config.portName(),
					config.baudRate(), config.databits(), config.parity(), config.stopbits());
		}
	}

	@Deactivate
	protected synchronized void deactivate() {
		this.stop();
		super.deactivate();
	}

	@Reference(service = BmsMonitoringSnapshotProvider.class, cardinality = MULTIPLE, policy = DYNAMIC)
	protected void addMonitoringProvider(BmsMonitoringSnapshotProvider provider) {
		var matcher = Pattern.compile("str(\\d+)").matcher(provider.stringKey());
		if (!matcher.matches()) return;
		try {
			var stringIndex = Integer.parseInt(matcher.group(1));
			if (stringIndex >= 1 && stringIndex <= BmsMonitoringModbusMap.MAX_STRING_INDEX) {
				this.monitoringProviders.put(provider, stringIndex);
			}
		} catch (NumberFormatException e) {
			// A string key outside the supported integer range is not a Modbus provider.
		}
	}

	protected void removeMonitoringProvider(BmsMonitoringSnapshotProvider provider) {
		this.monitoringProviders.remove(provider);
	}

	/** The listener is event-driven; controller scheduling must not poll BMS data. */
	@Override
	public void run() {
		// Snapshots are read only when an FC4 request arrives.
	}

	private void start(Config config) {
		this.runtimeError = null;
		if (!config.enabled()) {
			this.runtimeState = RuntimeState.DISABLED;
			return;
		}
		this.runtimeState = RuntimeState.STARTING;
		if (config.unitId() < 1 || config.unitId() > 247
				|| (config.transport() == Transport.TCP && (config.port() < 1 || config.port() > 65535))) {
			this.fail("BMS Modbus server has invalid TCP port or unit ID", null);
			return;
		}
		try {
			if (config.transport() == Transport.SERIAL_RTU) {
				this.server.startRtu(serialParameters(config), config.unitId());
			} else {
				this.server.startTcp(IpLiteral.parse(config.bindAddress()), config.port(), config.unitId());
			}
			this.runtimeState = RuntimeState.ACTIVE;
			LOG.info("BMS Modbus server active over {} with unit-ID {}", config.transport(), config.unitId());
		} catch (Exception e) {
			this.fail("Unable to start BMS Modbus server over " + config.transport() + ": " + e.getMessage(), e);
		}
	}

	private static SerialParameters serialParameters(Config config) {
		var params = new SerialParameters();
		params.setPortName(config.portName());
		params.setBaudRate(config.baudRate());
		params.setDatabits(config.databits());
		params.setParity(Parity.valueOf(config.parity()).getValue());
		params.setStopbits(Stopbit.valueOf(config.stopbits()).getValue());
		params.setEcho(false);
		return params;
	}

	private void fail(String message, Exception cause) {
		this.runtimeState = RuntimeState.ERROR;
		this.runtimeError = message;
		if (cause == null) LOG.error(message); else LOG.error(message, cause);
	}

	private boolean stop() {
		try {
			this.server.close();
			this.runtimeState = RuntimeState.DISABLED;
			return true;
		} catch (Exception e) {
			this.fail("Unable to close the previous BMS Modbus server: " + e.getMessage(), e);
			return false;
		}
	}

	@Override
	public RuntimeState runtimeState() {
		return this.runtimeState;
	}

	@Override
	public String runtimeError() {
		return this.runtimeError;
	}

	@Override
	public int dataAlarmSelection() {
		return this.dataAlarmSelection;
	}

	Map<Integer, MonitoringData> monitoringFrames() {
		var result = new HashMap<Integer, MonitoringData>();
		var ambiguous = new java.util.HashSet<Integer>();
		this.monitoringProviders.forEach((provider, index) -> {
			if (result.containsKey(index)) {
				ambiguous.add(index);
				return;
			}
			var frame = provider.latestFrame();
			if (frame != null && !provider.stringKey().equals(frame.stringKey())) {
				ambiguous.add(index);
				return;
			}
			result.put(index, new MonitoringData(frame, provider.configuredCellCount()));
		});
		ambiguous.forEach(result::remove);
		return result;
	}
}
