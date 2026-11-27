package io.openems.edge.bms.service.system.implement;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import org.junit.Test;
import io.openems.common.exceptions.OpenemsException;

public class BmsSystemServiceImplTest {
	@Test
	public void restartUsesOnlyFixedSudoHelperActionAndRebootIsUnchanged() throws Exception {
		var service = new BmsSystemServiceImpl() {
			@Override protected void run(String label, String... command) {
				assertArrayEquals(new String[] {"/usr/bin/sudo", "-n", "/usr/local/sbin/maxiems-system-helper",
						label.equals("Reboot") ? "reboot" : "restart-kiosk"}, command);
			}
		};
		service.restartKiosk(); service.reboot();
	}
	@Test
	public void commandFailurePropagatesToApi() {
		var service = new BmsSystemServiceImpl() {
			@Override protected void run(String label, String... command) throws OpenemsException {
				throw new OpenemsException(label + " rejected");
			}
		};
		assertEquals("Kiosk browser restart rejected", assertThrows(OpenemsException.class, service::restartKiosk).getMessage());
	}
}
