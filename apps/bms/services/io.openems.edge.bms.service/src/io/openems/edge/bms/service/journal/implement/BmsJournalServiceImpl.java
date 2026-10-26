package io.openems.edge.bms.service.journal.implement;

import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;

import org.osgi.service.component.annotations.Component;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.openems.common.exceptions.OpenemsException;
import io.openems.edge.bms.service.journal.contracts.BmsJournalService;
import io.openems.edge.bms.service.journal.model.BmsJournalLimits;

@Component(name = "BMS.Journal", immediate = true)
public class BmsJournalServiceImpl implements BmsJournalService {
	private static final String HELPER = "/usr/local/sbin/maxiems-journal-helper";

	@Override
	public BmsJournalLimits status() throws OpenemsException {
		return parse(this.run("/usr/bin/sudo", "-n", HELPER, "status"));
	}

	@Override
	public BmsJournalLimits configure(BmsJournalLimits limits) throws OpenemsException {
		validate(limits);
		return parse(this.run("/usr/bin/sudo", "-n", HELPER, "configure",
				Integer.toString(limits.maximumUseMiB()), Integer.toString(limits.keepFreeMiB()),
				Integer.toString(limits.maximumFileSizeMiB()), Integer.toString(limits.maximumFiles()),
				Integer.toString(limits.retentionDays()), Integer.toString(limits.rateLimitIntervalSeconds()),
				Integer.toString(limits.rateLimitBurst())));
	}

	static void validate(BmsJournalLimits value) {
		range(value.maximumUseMiB(), 32, 2048, "maximumUseMiB");
		range(value.keepFreeMiB(), 128, 8192, "keepFreeMiB");
		range(value.maximumFileSizeMiB(), 4, 256, "maximumFileSizeMiB");
		if (value.maximumFileSizeMiB() > value.maximumUseMiB()) {
			throw new IllegalArgumentException("maximumFileSizeMiB must not exceed maximumUseMiB");
		}
		range(value.maximumFiles(), 2, 64, "maximumFiles");
		range(value.retentionDays(), 1, 90, "retentionDays");
		range(value.rateLimitIntervalSeconds(), 1, 300, "rateLimitIntervalSeconds");
		range(value.rateLimitBurst(), 100, 100_000, "rateLimitBurst");
	}

	private static void range(int value, int minimum, int maximum, String field) {
		if (value < minimum || value > maximum) {
			throw new IllegalArgumentException(field + " must be between " + minimum + " and " + maximum);
		}
	}

	protected String run(String... command) throws OpenemsException {
		java.nio.file.Path output = null;
		Process process = null;
		try {
			output = Files.createTempFile("bms-journal-", ".json");
			process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
			if (!process.waitFor(20, TimeUnit.SECONDS)) throw new OpenemsException("Journal helper timed out");
			if (process.exitValue() != 0) throw new OpenemsException("Journal helper rejected the request");
			if (Files.size(output) > 16_384) throw new OpenemsException("Invalid journal helper response");
			return Files.readString(output);
		} catch (IOException e) {
			throw new OpenemsException("Unable to execute journal helper");
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new OpenemsException("Journal helper was interrupted");
		} finally {
			if (process != null && process.isAlive()) process.destroyForcibly();
			if (output != null) try { Files.deleteIfExists(output); } catch (IOException ignored) { }
		}
	}

	static BmsJournalLimits parse(String output) throws OpenemsException {
		try {
			var json = JsonParser.parseString(output).getAsJsonObject();
			var result = new BmsJournalLimits(integer(json, "maximumUseMiB"), integer(json, "keepFreeMiB"),
					integer(json, "maximumFileSizeMiB"), integer(json, "maximumFiles"),
					integer(json, "retentionDays"), integer(json, "rateLimitIntervalSeconds"),
					integer(json, "rateLimitBurst"));
			validate(result);
			return result;
		} catch (RuntimeException e) {
			throw new OpenemsException("Invalid journal helper response");
		}
	}

	private static int integer(JsonObject json, String key) {
		var value = json.get(key);
		if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
			throw new IllegalArgumentException();
		}
		return value.getAsBigDecimal().intValueExact();
	}
}
