package io.openems.edge.bms.service.discharge.contracts;

import com.google.gson.JsonObject;

/** Read-only historical discharge projections; new work uses Calibration Event. */
public interface DischargeQueryService {
	JsonObject events();
	JsonObject samples(int eventId);
	JsonObject config();
	JsonObject curve(int stringIndex);
}
