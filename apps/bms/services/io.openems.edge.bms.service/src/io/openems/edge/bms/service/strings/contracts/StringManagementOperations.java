package io.openems.edge.bms.service.strings.contracts;

import java.util.List;
import java.util.UUID;
import java.sql.SQLException;

import io.openems.edge.bms.service.strings.model.BmsStringModels.Definition;
import io.openems.edge.bms.service.strings.model.BmsStringModels.Detail;

/** Public feature boundary; implementations and JDBC remain in Platform. */
public interface StringManagementOperations {
	record Readiness(String operationId, int stringIndex, long generation, String operation, int expectedCellCount,
			String bridgeId, long startedAt, Long configAdminCompletedAt, Long componentsAvailableAt,
			Long firstTaReadAt, Long firstTcReadAt, Long completeReadAt, Long calculatorSnapshotAt,
			boolean complete, List<Integer> successfulTaIds, List<Integer> pendingTaIds, List<Integer> failedTaIds,
			String tcState, int calculatorFailureCount, int observedFailureCount, int restartCount) {
	}

	record RuntimeHealth(int expectedCellCount, boolean componentsReady, List<Integer> readyTaComponentIndices,
			boolean tcComponentReady, int availableTaCount, String tcDataState, Long snapshotSequence,
			Long snapshotCapturedAt) { }

	default RuntimeHealth runtimeHealth(int stringIndex) throws Exception { return null; }

	Detail create(Definition request) throws Exception;

	Detail update(Definition request) throws Exception;

	record VersionedDefinition(Definition definition, Long configVersionId) {
	}

	default Detail create(Definition request, UUID actor) throws Exception {
		return this.create(request);
	}

	default Detail update(Definition request, Long expectedVersion, UUID actor) throws Exception {
		return this.update(request);
	}

	List<Definition> list() throws Exception;

	default List<VersionedDefinition> listVersioned() throws Exception {
		return this.list().stream().map(definition -> new VersionedDefinition(definition, null)).toList();
	}

	Detail getData(int stringIndex) throws Exception;

	Readiness readiness(int stringIndex);

	void reconcile() throws SQLException;

	void delete(int stringIndex) throws Exception;

	default void delete(int stringIndex, UUID actor) throws Exception {
		this.delete(stringIndex);
	}
}
