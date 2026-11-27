package io.openems.edge.bms.service.monitoring.contracts;

import java.sql.SQLException;

import com.google.gson.JsonObject;
import io.openems.edge.bms.service.monitoring.model.AlarmPolicy;
import io.openems.edge.bms.service.reference.model.ApprovedTestReference;

/** JDBC-backed commands and an immutable cycle-safe cache. */
public interface AlarmPolicyService {
	AlarmPolicy get(String stringKey) throws SQLException;
	AlarmPolicy save(String stringKey, long expectedVersion, AlarmPolicy.Mode mode,
			AlarmPolicy.Thresholds thresholds, String actor) throws SQLException;
	JsonObject listChanges(String stringKey, int limit) throws SQLException;
	/** Never performs I/O. Returns defaults only until an actual policy is loaded. */
	AlarmPolicy cached(String stringKey);
	/** Rated capacity from the same background cache; never queries JDBC on the cycle. */
	default double cachedRatedCapacityAh(String stringKey) { return Double.NaN; }
	record CachedConfiguration(AlarmPolicy policy, double ratedCapacityAh, boolean usesApprovedTestReference,
			ApprovedTestReference testReference, double configuredFloatVoltageV) {
		public CachedConfiguration(AlarmPolicy policy, double ratedCapacityAh) {
			this(policy, ratedCapacityAh, false, null, Double.NaN);
		}
	}
	default CachedConfiguration cachedConfiguration(String key) { return new CachedConfiguration(cached(key),cachedRatedCapacityAh(key)); }
}
