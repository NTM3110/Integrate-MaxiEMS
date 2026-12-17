package io.openems.edge.bms.service.iec104.implement;

import static io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.CONFIG_PID;
import static io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.DEFAULT_BIND_ADDRESS;
import static io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.DEFAULT_TCP_PORT;

import java.io.IOException;
import java.util.Dictionary;
import java.util.Hashtable;

import org.osgi.service.cm.ConfigurationAdmin;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;

import io.openems.edge.bms.service.iec104.contracts.BmsIec104ServerRuntime;
import io.openems.edge.bms.service.iec104.contracts.BmsIec104ServerService;
import io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.Settings;
import io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.State;
import io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.Status;
import io.openems.edge.bms.service.modbus.model.IpLiteral;

/** Stores a single listener configuration and reports its asynchronously applied runtime status. */
@Component(service = BmsIec104ServerService.class)
public class BmsIec104ServerServiceImpl implements BmsIec104ServerService {

	@Reference
	private ConfigurationAdmin configurationAdmin;
	@Reference
	private BmsIec104ServerRuntime runtime;

	@Override
	public synchronized State get() throws IOException {
		var properties = this.configurationAdmin.getConfiguration(CONFIG_PID, "?").getProperties();
		var enabled = property(properties, "enabled", Boolean.class, false);
		var address = property(properties, "bindAddress", String.class, DEFAULT_BIND_ADDRESS);
		var port = property(properties, "tcpPort", Integer.class, DEFAULT_TCP_PORT);
		return this.state(new Settings(enabled, address, port));
	}

	@Override
	public synchronized State update(Settings settings) throws IOException {
		if (settings.tcpPort() < 1 || settings.tcpPort() > 65535) {
			throw new IllegalArgumentException("IEC 104 TCP port must be between 1 and 65535");
		}
		var configuration = this.configurationAdmin.getConfiguration(CONFIG_PID, "?");
		var previous = configuration.getProperties();
		var address = settings.bindAddress() == null
				? property(previous, "bindAddress", String.class, DEFAULT_BIND_ADDRESS) : settings.bindAddress().strip();
		IpLiteral.parse(address);
		var next = new Settings(settings.enabled(), address, settings.tcpPort());
		Dictionary<String, Object> properties = new Hashtable<>();
		if (previous != null) {
			previous.keys().asIterator().forEachRemaining(key -> properties.put(key, previous.get(key)));
		}
		properties.put("enabled", next.enabled());
		properties.put("bindAddress", next.bindAddress());
		properties.put("tcpPort", next.tcpPort());
		// Calling update also retries an unchanged configuration after a bind failure.
		configuration.update(properties);
		return this.state(next);
	}

	private State state(Settings settings) {
		var runtimeState = this.runtime.runtimeState();
		if (!settings.equals(runtimeState.settings())) {
			return new State(settings, Status.STARTING, null, 0, this.runtime.pointMap());
		}
		return new State(settings, runtimeState.status(), runtimeState.error(), runtimeState.clientCount(),
				this.runtime.pointMap());
	}

	private static <T> T property(Dictionary<String, Object> values, String key, Class<T> type, T fallback) {
		var value = values == null ? null : values.get(key);
		return type.isInstance(value) ? type.cast(value) : fallback;
	}
}
