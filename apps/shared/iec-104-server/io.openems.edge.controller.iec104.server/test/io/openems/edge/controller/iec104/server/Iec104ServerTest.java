package io.openems.edge.controller.iec104.server;

import static io.openems.edge.controller.iec104.server.Iec104Server.PointType.MEASURED_FLOAT;
import static io.openems.edge.controller.iec104.server.Iec104Server.PointType.SINGLE_POINT;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;
import org.openmuc.j60870.ASdu;
import org.openmuc.j60870.ASduType;
import org.openmuc.j60870.CauseOfTransmission;
import org.openmuc.j60870.ClientConnectionBuilder;
import org.openmuc.j60870.Connection;
import org.openmuc.j60870.ConnectionEventListener;
import org.openmuc.j60870.ie.IeQualifierOfInterrogation;
import org.openmuc.j60870.ie.IeQuality;
import org.openmuc.j60870.ie.IeShortFloat;
import org.openmuc.j60870.ie.IeSinglePointWithQuality;
import org.openmuc.j60870.ie.InformationObject;

import io.openems.edge.controller.iec104.server.Iec104Server.PointValue;

public class Iec104ServerTest {

	private static final int COMMON_ADDRESS = 1;
	private static final int ANALOG_IOA = 1001;
	private static final int ALARM_IOA = 1101;

	@Test
	public void servesInterrogationAndSpontaneousAlarmsAcrossReconnect() throws Exception {
		var address = InetAddress.getLoopbackAddress();
		var port = reservePort(address);
		var frames = new AtomicReference<>(Map.of(COMMON_ADDRESS, frame(false, false)));
		var server = new Iec104Server(frames::get);
		try {
			server.start(address, port);
			assertTrue(server.isListening());

			var firstListener = new TestClient();
			try (var first = firstListener.connect(address, port)) {
				var initial = firstListener.interrogate(first);
				var voltage = initial.get(ANALOG_IOA).getInformationElements()[0];
				assertEquals(116.25F, ((IeShortFloat) voltage[0]).getValue(), 0.001F);
				assertFalse(((IeQuality) voltage[1]).isInvalid());
				assertFalse(singlePoint(initial.get(ALARM_IOA)).isOn());

				frames.set(Map.of(COMMON_ADDRESS, frame(true, false)));
				server.publishChanges();
				assertTrue(firstListener.spontaneousAlarm().isOn());

				frames.set(Map.of(COMMON_ADDRESS, frame(false, false)));
				server.publishChanges();
				assertFalse(firstListener.spontaneousAlarm().isOn());

				frames.set(Map.of(COMMON_ADDRESS, frame(false, true)));
				server.publishChanges();
				var qualityUpdate = firstListener.next();
				assertEquals(CauseOfTransmission.SPONTANEOUS, qualityUpdate.getCauseOfTransmission());
				assertEquals(ASduType.M_ME_NC_1, qualityUpdate.getTypeIdentification());
				var point = qualityUpdate.getInformationObjects()[0];
				assertEquals(ANALOG_IOA, point.getInformationObjectAddress());
				assertTrue(((IeQuality) point.getInformationElements()[0][1]).isInvalid());
			}

			frames.set(Map.of(COMMON_ADDRESS, frame(false, true)));
			var secondListener = new TestClient();
			try (var second = secondListener.connect(address, port)) {
				var current = secondListener.interrogate(second);
				var voltage = current.get(ANALOG_IOA).getInformationElements()[0];
				assertTrue(((IeQuality) voltage[1]).isInvalid());
				assertFalse(singlePoint(current.get(ALARM_IOA)).isOn());
				server.stop();
				assertTrue("Disable must close open SCADA connections",
						secondListener.closed.await(5, TimeUnit.SECONDS));
				assertFalse(server.isListening());
			}
		} finally {
			server.stop();
		}
	}

