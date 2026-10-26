package io.openems.edge.bms.service.journal.implement;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

import io.openems.common.exceptions.OpenemsException;
import io.openems.edge.bms.service.journal.model.BmsJournalLimits;

public class BmsJournalServiceImplTest {
	private static final BmsJournalLimits DEFAULTS = new BmsJournalLimits(128, 1024, 16, 8, 7, 30, 5000);

	@Test
	public void configureUsesSevenSeparateValidatedArgumentsAndAuthoritativeReadback() throws Exception {
		var service = new BmsJournalServiceImpl() {
			@Override
			protected String run(String... command) {
				assertArrayEquals(new String[] { "/usr/bin/sudo", "-n", "/usr/local/sbin/maxiems-journal-helper",
						"configure", "128", "1024", "16", "8", "7", "30", "5000" }, command);
				return json();
			}
		};
		assertEquals(DEFAULTS, service.configure(DEFAULTS));
	}

	@Test
	public void rejectsOutOfRangeAndMalformedResponses() {
		assertThrows(IllegalArgumentException.class,
				() -> BmsJournalServiceImpl.validate(new BmsJournalLimits(31, 1024, 16, 8, 7, 30, 5000)));
		assertThrows(IllegalArgumentException.class,
				() -> BmsJournalServiceImpl.validate(new BmsJournalLimits(128, 1024, 129, 8, 7, 30, 5000)));
		assertThrows(OpenemsException.class, () -> BmsJournalServiceImpl.parse("error"));
		assertThrows(OpenemsException.class, () -> BmsJournalServiceImpl.parse(json().replace("5000", "1.5")));
	}

	private static String json() {
		return "{\"maximumUseMiB\":128,\"keepFreeMiB\":1024,\"maximumFileSizeMiB\":16,"
				+ "\"maximumFiles\":8,\"retentionDays\":7,\"rateLimitIntervalSeconds\":30,"
				+ "\"rateLimitBurst\":5000}";
	}
}
