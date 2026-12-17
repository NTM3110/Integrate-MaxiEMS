package io.openems.edge.bms.service.maintenance.contracts;

import java.sql.SQLException;

/** Persistent software correction of the signed raw current of TC module 206. */
public interface TcCurrentOffsetService {

	int TC_UNIT_ID = 206;

	/**
	 * Gets the cached offset in signed raw units. A port without a setting or a
	 * bridge outside the onboard port set has offset zero.
	 *
	 * @param bridgeId the configured bridge identifier
	 * @return the offset to add after decoding the raw current's sign
	 * @throws IllegalStateException if the R3 offsets have not yet loaded and
	 *         cannot be read from PostgreSQL
	 */
	int offsetRaw(String bridgeId);

	/**
	 * Replaces the offset on one onboard port and publishes it after commit.
	 *
	 * @param bridgeId the configured bridge identifier
	 * @param offsetRaw the signed offset in raw units
	 * @return the committed offset
	 * @throws SQLException if PostgreSQL cannot store the offset
	 */
	int saveOffsetRaw(String bridgeId, int offsetRaw) throws SQLException;

	/**
	 * Restores zero offset on all three onboard ports in one transaction.
	 *
	 * @throws SQLException if PostgreSQL cannot commit the reset
	 */
	void resetAllOffsets() throws SQLException;
}
