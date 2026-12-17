package io.openems.edge.bms.service.iec104.implement;

import static io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.CONFIG_PID;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Dictionary;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;
import org.osgi.service.cm.Configuration;
import org.osgi.service.cm.ConfigurationAdmin;

import io.openems.edge.bms.service.iec104.contracts.BmsIec104ServerRuntime;
import io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.RuntimeState;
import io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.Settings;
import io.openems.edge.bms.service.iec104.model.BmsIec104ServerModels.Status;

public class BmsIec104ServerServiceImplTest {

	@Test
	public void omittedBindAddressUsesWildcardForNewServersAndKeepsSavedAddresses() throws Exception {
		var service = new BmsIec104ServerServiceImpl();
		var admin = mock(ConfigurationAdmin.class);
		var configuration = mock(Configuration.class);
		var runtime = mock(BmsIec104ServerRuntime.class);
		var saved = new AtomicReference<Dictionary<String, Object>>();
		when(admin.getConfiguration(CONFIG_PID, "?")).thenReturn(configuration);
		when(configuration.getProperties()).thenAnswer(call -> saved.get());
		doAnswer(call -> {
			saved.set(call.getArgument(0));
			return null;
		}).when(configuration).update(any());
		when(runtime.runtimeState()).thenReturn(new RuntimeState(new Settings(false, "0.0.0.0", 2404),
				Status.DISABLED, null, 0));
		when(runtime.pointMap()).thenReturn(List.of());
		setReference(service, "configurationAdmin", admin);
		setReference(service, "runtime", runtime);

		assertEquals(new Settings(false, "0.0.0.0", 2404), service.get().settings());
		assertEquals(new Settings(true, "0.0.0.0", 2405),
				service.update(new Settings(true, null, 2405)).settings());

		service.update(new Settings(true, "127.0.0.1", 2405));
		assertEquals(new Settings(false, "127.0.0.1", 2406),
				service.update(new Settings(false, null, 2406)).settings());
		assertThrows(IllegalArgumentException.class, () -> service.update(new Settings(true, "localhost", 2407)));
		assertEquals(new Settings(false, "127.0.0.1", 2406), service.get().settings());
	}

	private static void setReference(BmsIec104ServerServiceImpl service, String name, Object value) throws Exception {
		var field = BmsIec104ServerServiceImpl.class.getDeclaredField(name);
		field.setAccessible(true);
		field.set(service, value);
	}
}
