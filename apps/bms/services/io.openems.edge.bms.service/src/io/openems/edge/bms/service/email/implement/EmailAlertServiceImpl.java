package io.openems.edge.bms.service.email.implement;

import io.openems.edge.bms.service.email.implement.persistence.AlarmEmailStore;

import io.openems.edge.bms.service.email.contracts.EmailAlertService;
import io.openems.edge.bms.service.email.contracts.EmailTransport;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Dictionary;
import java.util.Hashtable;
import java.util.List;
import java.util.Timer;
import java.util.TimerTask;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.cm.Configuration;
import org.osgi.service.cm.ConfigurationAdmin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * Keeps SMTP credentials in the protected ConfigAdmin store. The JSON API only
 * ever receives the presence bit; neither this component nor the API logs a
 * password or an SMTP server response.
 */
@Component(name = "io.openems.edge.bms.platform.email.EmailAlertServiceImpl", service = EmailAlertService.class, immediate = true)
public class EmailAlertServiceImpl implements EmailAlertService {
	static final String PID = "io.openems.edge.bms.platform.email";
	private static final Logger LOG = LoggerFactory.getLogger(EmailAlertServiceImpl.class);
	private static final List<String> SUPPORTED_CATEGORIES = java.util.stream.Stream.concat(
            java.util.stream.Stream.of("missing-stale-data", "high-resistance", "high-temperature", "low-voltage", "high-voltage"),
            java.util.Arrays.stream(io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.Alarm.values()).map(Enum::name)).toList();

	@Reference
	private ConfigurationAdmin configurationAdmin;
	@Reference
	private io.openems.edge.bms.service.persistence.implement.BmsDatabase database;
	@Reference
	private EmailTransport transport;
	private volatile Settings settings = defaults();
	private volatile String password = "";
	private Timer evaluator;

	@Activate
	protected void activate() {
		this.reload();
		this.evaluator = new Timer("maxiems-email-evaluator", true);
		this.evaluator.scheduleAtFixedRate(new TimerTask() {
			@Override public void run() { processCommittedAlarms(); }
		}, 15_000L, 15_000L);
	}

	@org.osgi.service.component.annotations.Deactivate
	protected synchronized void deactivate() { if (this.evaluator != null) this.evaluator.cancel(); }



	@Override
	public Settings getSettings() {
		return this.settings;
	}

	@Override
	public synchronized Settings save(Settings requested, String newPassword) {
		var nextPassword = newPassword == null ? this.password : newPassword;
		validate(requested, nextPassword);
		try {
			Configuration configuration = this.configurationAdmin.getConfiguration(PID, "?");
			Dictionary<String, Object> values = new Hashtable<>();
			values.put("enabled", requested.enabled()); values.put("host", requested.host()); values.put("port", requested.port());
			values.put("security", requested.security()); values.put("username", requested.username()); values.put("password", nextPassword);
			values.put("senderAddress", requested.senderAddress()); values.put("senderName", requested.senderName());
			values.put("recipients", requested.recipients().toArray(String[]::new));
			values.put("categories", requested.categories().toArray(String[]::new)); values.put("sendRecovery", requested.sendRecovery());
			values.put("reminderMinutes", requested.reminderMinutes()); configuration.update(values);
			this.password = nextPassword;
			this.settings = view(requested, nextPassword);
			return this.settings;
		} catch (Exception e) {
			LOG.warn("Unable to save email alert settings: {}", safeError(e));
			throw new IllegalStateException("Email settings could not be saved");
		}
	}

	@Override
	public String sendTest(String subject, String body) {
		var current = this.settings;
		validateTestMessage(subject, body);
		try {
			this.transport.send(current, this.password, subject, body);
			return "Test email accepted by the configured relay";
		} catch (Exception e) {
			LOG.warn("Email test delivery failed: {}", safeError(e));
			throw new IllegalStateException("The relay could not accept the test email. Check host, port, security, and credentials.");
		}
	}

