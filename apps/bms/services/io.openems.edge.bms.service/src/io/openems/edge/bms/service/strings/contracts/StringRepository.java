package io.openems.edge.bms.service.strings.contracts;

import io.openems.edge.bms.service.strings.model.PersistentStringModels;

import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import io.openems.edge.bms.service.strings.model.PersistentStringModels.Definition;

public interface StringRepository {
	default boolean requiresNominalVoltages() {
		return false;
	}

	List<Definition> list() throws SQLException;
	Optional<Definition> findByIndex(int stringIndex) throws SQLException;
	Definition synchronize(io.openems.edge.bms.service.strings.model.BmsStringModels.Definition definition) throws SQLException;
	default Definition synchronize(io.openems.edge.bms.service.strings.model.BmsStringModels.Definition definition,
			Long expectedVersion, UUID actor) throws SQLException {
		return this.synchronize(definition);
	}
	default Long currentConfigVersion(int stringIndex) throws SQLException {
		return null;
	}
	void delete(Definition definition) throws SQLException;

	default void delete(Definition definition, UUID actor) throws SQLException {
		this.delete(definition);
	}
}
