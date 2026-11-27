package io.openems.edge.common.jsonapi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.file.Files;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class JournalRequestTraceTest {
	@Rule
	public final TemporaryFolder temporary = new TemporaryFolder();

	@Test
	public void defaultsToDisabledAndPersistsBothModes() throws Exception {
		var setting = this.temporary.getRoot().toPath().resolve("data/maxiems-request-trace");
		assertFalse(JournalRequestTrace.readSetting(setting));
		JournalRequestTrace.writeSetting(setting, true);
		assertTrue(JournalRequestTrace.readSetting(setting));
		JournalRequestTrace.writeSetting(setting, false);
		assertFalse(JournalRequestTrace.readSetting(setting));
		Files.writeString(setting, "invalid");
		assertThrows(IOException.class, () -> JournalRequestTrace.readSetting(setting));
	}

	@Test
	public void onlyPrintsBoundedMethodNames() {
		assertEquals("bms.tools.system.reboot", JournalRequestTrace.safeMethod("bms.tools.system.reboot"));
		assertEquals("<invalid>", JournalRequestTrace.safeMethod("invalid\nmethod"));
		assertEquals("<invalid>", JournalRequestTrace.safeMethod("a".repeat(129)));
	}
}
