package io.openems.edge.common.jsonapi;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.regex.Pattern;

import io.openems.common.OpenemsConstants;
import io.openems.common.exceptions.OpenemsException;
import io.openems.common.jsonrpc.base.JsonrpcRequest;

/**
 * Records incoming Edge JSON-RPC method names on the service journal stream.
 */
public final class JournalRequestTrace {
	private static final Pattern METHOD = Pattern.compile("[A-Za-z][A-Za-z0-9_.:-]{0,127}");
	private static final Path SETTING = Path.of(OpenemsConstants.getOpenemsDataDir(), "maxiems-request-trace")
			.toAbsolutePath();
	private static volatile boolean enabled = loadInitialSetting();

	private JournalRequestTrace() {
	}

	private static boolean loadInitialSetting() {
		try {
			return readSetting(SETTING);
		} catch (IOException e) {
			System.err.println("MAXIEMS_REQUEST_TRACE could not read setting; using disabled mode");
			return false;
		}
	}

	static boolean readSetting(Path setting) throws IOException {
		try {
			return switch (Files.readString(setting).strip()) {
			case "true" -> true;
			case "false" -> false;
			default -> throw new IOException("Invalid request trace setting");
			};
		} catch (NoSuchFileException e) {
			return false;
		}
	}

	static void writeSetting(Path setting, boolean value) throws IOException {
		Files.createDirectories(setting.getParent());
		var temporary = Files.createTempFile(setting.getParent(), "request-trace-", ".tmp");
		try {
			Files.writeString(temporary, Boolean.toString(value) + "\n");
			Files.move(temporary, setting, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
		} finally {
			Files.deleteIfExists(temporary);
		}
	}

	/**
	 * Returns the active diagnostic setting.
	 *
	 * @return true when request tracing is enabled
	 */
	public static boolean isEnabled() {
		return enabled;
	}

	/**
	 * Persists and applies the diagnostic setting without restarting the backend.
	 *
	 * @param value true to enable request tracing
	 * @return the updated setting
	 * @throws OpenemsException if the setting could not be written
	 */
	public static synchronized boolean configure(boolean value) throws OpenemsException {
		try {
			writeSetting(SETTING, value);
			enabled = value;
			return value;
		} catch (IOException e) {
			throw new OpenemsException("Could not save backend request tracing setting");
		}
	}

	/**
	 * Records the request envelope's method on stdout when tracing is enabled.
	 *
	 * @param transport the internal name of the ingress transport
	 * @param request the incoming JSON-RPC request
	 */
	public static void received(String transport, JsonrpcRequest request) {
		if (enabled) {
			System.out.println("MAXIEMS_REQUEST_TRACE transport=" + transport + " method="
					+ safeMethod(request.getMethod()));
		}
	}

	/**
	 * Records the method of a JSON-RPC request routed through a wrapper.
	 *
	 * @param scope the internal name of the wrapper
	 * @param request the nested JSON-RPC request
	 */
	public static void receivedNested(String scope, JsonrpcRequest request) {
		if (enabled) {
			System.out.println("MAXIEMS_REQUEST_TRACE scope=" + scope + " method=" + safeMethod(request.getMethod()));
		}
	}

	static String safeMethod(String method) {
		return method != null && METHOD.matcher(method).matches() ? method : "<invalid>";
	}
}
