package io.openems.edge.bms.service.strings.implement.persistence.repository;

import io.openems.edge.bms.service.strings.contracts.StringRepository;

import io.openems.edge.bms.service.strings.model.PersistentStringModels;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;

import io.openems.edge.bms.service.persistence.implement.BmsDatabase;
import io.openems.edge.bms.service.persistence.implement.StringConfigVersionStore;
import io.openems.edge.bms.service.strings.model.PersistentStringModels.Definition;

@Component(name = "io.openems.edge.bms.platform.strings.PostgresStringRepository", service = StringRepository.class)
public class PostgresStringRepository implements StringRepository {

	@Reference
	private BmsDatabase database;

	@Override
	public boolean requiresNominalVoltages() {
		return this.database.usesR3Schema();
	}

	@Override
	public List<Definition> list() throws SQLException {
		if (this.database.usesR3Schema()) {
			return new R3StringRepository(this.database).list();
		}
		try (var connection = this.database.getConnection();
				var statement = connection.prepareStatement("""
					SELECT s.* FROM bms.bms_string s
					WHERE s.config_present
					ORDER BY s.string_index
					""" );
				var result = statement.executeQuery()) {
			var definitions = new ArrayList<Definition>();
			while (result.next()) definitions.add(map(result));
			return definitions;
		}
	}

	@Override
	public Optional<Definition> findByIndex(int stringIndex) throws SQLException {
		if (this.database.usesR3Schema()) {
			return new R3StringRepository(this.database).findByIndex(stringIndex);
		}
		try (var connection = this.database.getConnection();
				var statement = connection.prepareStatement("""
					SELECT s.* FROM bms.bms_string s WHERE s.config_present AND s.string_index = ?
					""")) {
			statement.setInt(1, stringIndex);
			try (var result = statement.executeQuery()) { return result.next() ? Optional.of(map(result)) : Optional.empty(); }
		}
	}

	@Override
	public Definition synchronize(io.openems.edge.bms.service.strings.model.BmsStringModels.Definition source)
			throws SQLException {
		return this.synchronize(source, null, null);
	}

	@Override
	public Definition synchronize(io.openems.edge.bms.service.strings.model.BmsStringModels.Definition source,
			Long expectedVersion, UUID actor) throws SQLException {
		if (this.database.usesR3Schema()) {
			return new R3StringRepository(this.database).synchronize(source, expectedVersion, actor);
		}
		var key = source.id();
		try (var connection = this.database.getConnection()) {
			connection.setAutoCommit(false);
			try {
				var id = resolveIdentity(connection, source.stringIndex(), key);
				if (expectedVersion != null && !expectedVersion.equals(configVersion(connection, source.stringIndex()))) {
					throw new SQLException("String configuration changed. Reload the form and try again.", "40001");
				}
				try (var upsert = connection.prepareStatement("""
						INSERT INTO bms.bms_string(id, string_index, string_key, display_name, cell_count, brand, model,
							capacity_ah, bridge_id, start_ta_unit_id, cutoff_voltage, float_voltage, boost_voltage,
							rated_resistance_uohm,soc_checkpoint_policy,float_voltage_tolerance_v,boost_voltage_tolerance_v)
						VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
						ON CONFLICT (id) DO UPDATE SET string_index=EXCLUDED.string_index,
							string_key=EXCLUDED.string_key, display_name=EXCLUDED.display_name,
							cell_count=EXCLUDED.cell_count, brand=EXCLUDED.brand, model=EXCLUDED.model,
							capacity_ah=EXCLUDED.capacity_ah, bridge_id=EXCLUDED.bridge_id,
							start_ta_unit_id=EXCLUDED.start_ta_unit_id, cutoff_voltage=EXCLUDED.cutoff_voltage,
							float_voltage=EXCLUDED.float_voltage, boost_voltage=EXCLUDED.boost_voltage,
							rated_resistance_uohm=EXCLUDED.rated_resistance_uohm,
							float_voltage_tolerance_v=EXCLUDED.float_voltage_tolerance_v, boost_voltage_tolerance_v=EXCLUDED.boost_voltage_tolerance_v,
							soc_checkpoint_policy=EXCLUDED.soc_checkpoint_policy, config_present=true, updated_at=now()
						""")) {
					upsert.setObject(1, id); upsert.setInt(2, source.stringIndex()); upsert.setString(3, key);
					upsert.setString(4, source.stringName()); upsert.setInt(5, source.cellQty());
					upsert.setString(6, source.cellBrand()); upsert.setString(7, source.cellModel());
					upsert.setDouble(8, source.ratedCapacity()); upsert.setString(9, source.bridgeId());
					upsert.setInt(10, source.startTaUnitId()); upsert.setDouble(11, source.cutoffVoltage());
					upsert.setDouble(12, source.floatVoltage()); upsert.setDouble(13, source.boostVoltage());
					upsert.setDouble(14, source.rNew()); upsert.setString(15, source.socCheckpointPolicy().name());
					upsert.setDouble(16, source.floatVoltageToleranceV()); upsert.setDouble(17, source.boostVoltageToleranceV());
					upsert.executeUpdate();
				}
				StringConfigVersionStore.captureCurrent(connection, id, actor);
				connection.commit();
				return new Definition(id, source.stringIndex(), key, source.stringName(), source.cellQty(),
						source.cellBrand(), source.cellModel(), source.ratedCapacity(), source.cutoffVoltage(),
						source.floatVoltage(), source.boostVoltage(), source.rNew(),
						0, 0, 0, 0, source.bridgeId(),
						source.startTaUnitId(), source.socCheckpointPolicy(), source.floatVoltageToleranceV(), source.boostVoltageToleranceV());
			} catch (SQLException e) {
				connection.rollback();
				throw e;
			}
		}
	}

