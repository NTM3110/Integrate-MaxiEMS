package io.openems.edge.bms.service.email.implement;

import io.openems.edge.bms.service.email.contracts.EmailTransport;



import io.openems.edge.bms.service.email.contracts.EmailAlertService;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

public class EmailAlertServiceImplTest {

	private static final EmailAlertService.Settings VALID = new EmailAlertService.Settings(true, "mail.example.com", 587,
			"starttls", "operator", false, "bms@example.com", "MaxiEMS", List.of("team@example.com"),
			List.of("missing-stale-data"), true, 60);

	@Test
	public void passwordIsOnlyRepresentedByPresenceBit() {
		var response = EmailAlertServiceImpl.view(VALID, "secret-value");
		assertTrue(response.passwordConfigured());
		assertFalse(response.toString().contains("secret-value"));
	}

	@Test
	public void disabledEmailCanBeRestoredToUnconfiguredDefaults() {
		EmailAlertServiceImpl.validate(new EmailAlertService.Settings(false, "", 25, "plain", "", false,
				"", "", List.of(), List.of(), true, 60), "");
		assertThrows(IllegalArgumentException.class, () -> EmailAlertServiceImpl.validate(
				new EmailAlertService.Settings(true, "", 25, "plain", "", false, "", "", List.of(),
						List.of(), true, 60), ""));
	}

	@Test
	public void rejectsUnsafeAndInconsistentSmtpSettingsBeforeDelivery() {
		EmailAlertServiceImpl.validate(new EmailAlertService.Settings(true, "mail.example.com", 25, "plain", "", false,
				"bms@example.com", "MaxiEMS", List.of("team@example.com"), List.of("high-resistance", "high-temperature", "low-voltage", "high-voltage", "missing-stale-data"), true, 60), "");
		assertThrows(IllegalArgumentException.class, () -> EmailAlertServiceImpl.validate(VALID, ""));
		assertThrows(IllegalArgumentException.class, () -> EmailAlertServiceImpl.validate(new EmailAlertService.Settings(true, "mail\r\nBcc:x", 25, "plain", "", false, "bms@example.com", "MaxiEMS", List.of("team@example.com"), List.of("missing-stale-data"), true, 60), ""));
		assertThrows(IllegalArgumentException.class, () -> EmailAlertServiceImpl.validate(new EmailAlertService.Settings(true, "mail relay.example.com", 25, "plain", "", false, "bms@example.com", "MaxiEMS", List.of("team@example.com"), List.of("missing-stale-data"), true, 60), ""));
		assertThrows(IllegalArgumentException.class, () -> EmailAlertServiceImpl.validate(new EmailAlertService.Settings(true, "mail.example.com", 25, "plain", "", false, "bms@example.com", "MaxiEMS", List.of("team@example.com"), List.of("communication-loss"), true, 60), ""));
	}

    @Test public void legacyCategoriesReadBackAsStableAlarmTypes() {
        var response=EmailAlertServiceImpl.view(VALID, "");
        assertEquals(List.of("SENSOR_MODULE_FAILURE"),response.categories());
        var thresholds=new EmailAlertService.Settings(true,"mail.example.com",25,"plain","",false,"bms@example.com","BMS",List.of("team@example.com"),List.of("high-temperature"),true,60);
        assertEquals(List.of("CELL_TEMPERATURE","HIGH_AMBIENT_TEMPERATURE"),EmailAlertServiceImpl.view(thresholds,"").categories());
    }
}