	@Test
	public void publishesChangedFloatWithUnchangedQuality() throws Exception {
		var address = InetAddress.getLoopbackAddress();
		var port = reservePort(address);
		var unchanged = frame(false, false);
		var points = new ArrayList<>(unchanged);
		var temperatureIoa = 2002;
		points.add(new PointValue(temperatureIoa, MEASURED_FLOAT, 25F, false, false));
		var frames = new AtomicReference<>(Map.of(COMMON_ADDRESS, List.copyOf(points)));
		var server = new Iec104Server(frames::get);
		try {
			server.start(address, port);
			var listener = new TestClient();
			try (var master = listener.connect(address, port)) {
				var initial = listener.interrogate(master);
				assertEquals(25F, ((IeShortFloat) initial.get(temperatureIoa).getInformationElements()[0][0])
						.getValue(), 0F);

				points.set(points.size() - 1, new PointValue(temperatureIoa, MEASURED_FLOAT, 40F, false, false));
				frames.set(Map.of(COMMON_ADDRESS, List.copyOf(points)));
				server.publishChanges();

				var update = listener.next();
				assertEquals(CauseOfTransmission.SPONTANEOUS, update.getCauseOfTransmission());
				assertEquals(ASduType.M_ME_NC_1, update.getTypeIdentification());
				assertEquals(COMMON_ADDRESS, update.getCommonAddress());
				assertEquals(1, update.getInformationObjects().length);
				var point = update.getInformationObjects()[0];
				assertEquals(temperatureIoa, point.getInformationObjectAddress());
				var reading = point.getInformationElements()[0];
				assertEquals(40F, ((IeShortFloat) reading[0]).getValue(), 0F);
				assertFalse(((IeQuality) reading[1]).isInvalid());

				server.publishChanges();
				// The next ASDU must be the GI confirmation, with no duplicate spontaneous data queued.
				listener.interrogate(master);
			}
		} finally {
			server.stop();
		}
	}

	@Test
	public void globalInterrogationReturnsEachStationAndUnknownStationIsRejected() throws Exception {
		var address = InetAddress.getLoopbackAddress();
		var port = reservePort(address);
		var server = new Iec104Server(() -> Map.of(1, frame(false, false), 2, frame(true, false)));
		try {
			server.start(address, port);
			var listener = new TestClient();
			try (var master = listener.connect(address, port)) {
				master.interrogation(65535, CauseOfTransmission.ACTIVATION, new IeQualifierOfInterrogation(20));
				var completedStations = new HashSet<Integer>();
				for (var station = 0; station < 2; station++) {
					var confirmation = listener.next();
					var ca = confirmation.getCommonAddress();
					assertEquals(CauseOfTransmission.ACTIVATION_CON, confirmation.getCauseOfTransmission());
					assertTrue(completedStations.add(ca));
					var points = listener.readStation(ca);
					assertEquals(ca == 2, singlePoint(points.get(ALARM_IOA)).isOn());
				}
				assertEquals(Set.of(1, 2), completedStations);
				master.interrogation(3, CauseOfTransmission.ACTIVATION, new IeQualifierOfInterrogation(20));
				var rejected = listener.next();
				assertEquals(3, rejected.getCommonAddress());
				assertTrue(rejected.isNegativeConfirm());
				assertEquals(CauseOfTransmission.UNKNOWN_COMMON_ADDRESS_OF_ASDU, rejected.getCauseOfTransmission());
			}
		} finally {
			server.stop();
		}
	}

	@Test
	public void generalInterrogationBatchesAllConfiguredPointValues() throws Exception {
		var address = InetAddress.getLoopbackAddress();
		var port = reservePort(address);
		final int analogCount = 617;
		final int singlePointCount = 814;
		final int firstAnalog = 2000;
		final int firstSinglePoint = 3000;
		var pointsForStation = new ArrayList<PointValue>();
		pointsForStation.add(new PointValue(firstAnalog, MEASURED_FLOAT, 2.3F, false, false));
		for (int index = 1; index < analogCount; index++) {
			pointsForStation.add(new PointValue(firstAnalog + index, MEASURED_FLOAT, 0F, true, false));
		}
		for (int index = 0; index < singlePointCount; index++) {
			pointsForStation.add(new PointValue(firstSinglePoint + index, SINGLE_POINT, 0F, true, false));
		}
		var values = List.copyOf(pointsForStation);
		var server = new Iec104Server(() -> Map.of(COMMON_ADDRESS, values));
		try {
			server.start(address, port);
			var listener = new TestClient();
			try (var master = listener.connect(address, port)) {
				var points = listener.interrogate(master);
				assertEquals(analogCount + singlePointCount, points.size());
				var firstAnalogValue = points.get(firstAnalog).getInformationElements()[0];
				assertEquals(2.3F, ((IeShortFloat) firstAnalogValue[0]).getValue(), 0.001F);
				assertFalse(((IeQuality) firstAnalogValue[1]).isInvalid());
				var lastAnalogValue = points.get(firstAnalog + analogCount - 1).getInformationElements()[0];
				assertTrue(((IeQuality) lastAnalogValue[1]).isInvalid());
				var lastSinglePoint = singlePoint(points.get(firstSinglePoint + singlePointCount - 1));
				assertFalse(lastSinglePoint.isOn());
				assertTrue(lastSinglePoint.isInvalid());
			}
		} finally {
			server.stop();
		}
	}

