package io.openems.edge.bms.service.keyboard.implement;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import io.openems.common.exceptions.OpenemsException;
import io.openems.edge.bms.service.keyboard.contracts.BmsKeyboardService.Action;

public class BmsKeyboardServiceImplTest {
	@Test public void forceUsesOnlyTheFixedSudoAction() throws Exception {
		var process = mock(Process.class);
		when(process.waitFor(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(true);
		when(process.getInputStream()).thenReturn(new ByteArrayInputStream(new byte[0]));
		var service = new TestService(process);
		var helper = Files.createTempFile("keyboard-helper-test", ".sh");
		try {
			configure(service, helper.toString());
			service.command(Action.FORCE_NORMAL);
			assertArrayEquals(new String[] { "sudo", "-n", helper.toString(), "force-normal" }, service.arguments);
		} finally { Files.delete(helper); }
	}
	@Test public void helperFailureAndTimeoutPropagate() throws Exception {
		var process = mock(Process.class);
		when(process.waitFor(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(true);
		when(process.exitValue()).thenReturn(1);
		when(process.getInputStream()).thenReturn(new ByteArrayInputStream("Controller unavailable".getBytes()));
		var service = new TestService(process);
		var helper = Files.createTempFile("keyboard-helper-test", ".sh");
		try {
			configure(service, helper.toString());
			assertThrows(OpenemsException.class, () -> service.command(Action.FORCE_NORMAL));
			when(process.waitFor(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(false);
			assertThrows(OpenemsException.class, () -> service.command(Action.FORCE_NORMAL));
			verify(process).destroyForcibly();
		} finally { Files.delete(helper); }
	}
	private static void configure(TestService service, String path) throws Exception {
		var config = mock(Config.class); when(config.helperPath()).thenReturn(path);
		var field = BmsKeyboardServiceImpl.class.getDeclaredField("config"); field.setAccessible(true); field.set(service, config);
	}
	private static final class TestService extends BmsKeyboardServiceImpl {
		private final Process process; private String[] arguments;
		TestService(Process process) { this.process = process; }
		@Override protected Process startCommand(String[] arguments) { this.arguments = arguments; return this.process; }
	}
}