    @Override public List<DeliveryStatus> getDeliveryStatus() {
        try { return new AlarmEmailStore(this.database).statuses(); }
        catch(java.sql.SQLException error) { throw new IllegalStateException("Email delivery status unavailable",error); }
    }
    private void processCommittedAlarms() {
        if (!this.database.isAvailable()) return;
        var current = this.settings;
        var store = new AlarmEmailStore(this.database);
        try {
            store.enqueue(current, java.time.Instant.now());
            if (!current.enabled()) return;
            for (int count=0;count<20;count++) {
                var delivery=store.claim(java.time.Instant.now()); if(delivery==null)break;
                boolean success=false;
                try {
                    var recipientSettings = new Settings(current.enabled(),current.host(),current.port(),current.security(),
                            current.username(),current.passwordConfigured(),current.senderAddress(),current.senderName(),
                            List.of(delivery.recipient()),current.categories(),current.sendRecovery(),current.reminderMinutes());
                    this.transport.send(recipientSettings,this.password,"BMS " + delivery.kind() + ": " + delivery.alarm(),
                            "String: " + delivery.stringKey() + "\nCell: " + delivery.cellIndex()
                            + "\nObserved: " + delivery.observedValue() + " " + delivery.unit() + "\nThreshold: " + delivery.thresholdValue()+" "+delivery.unit()
                            + "\nReason: " + delivery.reason()); success=true;
                } catch(Exception error) { LOG.warn("Alarm email delivery failed: {}",safeError(error)); }
                store.complete(delivery,success,java.time.Instant.now());
            }
        } catch(Exception error) { LOG.warn("Unable to process committed alarm email queue: {}",safeError(error)); }
    }

	private void reload() {
		try {
			var properties = this.configurationAdmin.getConfiguration(PID, "?").getProperties();
			if (properties == null) return;
			this.password = string(properties, "password", "");
			this.settings = view(new Settings(bool(properties, "enabled"), string(properties, "host", ""), integer(properties, "port", 25),
					normalizeSecurity(string(properties, "security", "plain")), string(properties, "username", ""), !this.password.isEmpty(),
					string(properties, "senderAddress", ""), string(properties, "senderName", ""), strings(properties, "recipients"),
					strings(properties, "categories"), bool(properties, "sendRecovery"), integer(properties, "reminderMinutes", 60)), this.password);
		} catch (Exception e) { LOG.warn("Unable to load email alert settings: {}", safeError(e)); }
	}

	private static Settings defaults() { return new Settings(false, "", 25, "plain", "", false, "", "", List.of(), List.of(), true, 60); }
	static Settings view(Settings value, String secret) { return new Settings(value.enabled(), value.host(), value.port(), value.security(), value.username(), !secret.isEmpty(), value.senderAddress(), value.senderName(), List.copyOf(value.recipients()), canonicalCategories(value.categories()), value.sendRecovery(), value.reminderMinutes()); }
    private static List<String> canonicalCategories(List<String> categories) {
        return java.util.Arrays.stream(io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.Alarm.values())
                .map(Enum::name).filter(alarm -> AlarmEmailStore.selected(categories,alarm)).toList();
    }

	static void validate(Settings value, String password) {
		if ((value.enabled() || !value.host().isBlank()) && !host(value.host())) throw new IllegalArgumentException("SMTP host is invalid");
		if (value.port() < 1 || value.port() > 65535) throw new IllegalArgumentException("SMTP port must be between 1 and 65535");
		if (!List.of("plain", "starttls", "tls").contains(value.security())) throw new IllegalArgumentException("SMTP security mode is invalid");
		if (!value.username().isBlank() && password.isEmpty()) throw new IllegalArgumentException("SMTP password is required when a username is configured");
		if (!value.username().isBlank() && "plain".equals(value.security())) throw new IllegalArgumentException("SMTP authentication requires TLS or STARTTLS");
		if (((value.enabled() || !value.senderAddress().isBlank()) && !email(value.senderAddress()))
				|| (value.enabled() && value.recipients().isEmpty()) || value.recipients().size() > 50
				|| value.recipients().stream().anyMatch(address -> !email(address))) {
			throw new IllegalArgumentException("Sender or recipient address is invalid");
		}
		if (value.senderName().contains("\r") || value.senderName().contains("\n") || value.senderName().length() > 120) throw new IllegalArgumentException("Sender name is invalid");
		if (value.categories().stream().anyMatch(category -> !SUPPORTED_CATEGORIES.contains(category))) throw new IllegalArgumentException("One or more email event categories are unavailable");
		if (value.reminderMinutes() < 5 || value.reminderMinutes() > 10080) throw new IllegalArgumentException("Reminder interval must be between 5 minutes and 7 days");
	}
	private static void validateTestMessage(String subject, String body) {
		if (subject == null || subject.isBlank() || subject.length() > 200 || !headerValue(subject)) {
			throw new IllegalArgumentException("Test email subject is invalid");
		}
		if (body == null || body.isBlank() || body.length() > 10_000) {
			throw new IllegalArgumentException("Test email message must be between 1 and 10000 characters");
		}
	}
	private static boolean email(String value) { return value != null && value.length() <= 254 && value.matches("^[^\\s@<>]+@[^\\s@<>]+\\.[^\\s@<>]+$") && !value.contains("\r") && !value.contains("\n"); }
	private static boolean host(String value) {
		return value != null && value.length() <= 253
				&& value.matches("(?i)^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*$");
	}
	private static String safeError(Exception exception) { return exception instanceof SocketTimeoutException ? "connection timed out" : "connection or authentication error"; }
	private static String string(Dictionary<String, Object> values, String key, String fallback) { var value = values.get(key); return value instanceof String text ? text : fallback; }
	private static int integer(Dictionary<String, Object> values, String key, int fallback) { var value = values.get(key); return value instanceof Integer number ? number : fallback; }
	private static boolean bool(Dictionary<String, Object> values, String key) { return Boolean.TRUE.equals(values.get(key)); }
	private static List<String> strings(Dictionary<String, Object> values, String key) { var value = values.get(key); if (value instanceof String[] array) return List.of(array); if (value instanceof String text) return List.of(text); return List.of(); }
	private static String normalizeSecurity(String value) { return "none".equals(value) ? "plain" : value; }

