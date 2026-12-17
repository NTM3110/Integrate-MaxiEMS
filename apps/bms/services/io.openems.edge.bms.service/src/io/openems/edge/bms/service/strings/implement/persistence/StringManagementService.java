package io.openems.edge.bms.service.strings.implement.persistence;

import static io.openems.edge.bms.service.strings.model.BmsStringModels.MAX_CELL_QUANTITY;

import io.openems.edge.bms.service.strings.contracts.StringManagementOperations;
import io.openems.edge.bms.service.strings.contracts.StringRepository;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;

import io.openems.edge.bms.service.strings.contracts.BmsStringManager;
import io.openems.edge.bms.service.strings.contracts.StringManagementOperations.Readiness;
import io.openems.edge.bms.service.strings.implement.lifecycle.BmsStringDataReader;
import io.openems.edge.bms.service.strings.implement.lifecycle.BmsStringReadinessDiagnostics;
import io.openems.edge.bms.service.strings.model.BmsStringModels.Definition;
import io.openems.edge.bms.service.strings.model.BmsStringModels.Detail;

/** Coordinates PostgreSQL business records and native OpenEMS TA/TC configuration. */
@Component(name = "io.openems.edge.bms.platform.strings.StringManagementService", service = { StringManagementService.class, StringManagementOperations.class })
public class StringManagementService implements StringManagementOperations {

	@Reference
	private BmsStringManager stringManager;
	@Reference
	private StringRepository repository;
	@Reference
	private BmsStringDataReader dataReader;
	@Reference
	private BmsStringReadinessDiagnostics readinessDiagnostics;
	@Reference
	private io.openems.edge.bms.service.strings.implement.lifecycle.BmsStringRuntimeHealthDiagnostics runtimeHealthDiagnostics;

	public synchronized Detail create(Definition request) throws Exception {
		return this.create(request, null);
	}

	@Override
	public synchronized Detail create(Definition request, UUID actor) throws Exception {
		if (request.stringIndex() < 1) {
			throw new IllegalArgumentException("String ID must use a positive index, for example str1");
		}
		if (this.stringManager.list().stream().anyMatch(value -> value.stringIndex() == request.stringIndex())) {
			throw new IllegalArgumentException("String ID str" + request.stringIndex() + " already exists");
		}
		var canonical = withStringName(request, "str" + request.stringIndex());
		this.validate(canonical, actor);
		return this.dataReader.read(this.stringManager.create(canonical, actor));
	}

	@Override
	public synchronized Detail update(Definition request) throws Exception {
		return this.update(request, null, null);
	}

	@Override
	public synchronized Detail update(Definition request, Long expectedVersion, UUID actor) throws Exception {
		if (request.stringIndex() < 1) {
			throw new IllegalArgumentException("String index is required for update");
		}
		var previous = this.stringManager.get(request.stringIndex());
		var definition = withStringName(request, previous.stringName());
		if (request.nominalCellVoltageV() == null) {
			definition = definition.withNominalVoltages(previous.nominalCellVoltageV(), previous.ratedVoltageV());
		}
		this.validate(definition, actor);
		return this.dataReader.read(this.stringManager.update(definition, expectedVersion, actor));
	}

	public List<Definition> list() throws Exception {
		return this.stringManager.list();
	}

	@Override
	public synchronized List<VersionedDefinition> listVersioned() throws Exception {
		var values = new ArrayList<VersionedDefinition>();
		for (var definition : this.list()) {
			values.add(new VersionedDefinition(definition, this.repository.currentConfigVersion(definition.stringIndex())));
		}
		return values;
	}

	public Detail getData(int stringIndex) throws Exception {
		var definition = this.stringManager.get(stringIndex);
		return this.dataReader.read(definition);
	}

	@Override
	public RuntimeHealth runtimeHealth(int stringIndex) throws Exception {
		return this.runtimeHealthDiagnostics.read(this.stringManager.get(stringIndex));
	}

