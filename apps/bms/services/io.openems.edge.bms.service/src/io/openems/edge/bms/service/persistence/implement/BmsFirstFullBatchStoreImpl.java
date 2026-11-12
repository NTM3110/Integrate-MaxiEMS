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
				var r3 = this.database.usesR3Schema();
				var expected = new TreeSet<String>();
				try (var query = connection.prepareStatement(
						r3 ? """
						SELECT s.string_key, v.cell_count FROM bms.battery_string s
						JOIN bms.battery_string_config_version v ON (v.string_id,v.id)=(s.id,s.current_config_version_id)
						WHERE s.config_present AND v.bridge_id=? FOR SHARE OF s
						""" : "SELECT string_key, cell_count FROM bms.bms_string WHERE bridge_id = ? FOR SHARE")) {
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
				if (r3) {
					saveR3(connection, bridgeId, batch, expected);
					connection.commit();
					return true;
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
	private static void saveR3(java.sql.Connection connection, String bridgeId, CompletedBatch batch,
			TreeSet<String> expected) throws java.sql.SQLException {
		var generation = UUID.fromString(batch.generation());
		var sources = connection.createArrayOf("text", expected.toArray(String[]::new));
		try (var statement = connection.prepareStatement("""
				INSERT INTO bms.bridge_checkpoint
				    (bridge_id,startup_epoch,source_set_revision,generation,batch_id,completed_at,source_ids)
				VALUES (?, ?, 1, ?, ?, ?, ?)
				ON CONFLICT (bridge_id) DO UPDATE SET startup_epoch=excluded.startup_epoch,
				    generation=excluded.generation, batch_id=excluded.batch_id, completed_at=excluded.completed_at,
				    source_set_revision=bms.bridge_checkpoint.source_set_revision +
				        CASE WHEN bms.bridge_checkpoint.source_ids IS DISTINCT FROM excluded.source_ids THEN 1 ELSE 0 END,
				    source_ids=excluded.source_ids
				""")) {
			statement.setString(1, bridgeId);
			statement.setObject(2, generation);
			statement.setObject(3, generation);
			statement.setLong(4, batch.batchId());
			statement.setTimestamp(5, new Timestamp(batch.completedAt()));
			statement.setArray(6, sources);
			statement.executeUpdate();
		} finally {
			sources.free();
		}
	}

}
