package io.openems.edge.controller.iec104.server;

import static org.openmuc.j60870.ASduType.C_IC_NA_1;
import static org.openmuc.j60870.ASduType.M_ME_NC_1;
import static org.openmuc.j60870.ASduType.M_SP_NA_1;
import static org.openmuc.j60870.CauseOfTransmission.ACTIVATION;
import static org.openmuc.j60870.CauseOfTransmission.ACTIVATION_CON;
import static org.openmuc.j60870.CauseOfTransmission.INTERROGATED_BY_STATION;
import static org.openmuc.j60870.CauseOfTransmission.SPONTANEOUS;
import static org.openmuc.j60870.CauseOfTransmission.UNKNOWN_CAUSE_OF_TRANSMISSION;
import static org.openmuc.j60870.CauseOfTransmission.UNKNOWN_COMMON_ADDRESS_OF_ASDU;
import static org.openmuc.j60870.CauseOfTransmission.UNKNOWN_TYPE_ID;

import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import org.openmuc.j60870.ASdu;
import org.openmuc.j60870.ASduType;
import org.openmuc.j60870.CauseOfTransmission;
import org.openmuc.j60870.Connection;
import org.openmuc.j60870.ConnectionEventListener;
import org.openmuc.j60870.Server;
import org.openmuc.j60870.ServerEventListener;
import org.openmuc.j60870.ie.IeQualifierOfInterrogation;
import org.openmuc.j60870.ie.IeQuality;
import org.openmuc.j60870.ie.IeShortFloat;
import org.openmuc.j60870.ie.IeSinglePointWithQuality;
import org.openmuc.j60870.ie.InformationObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Read-only IEC 104 listener. Each SCADA session has its own reporting state. */
public final class Iec104Server {

	private static final Logger LOG = LoggerFactory.getLogger(Iec104Server.class);
	private static final int STATION_INTERROGATION = 20;
	private static final int GLOBAL_ADDRESS = 65535;
	private static final int MAX_CONNECTIONS = 4;

	// Max ASDU length is 249 octets. Header is 6 octets and non-sequential points
	// repeat their 3-byte IOA. A float uses 4 bytes plus 1 quality byte, a single point 1 byte.
	private static final int ASDU_OBJECT_BYTES = 249 - 6;
	private static final int MAX_FLOAT_POINTS = ASDU_OBJECT_BYTES / (3 + 4 + 1);
	private static final int MAX_SINGLE_POINTS = ASDU_OBJECT_BYTES / (3 + 1);

	/** IEC 104 monitoring types supported by the read-only listener. */
	public enum PointType {
		MEASURED_FLOAT, SINGLE_POINT
	}

	/** A wire value. Use 0 or 1 for a single point and set the quality flags independently. */
	public record PointValue(int ioa, PointType type, float value, boolean invalid, boolean notTopical) {
	}

	private final Supplier<Map<Integer, List<PointValue>>> frames;
	private volatile Listener listener;

	/**
	 * @param frames supplies an atomic snapshot indexed by common address. Each
	 *               station contains one point per IOA. Keep the supplied lists
	 *               immutable and make the supplier safe for concurrent calls.
	 */
	public Iec104Server(Supplier<Map<Integer, List<PointValue>>> frames) {
		this.frames = frames;
	}

	public synchronized void start(InetAddress address, int port) throws IOException {
		this.stop();
		var server = Server.builder().setBindAddr(address).setPort(port).setMaxConnections(MAX_CONNECTIONS).build();
		var next = new Listener(server);
		server.start(next);
		this.listener = next;
	}

	public synchronized void stop() {
		var previous = this.listener;
		this.listener = null;
		if (previous != null) {
			previous.close();
		}
	}

	public boolean isListening() {
		var active = this.listener;
		return active != null && active.accepting;
	}

	public String error() {
		var active = this.listener;
		return active == null ? null : active.error;
	}

	public int clientCount() {
		var active = this.listener;
		return active == null ? 0 : active.clients.size();
	}