	@Override
	public Readiness readiness(int stringIndex) {
		var trace = this.readinessDiagnostics.read(stringIndex);
		return trace == null ? null : new Readiness(trace.operationId(), trace.stringIndex(), trace.generation(),
				trace.operation(), trace.expectedCellCount(), trace.bridgeId(), trace.startedAt(),
				trace.configAdminCompletedAt(), trace.componentsAvailableAt(), trace.firstTaReadAt(), trace.firstTcReadAt(),
				trace.completeReadAt(), trace.calculatorSnapshotAt(), trace.complete(), trace.successfulTaIds(),
				trace.pendingTaIds(), trace.failedTaIds(), trace.tcState(), trace.calculatorFailureCount(),
				trace.observedFailureCount(), trace.restartCount());
	}

	/** Explicitly repairs legacy/shadow PostgreSQL rows from core ConfigAdmin. */
	public void reconcile() throws SQLException {
		try {
			this.stringManager.reconcile();
		} catch (SQLException e) {
			throw e;
		} catch (Exception e) {
			throw new SQLException("Failed to synchronize runtime BMS strings", e);
		}
	}

	/** Established persistent definitions used when creating immutable calibration events. */
	public List<io.openems.edge.bms.service.strings.model.PersistentStringModels.Definition> persistentDefinitions()
			throws SQLException {
		return this.repository.list();
	}

	public synchronized void delete(int stringIndex) throws Exception {
		this.delete(stringIndex, null);
	}

	@Override
	public synchronized void delete(int stringIndex, UUID actor) throws Exception {
		this.stringManager.delete(stringIndex, actor);
	}

	private void validate(Definition request, UUID actor) {
		if (actor != null && this.repository.requiresNominalVoltages()) {
			if (request.nominalCellVoltageV() == null) {
				throw new IllegalArgumentException("Select nominal cell and string voltages");
			}
			if (request.chargeCurrentLimitA() == null) {
				throw new IllegalArgumentException("Rated capacity must be finite and positive");
			}
		}
		validateVoltageRange(request.floatVoltage(), request.floatVoltageToleranceV(), "Float");
		validateVoltageRange(request.boostVoltage(), request.boostVoltageToleranceV(), "Boost");
		if (request.stringName() == null || request.stringName().isBlank()) throw new IllegalArgumentException("String name is required");
		if (request.cellQty() < 1 || request.cellQty() > MAX_CELL_QUANTITY) {
			throw new IllegalArgumentException("Cell quantity must be between 1 and " + MAX_CELL_QUANTITY);
		}
		if (request.bridgeId() == null || request.bridgeId().isBlank()) throw new IllegalArgumentException("A dedicated Modbus bridge is required");
		if (request.startTaUnitId() < 1) throw new IllegalArgumentException("Starting TA Modbus unit must be positive");
	}

	private static void validateVoltageRange(double center, double tolerance, String name) {
		if (!Double.isFinite(center) || !Double.isFinite(tolerance) || tolerance < 0 || center - tolerance <= 0 || !Double.isFinite(center + tolerance))
			throw new IllegalArgumentException(name + " voltage must have a finite positive lower bound and non-negative tolerance");
	}

	private static Definition withStringName(Definition request, String stringName) {
		return new Definition(request.stringIndex(), stringName, request.cellQty(), request.cellBrand(),
				request.cellModel(), request.ratedCapacity(), request.cutoffVoltage(), request.floatVoltage(),
				request.boostVoltage(), request.rNew(), request.highResistanceThreshold(),
				request.highTemperatureThreshold(), request.lowVoltageThreshold(), request.highVoltageThreshold(),
				request.bridgeId(), request.startTaUnitId(), request.socCheckpointPolicy(), request.dischargeCurrentDirection(),
				request.floatVoltageToleranceV(), request.boostVoltageToleranceV(), request.nominalCellVoltageV(), request.ratedVoltageV(),
				request.tcCurrentOffsetRaw());
	}
}
