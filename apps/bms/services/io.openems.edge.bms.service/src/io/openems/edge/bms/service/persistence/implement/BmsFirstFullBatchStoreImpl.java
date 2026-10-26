package io.openems.edge.bms.service.persistence.implement;

import java.sql.Timestamp;
import java.util.TreeSet;
import java.util.UUID;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.slf4j.LoggerFactory;

import io.openems.edge.bms.bridge.modbus.api.BmsFirstFullBatchStore;
import io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.CompletedBatch;
import io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.Outcome;

@Component(service = BmsFirstFullBatchStore.class)
public class BmsFirstFullBatchStoreImpl implements BmsFirstFullBatchStore {
	@Reference
	private BmsDatabase database;

	@Override
	public boolean save(String bridgeId, CompletedBatch batch) {
		if (!this.database.isAvailable() || batch.outcomes().isEmpty()
				|| batch.outcomes().values().stream().anyMatch(value -> value != Outcome.SUCCESS)) {
			return false;
		}
		try (var connection = this.database.getConnection()) {
			connection.setAutoCommit(false);
			try {
				var expected = new TreeSet<String>();
				try (var query = connection.prepareStatement(
						"SELECT string_key, cell_count FROM bms.bms_string WHERE bridge_id = ? FOR SHARE")) {
					query.setString(1, bridgeId);
					try (var rows = query.executeQuery()) {
						while (rows.next()) {
							var key = rows.getString(1);
							expected.add("bmsHuasuTc-" + key);
							for (int cell = 1; cell <= rows.getInt(2); cell++) {
								expected.add("bmsHuasuTa-" + key + "-cell" + cell);
							}
						}
					}
				}
				if (expected.isEmpty() || !batch.outcomes().keySet().equals(expected)) {
					connection.rollback();
					return false;
				}
				try (var statement = connection.prepareStatement("""
						INSERT INTO bms.first_full_acquisition_batch
						(bridge_id, generation, batch_id, completed_at, source_ids) VALUES (?, ?, ?, ?, ?)
						ON CONFLICT (bridge_id) DO UPDATE SET generation = EXCLUDED.generation,
						batch_id = EXCLUDED.batch_id, completed_at = EXCLUDED.completed_at,
						source_ids = EXCLUDED.source_ids
						""")) {
					statement.setString(1, bridgeId);
					statement.setObject(2, UUID.fromString(batch.generation()));
					statement.setLong(3, batch.batchId());
					statement.setTimestamp(4, new Timestamp(batch.completedAt()));
					statement.setString(5, String.join(",", expected));
					statement.executeUpdate();
				}
				connection.commit();
				return true;
			} catch (Exception e) {
				connection.rollback();
				throw e;
			}
		} catch (Exception e) {
			LoggerFactory.getLogger(getClass()).warn("Unable to persist first full BMS batch for {}", bridgeId, e);
			return false;
		}
	}
}