	private static int reservePort(InetAddress address) throws IOException {
		try (var reservation = new ServerSocket(0, 1, address)) {
			return reservation.getLocalPort();
		}
	}

	private static List<PointValue> frame(boolean alarm, boolean invalidAnalog) {
		return List.of(
				new PointValue(ANALOG_IOA, MEASURED_FLOAT, 116.25F, invalidAnalog, invalidAnalog),
				new PointValue(ALARM_IOA, SINGLE_POINT, alarm ? 1F : 0F, false, false));
	}

	private static IeSinglePointWithQuality singlePoint(InformationObject object) {
		assertNotNull(object);
		return (IeSinglePointWithQuality) object.getInformationElements()[0][0];
	}

	private static final class TestClient implements ConnectionEventListener {

		private final LinkedBlockingQueue<ASdu> received = new LinkedBlockingQueue<>();
		private final CountDownLatch closed = new CountDownLatch(1);

		Connection connect(InetAddress address, int port) throws IOException {
			var connection = new ClientConnectionBuilder(address).setPort(port).setConnectionTimeout(3_000)
					.setConnectionEventListener(this).build();
			try {
				connection.startDataTransfer();
				return connection;
			} catch (IOException e) {
				connection.close();
				throw e;
			}
		}

		Map<Integer, InformationObject> interrogate(Connection connection) throws Exception {
			connection.interrogation(COMMON_ADDRESS, CauseOfTransmission.ACTIVATION,
					new IeQualifierOfInterrogation(20));
			assertEquals(CauseOfTransmission.ACTIVATION_CON, next().getCauseOfTransmission());
			return this.readStation(COMMON_ADDRESS);
		}

		Map<Integer, InformationObject> readStation(int commonAddress) throws InterruptedException {
			var values = new HashMap<Integer, InformationObject>();
			while (true) {
				var asdu = next();
				assertEquals(commonAddress, asdu.getCommonAddress());
				if (asdu.getCauseOfTransmission() == CauseOfTransmission.ACTIVATION_TERMINATION) {
					assertEquals(ASduType.C_IC_NA_1, asdu.getTypeIdentification());
					return values;
				}
				assertEquals(CauseOfTransmission.INTERROGATED_BY_STATION, asdu.getCauseOfTransmission());
				for (var object : asdu.getInformationObjects()) {
					values.put(object.getInformationObjectAddress(), object);
				}
			}
		}

		IeSinglePointWithQuality spontaneousAlarm() throws InterruptedException {
			var asdu = next();
			assertEquals(CauseOfTransmission.SPONTANEOUS, asdu.getCauseOfTransmission());
			assertEquals(ASduType.M_SP_NA_1, asdu.getTypeIdentification());
			assertEquals(COMMON_ADDRESS, asdu.getCommonAddress());
			var object = asdu.getInformationObjects()[0];
			assertEquals(ALARM_IOA, object.getInformationObjectAddress());
			return singlePoint(object);
		}

		private ASdu next() throws InterruptedException {
			var asdu = this.received.poll(5, TimeUnit.SECONDS);
			assertNotNull("Expected IEC 104 response", asdu);
			return asdu;
		}

		@Override
		public void newASdu(Connection connection, ASdu asdu) {
			this.received.add(asdu);
		}

		@Override
		public void connectionClosed(Connection connection, IOException cause) {
			this.closed.countDown();
		}

		@Override
		public void dataTransferStateChanged(Connection connection, boolean stopped) {
		}
	}
}
