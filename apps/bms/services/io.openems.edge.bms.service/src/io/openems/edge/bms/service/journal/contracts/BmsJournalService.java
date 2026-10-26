package io.openems.edge.bms.service.journal.contracts;

import io.openems.common.exceptions.OpenemsException;
import io.openems.edge.bms.service.journal.model.BmsJournalLimits;

public interface BmsJournalService {
	BmsJournalLimits status() throws OpenemsException;
	BmsJournalLimits configure(BmsJournalLimits limits) throws OpenemsException;
}