	/** Sends changed point values and quality to started sessions. */
	public void publishChanges() {
		var active = this.listener;
		if (active != null) {
			active.clients.values().forEach(Client::publishChanges);
		}
	}

	private final class Listener implements ServerEventListener {
		private final Server server;
		private final Map<Connection, Client> clients = new ConcurrentHashMap<>();
		private volatile boolean accepting = true;
		private volatile String error;

		Listener(Server server) {
			this.server = server;
		}

		@Override
		public ConnectionEventListener connectionIndication(Connection connection) {
			var client = new Client(connection, this.clients);
			synchronized (this) {
				if (this.accepting) {
					this.clients.put(connection, client);
					return client;
				}
			}
			connection.close();
			return client;
		}

		@Override
		public void serverStoppedListeningIndication(IOException e) {
			this.error = "IEC 104 listener stopped: " + e.getMessage();
			this.close();
			LOG.warn("IEC 104 listener stopped unexpectedly", e);
		}

		@Override
		public void connectionAttemptFailed(IOException e) {
			LOG.debug("IEC 104 client setup failed", e);
		}

		void close() {
			List<Connection> connections;
			synchronized (this) {
				if (!this.accepting) {
					return;
				}
				this.accepting = false;
				// j60870 stops accepting new connections but leaves established ones open.
				this.server.stop();
				connections = List.copyOf(this.clients.keySet());
				this.clients.clear();
			}
			connections.forEach(Connection::close);
		}
	}

	private final class Client implements ConnectionEventListener {
		private final Connection connection;
		private final Map<Connection, Client> clients;
		private volatile Map<Integer, List<PointValue>> transfer;

		Client(Connection connection, Map<Connection, Client> clients) {
			this.connection = connection;
			this.clients = clients;
		}

		@Override
		public void dataTransferStateChanged(Connection connection, boolean stopped) {
			this.transfer = stopped ? null : new HashMap<>(Iec104Server.this.frames.get());
		}

		@Override
		public void connectionClosed(Connection connection, IOException e) {
			this.transfer = null;
			this.clients.remove(connection, this);
		}

		@Override
		public synchronized void newASdu(Connection connection, ASdu request) {
			var previous = this.transfer;
			if (previous == null) {
				return;
			}
			try {
				this.respond(request, previous);
			} catch (IOException | RuntimeException e) {
				if (this.transfer == previous) {
					this.disconnect(e);
				}
			}
		}

		private void respond(ASdu request, Map<Integer, List<PointValue>> previous) throws IOException {
			var commonAddress = request.getCommonAddress();
			if (request.getTypeIdentification() != C_IC_NA_1) {
				this.connection.sendConfirmation(request, commonAddress, true, UNKNOWN_TYPE_ID);
				return;
			}
			if (request.getCauseOfTransmission() != ACTIVATION) {
				this.connection.sendConfirmation(request, commonAddress, true, UNKNOWN_CAUSE_OF_TRANSMISSION);
				return;
			}
			if (!isStationInterrogation(request)) {
				this.connection.sendConfirmation(request, commonAddress, true, ACTIVATION_CON);
				return;
			}
			var frames = Iec104Server.this.frames.get();
			var selected = commonAddress == GLOBAL_ADDRESS ? frames.entrySet().stream().toList()
					: frames.entrySet().stream().filter(frame -> frame.getKey() == commonAddress).toList();
			if (selected.isEmpty()) {
				this.connection.sendConfirmation(request, commonAddress, true, UNKNOWN_COMMON_ADDRESS_OF_ASDU);
				return;
			}
			for (var frame : selected) {
				if (this.transfer != previous) {
					return;
				}
				var station = frame.getKey();
				this.connection.sendConfirmation(request, station);
				this.sendValues(station, frame.getValue(), INTERROGATED_BY_STATION, request.isTestFrame(),
						request.getOriginatorAddress() == null ? 0 : request.getOriginatorAddress(), previous);
				if (this.transfer != previous) {
					return;
				}
				this.connection.sendActivationTermination(request, station);
				if (!request.isTestFrame()) {
					previous.put(station, frame.getValue());
				}
			}
		}

