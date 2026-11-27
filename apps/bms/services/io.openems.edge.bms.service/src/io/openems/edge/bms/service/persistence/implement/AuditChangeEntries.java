package io.openems.edge.bms.service.persistence.implement;

import java.sql.PreparedStatement;
import java.sql.SQLException;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Projects the common Asset and Alarm audit history response. */
public final class AuditChangeEntries {
	private AuditChangeEntries() {
	}

	public static void validateLimit(int limit) {
		if (limit < 1 || limit > 500) throw new IllegalArgumentException("limit must be between 1 and 500");
	}

	public static JsonObject empty() {
		var result = new JsonObject();
		result.add("entries", new JsonArray());
		return result;
	}

	/**
	 * Reads action id, timestamp, actor display name and JSON diff in that order.
	 */
	public static JsonObject read(PreparedStatement query) throws SQLException {
		var result = empty();
		var entries = result.getAsJsonArray("entries");
		try (var rows = query.executeQuery()) {
			while (rows.next()) {
				var entry = new JsonObject();
				entry.addProperty("actionId", Long.toString(rows.getLong(1)));
				entry.addProperty("recordedAt", rows.getTimestamp(2).toInstant().toString());
				entry.addProperty("actorName", rows.getString(3));
				entry.add("changes", JsonParser.parseString(rows.getString(4)));
				entries.add(entry);
			}
		}
		return result;
	}
}
