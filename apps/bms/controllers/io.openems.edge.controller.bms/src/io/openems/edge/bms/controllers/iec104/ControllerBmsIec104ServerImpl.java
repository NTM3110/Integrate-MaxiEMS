package io.openems.edge.bms.controllers.iec104;

import static io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.CONFIG_PID;
import static io.openems.edge.bms.service.monitoring.model.BmsMonitoringModbusMap.ALL_DATA_ALARM_MASK;
import static org.osgi.service.component.annotations.ReferenceCardinality.MULTIPLE;
import static org.osgi.service.component.annotations.ReferenceCardinality.OPTIONAL;
import static org.osgi.service.component.annotations.ReferencePolicy.DYNAMIC;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.ConfigurationPolicy;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Modified;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.metatype.annotations.Designate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.openems.edge.bms.service.iec104.contracts.BmsIec104ServerRuntime;
import io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels;
import io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.Point;
import io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.RuntimeState;
import io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.Settings;
import io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.Status;
import io.openems.edge.bms.service.modbus.contracts.BmsModbusServerRuntime;
import io.openems.edge.bms.service.modbus.model.IpLiteral;
import io.openems.edge.bms.service.monitoring.contracts.BmsMonitoringSnapshotProvider;
import io.openems.edge.controller.iec104.server.Iec104Server;
import io.openems.edge.controller.iec104.server.Iec104Server.PointValue;

/** Owns the optional IEC 104 TCP listener and observes snapshots outside the BMS acquisition cycle. */
@Designate(ocd = Config.class)
@Component(name = CONFIG_PID, service = BmsIec104ServerRuntime.class, configurationPolicy = ConfigurationPolicy.OPTIONAL)
public class ControllerBmsIec104ServerImpl implements BmsIec104ServerRuntime {

	private static final Logger LOG = LoggerFactory.getLogger(ControllerBmsIec104ServerImpl.class);
	private static final Pattern STRING_KEY = Pattern.compile("str([1-9][0-9]{0,4})");
	private static final int MAX_COMMON_ADDRESS = 65534;

	private final Map<BmsMonitoringSnapshotProvider, Integer> providers = new ConcurrentHashMap<>();
	private final Iec104Server server = new Iec104Server(this::frames);
	private ScheduledExecutorService publisher;
	private volatile RuntimeState state;

	@Reference(cardinality = OPTIONAL, policy = DYNAMIC, target = "(id=ctrlBmsModbusTcp0)")
	private volatile BmsModbusServerRuntime modbusRuntime;

	@Activate
	@Modified
	synchronized void configure(Config config) {
		var settings = new Settings(config.enabled(), config.bindAddress(), config.tcpPort());
		if (this.state != null && settings.equals(this.state.settings())
				&& (this.server.isListening() || !settings.enabled())) {
			return;
		}
		this.state = new RuntimeState(settings, Status.STARTING, null, 0);
		this.stop();
		if (!settings.enabled()) {
			this.state = new RuntimeState(settings, Status.DISABLED, null, 0);
			return;
		}
		try {
			if (settings.tcpPort() < 1 || settings.tcpPort() > 65535) {
				throw new IllegalArgumentException("IEC 104 TCP port must be between 1 and 65535");
			}
			this.server.start(IpLiteral.parse(settings.bindAddress()), settings.tcpPort());
			this.publisher = Executors.newSingleThreadScheduledExecutor(
					Thread.ofPlatform().daemon().name("bms-iec104-report").factory());
			this.publisher.scheduleWithFixedDelay(this.server::publishChanges, 1, 1, TimeUnit.SECONDS);
			this.state = new RuntimeState(settings, Status.ACTIVE, null, 0);
		} catch (IOException | RuntimeException e) {
			this.stop();
			this.state = new RuntimeState(settings, Status.ERROR, "Unable to start IEC 104 server: " + e.getMessage(), 0);
			LOG.warn("Unable to start IEC 104 server", e);
		}
	}

	@Deactivate
	synchronized void deactivate() {
		this.stop();
	}

	private void stop() {
		if (this.publisher != null) {
			this.publisher.shutdownNow();
			this.publisher = null;
		}
		this.server.stop();
	}

	@Reference(service = BmsMonitoringSnapshotProvider.class, cardinality = MULTIPLE, policy = DYNAMIC)
	protected void addProvider(BmsMonitoringSnapshotProvider provider) {
		var matcher = STRING_KEY.matcher(provider.stringKey());
		if (matcher.matches()) {
			var address = Integer.parseInt(matcher.group(1));
			if (address <= MAX_COMMON_ADDRESS) {
				this.providers.put(provider, address);
			}
		}
	}

	protected void removeProvider(BmsMonitoringSnapshotProvider provider) {
		this.providers.remove(provider);
	}

	@Override
	public RuntimeState runtimeState() {
		var current = this.state;
		if (current.status() == Status.ACTIVE) {
			if (this.server.isListening()) {
				return new RuntimeState(current.settings(), Status.ACTIVE, null, this.server.clientCount());
			}
			return new RuntimeState(current.settings(), Status.ERROR, this.server.error(), 0);
		}
		return current;
	}

	@Override
	public List<Point> pointMap() {
		return this.stations().entrySet().stream()
				.flatMap(station -> BmsIec104ServerModels.points(station.getKey(), station.getValue().cellCount()).stream())
				.toList();
	}

	private Map<Integer, Station> stations() {
		var stations = new TreeMap<Integer, Station>();
		// Keep a deterministic unavailable station when two providers claim the same CA.
		this.providers.forEach((provider, ca) -> stations.merge(ca, new Station(provider, provider.configuredCellCount()),
				(first, second) -> new Station(null, Math.max(first.cellCount(), second.cellCount()))));
		return stations;
	}

	private Map<Integer, List<PointValue>> frames() {
		var modbus = this.modbusRuntime;
		var alarmMask = modbus == null ? ALL_DATA_ALARM_MASK : modbus.dataAlarmSelection();
		var now = Instant.now();
		var frames = new TreeMap<Integer, List<PointValue>>();
		this.stations().forEach((address, station) -> {
			var provider = station.provider();
			var frame = provider == null ? null : provider.latestFrame();
			if (frame != null && !("str" + address).equals(frame.stringKey())) {
				frame = null;
			}
			var ageCurrent = frame != null && frame.capturedAt() != null
					&& frame.capturedAt().isAfter(now.minusSeconds(provider.snapshotFreshnessSeconds()));
			frames.put(address, BmsIec104PointMap.values(address, frame, alarmMask, ageCurrent, station.cellCount()));
		});
		return frames;
	}

	private record Station(BmsMonitoringSnapshotProvider provider, int cellCount) {
	}
}