		synchronized void publishChanges() {
			var previous = this.transfer;
			if (previous == null) {
				return;
			}
			try {
				var current = Iec104Server.this.frames.get();
				for (var station : current.entrySet()) {
					if (this.transfer != previous) {
						return;
					}
					var old = previous.put(station.getKey(), station.getValue());
					var changed = changedValues(old, station.getValue());
					this.sendValues(station.getKey(), changed, SPONTANEOUS, false, 0, previous);
				}
				var removed = previous.keySet().stream().filter(station -> !current.containsKey(station)).toList();
				for (var station : removed) {
					var points = previous.remove(station).stream()
							.map(Iec104Server::unavailable).toList();
					this.sendValues(station, points, SPONTANEOUS, false, 0, previous);
				}
			} catch (IOException | RuntimeException e) {
				if (this.transfer == previous) {
					this.disconnect(e);
				}
			}
		}

		private void sendValues(int commonAddress, List<PointValue> values, CauseOfTransmission cause,
				boolean test, int originator, Map<Integer, List<PointValue>> session) throws IOException {
			var points = new ArrayList<InformationObject>();
			var analog = new ArrayList<InformationObject>();
			for (var value : values) {
				var ioa = value.ioa();
				if (value.type() == PointType.SINGLE_POINT) {
					points.add(new InformationObject(ioa, new IeSinglePointWithQuality(value.value() != 0,
							false, false, value.notTopical(), value.invalid())));
				} else {
					analog.add(new InformationObject(ioa, new IeShortFloat(value.value()),
							new IeQuality(false, false, false, value.notTopical(), value.invalid())));
				}
			}
			this.send(commonAddress, M_ME_NC_1, analog, MAX_FLOAT_POINTS, cause, test, originator, session);
			this.send(commonAddress, M_SP_NA_1, points, MAX_SINGLE_POINTS, cause, test, originator, session);
		}

		private void send(int commonAddress, ASduType type, List<InformationObject> values, int maxPoints,
				CauseOfTransmission cause, boolean test, int originator, Map<Integer, List<PointValue>> session)
				throws IOException {
			for (int start = 0; start < values.size() && this.transfer == session; start += maxPoints) {
				int end = Math.min(start + maxPoints, values.size());
				this.connection.send(new ASdu(type, false, cause, test, false, originator, commonAddress,
						values.subList(start, end).toArray(InformationObject[]::new)));
			}
		}

		private void disconnect(Exception e) {
			LOG.debug("Closing IEC 104 client after a transmission failure", e);
			this.transfer = null;
			this.clients.remove(this.connection, this);
			this.connection.close();
		}
	}

	private static boolean isStationInterrogation(ASdu request) {
		var objects = request.getInformationObjects();
		if (objects.length != 1 || objects[0].getInformationObjectAddress() != 0) {
			return false;
		}
		var elements = objects[0].getInformationElements();
		return elements.length == 1 && elements[0].length == 1
				&& elements[0][0] instanceof IeQualifierOfInterrogation qualifier
				&& qualifier.getValue() == STATION_INTERROGATION;
	}

	private static List<PointValue> changedValues(List<PointValue> previous, List<PointValue> current) {
		if (previous == null) {
			return current;
		}
		var old = new HashMap<Integer, PointValue>();
		previous.forEach(value -> old.put(value.ioa(), value));
		var changed = new ArrayList<PointValue>();
		for (var value : current) {
			var last = old.remove(value.ioa());
			if (!value.equals(last)) {
				changed.add(value);
			}
		}
		old.values().stream().map(Iec104Server::unavailable).forEach(changed::add);
		return changed;
	}

	private static PointValue unavailable(PointValue value) {
		return new PointValue(value.ioa(), value.type(), 0, true, false);
	}
}
