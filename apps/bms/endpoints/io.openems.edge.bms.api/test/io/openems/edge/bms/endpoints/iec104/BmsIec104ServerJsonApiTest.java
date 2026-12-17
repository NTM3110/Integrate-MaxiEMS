package io.openems.edge.bms.endpoints.iec104;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

public class BmsIec104ServerJsonApiTest {

	@Test
	public void updateAllowsOmittedBindAddressAndStillAcceptsExplicitAddress() {
		var params = new JsonObject();
		params.addProperty("enabled", true);
		params.addProperty("tcpPort", 2404);
		assertNull(BmsIec104ServerJsonApi.settings(params).bindAddress());

		params.addProperty("bindAddress", "127.0.0.1");
		assertEquals("127.0.0.1", BmsIec104ServerJsonApi.settings(params).bindAddress());
		params.add("bindAddress", JsonNull.INSTANCE);
		assertThrows(IllegalArgumentException.class, () -> BmsIec104ServerJsonApi.settings(params));
	}
}