	static void send(Settings settings, String password, String subject, String body) throws IOException {
		if (!headerValue(subject)) throw new IOException("SMTP message subject is invalid");
		try (Socket socket = openSocket(settings)) {
			Socket transport = socket;
			var reader = new BufferedReader(new InputStreamReader(transport.getInputStream(), UTF_8));
			var writer = new BufferedWriter(new OutputStreamWriter(transport.getOutputStream(), UTF_8));
			expect(reader); command(writer, reader, "EHLO maxiems");
			if ("starttls".equals(settings.security())) {
				command(writer, reader, "STARTTLS");
				transport = tlsSocket(socket, settings.host(), settings.port());
				reader = new BufferedReader(new InputStreamReader(transport.getInputStream(), UTF_8));
				writer = new BufferedWriter(new OutputStreamWriter(transport.getOutputStream(), UTF_8));
				command(writer, reader, "EHLO maxiems");
			}
			if (!settings.username().isBlank()) { command(writer, reader, "AUTH LOGIN"); command(writer, reader, java.util.Base64.getEncoder().encodeToString(settings.username().getBytes(UTF_8))); command(writer, reader, java.util.Base64.getEncoder().encodeToString(password.getBytes(UTF_8))); }
			command(writer, reader, "MAIL FROM:<" + settings.senderAddress() + ">"); for (var recipient : settings.recipients()) command(writer, reader, "RCPT TO:<" + recipient + ">");
			command(writer, reader, "DATA"); writer.write("From: " + settings.senderName() + " <" + settings.senderAddress() + ">\r\nTo: " + String.join(", ", settings.recipients()) + "\r\nSubject: " + subject + "\r\n\r\n" + body.replace("\r", "").replace("\n.", "\n..") + "\r\n.\r\n"); writer.flush(); expect(reader); command(writer, reader, "QUIT");
		}
	}
	private static boolean headerValue(String value) { return value != null && !value.contains("\r") && !value.contains("\n"); }
	private static Socket openSocket(Settings settings) throws IOException {
		if ("tls".equals(settings.security())) {
			var socket = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket();
			socket.connect(new InetSocketAddress(settings.host(), settings.port()), 10_000);
			socket.setSoTimeout(10_000);
			configureTls(socket);
			socket.startHandshake();
			return socket;
		}
		var socket = new Socket();
		socket.connect(new InetSocketAddress(settings.host(), settings.port()), 10_000);
		socket.setSoTimeout(10_000);
		return socket;
	}
	private static SSLSocket tlsSocket(Socket socket, String host, int port) throws IOException {
		var secure = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(socket, host, port, true);
		secure.setSoTimeout(10_000);
		configureTls(secure);
		secure.startHandshake();
		return secure;
	}
	private static void configureTls(SSLSocket socket) {
		var parameters = socket.getSSLParameters();
		parameters.setEndpointIdentificationAlgorithm("HTTPS");
		socket.setSSLParameters(parameters);
	}
	private static void command(BufferedWriter writer, BufferedReader reader, String command) throws IOException { writer.write(command + "\r\n"); writer.flush(); expect(reader); }
	private static void expect(BufferedReader reader) throws IOException { String reply; do { reply = reader.readLine(); if (reply == null || reply.length() < 3 || reply.charAt(0) >= '4') throw new IOException("SMTP rejected request"); } while (reply.length() > 3 && reply.charAt(3) == '-'); }
}
