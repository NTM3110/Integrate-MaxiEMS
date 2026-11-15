package io.openems.edge.bms.service.strings.contracts;

import java.util.List;
import java.util.UUID;

import io.openems.edge.bms.service.strings.model.BmsStringModels.Definition;

/**
 * Coordinates the authoritative string component lifecycle with required
 * business persistence without exposing concrete lifecycle or repository
 * implementations to callers.
 *
 * <p>The runtime lifecycle remains the only owner of TA, TC, Calculator and
 * Monitoring configurations.</p>
 */
public interface BmsStringManager {

	Definition create(Definition request) throws Exception;

	Definition update(Definition request) throws Exception;

	default Definition create(Definition request, UUID actor) throws Exception {
		return this.create(request);
	}

	default Definition update(Definition request, Long expectedVersion, UUID actor) throws Exception {
		return this.update(request);
	}

	List<Definition> list() throws Exception;

	Definition get(int stringIndex) throws Exception;

	void reconcile() throws Exception;

	void delete(int stringIndex) throws Exception;

	default void delete(int stringIndex, UUID actor) throws Exception {
		this.delete(stringIndex);
	}
}