	@Override
	public Long currentConfigVersion(int stringIndex) throws SQLException {
		if (this.database.usesR3Schema()) {
			return new R3StringRepository(this.database).currentConfigVersion(stringIndex);
		}
		try (var connection = this.database.getConnection()) {
			return configVersion(connection, stringIndex);
		}
	}

	private static Long configVersion(java.sql.Connection connection, int stringIndex) throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT current_config_version_id FROM bms.bms_string WHERE config_present AND string_index = ?
				""")) {
			query.setInt(1, stringIndex);
			try (var row = query.executeQuery()) {
				return row.next() ? row.getObject(1, Long.class) : null;
			}
		}
	}

	@Override
	public void delete(Definition definition) throws SQLException {
		this.delete(definition, null);
	}

	@Override
	public void delete(Definition definition, UUID actor) throws SQLException {
		if (this.database.usesR3Schema()) {
			new R3StringRepository(this.database).delete(definition, actor);
			return;
		}
		try (var connection = this.database.getConnection(); var statement = connection.prepareStatement("""
				UPDATE bms.bms_string SET config_present = false, string_index = NULL, bridge_id = NULL, updated_at = now()
				WHERE id = ?
				""")) {
			statement.setObject(1, definition.id()); statement.executeUpdate();
		}
	}

	static Definition map(ResultSet result) throws SQLException {
		return map(result, null, null);
	}

	static Definition map(ResultSet result, Double nominalCellVoltageV, Integer ratedVoltageV) throws SQLException {
		return new Definition(result.getObject("id", UUID.class), result.getInt("string_index"), result.getString("string_key"),
				result.getString("display_name"), result.getInt("cell_count"), result.getString("brand"), result.getString("model"),
				result.getDouble("capacity_ah"), requiredDouble(result, "cutoff_voltage"),
				requiredDouble(result, "float_voltage"), requiredDouble(result, "boost_voltage"),
				result.getDouble("rated_resistance_uohm"), 0, 0, 0, 0, result.getString("bridge_id"), result.getInt("start_ta_unit_id"),
				io.openems.edge.bms.service.strings.model.SocCheckpointPolicy.parse(result.getString("soc_checkpoint_policy")),
				result.getDouble("float_voltage_tolerance_v"), result.getDouble("boost_voltage_tolerance_v"),
				nominalCellVoltageV, ratedVoltageV);
	}

	private static UUID resolveIdentity(java.sql.Connection connection, int stringIndex, String stringKey)
			throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT id, string_index, string_key, config_present FROM bms.bms_string
				WHERE string_index=? OR string_key=? FOR UPDATE
				""")) {
			query.setInt(1, stringIndex);
			query.setString(2, stringKey);
			try (var result = query.executeQuery()) {
				UUID id = null;
				while (result.next()) {
					if (id != null || !stringKey.equals(result.getString("string_key"))
							|| (result.getBoolean("config_present") && result.getInt("string_index") != stringIndex)) {
						throw new SQLException("String identity conflicts with an existing PostgreSQL row");
					}
					id = result.getObject("id", UUID.class);
				}
				return id == null ? UUID.randomUUID() : id;
			}
		}
	}

	private static double requiredDouble(ResultSet result, String column) throws SQLException {
		var value = result.getBigDecimal(column);
		if (value == null) {
			throw new SQLException("BMS string column [" + column + "] is NULL; reconcile it from ConfigAdmin");
		}
		return value.doubleValue();
	}
}
