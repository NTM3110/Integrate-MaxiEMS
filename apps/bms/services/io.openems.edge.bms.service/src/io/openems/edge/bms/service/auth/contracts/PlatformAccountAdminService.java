package io.openems.edge.bms.service.auth.contracts;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal;
import io.openems.edge.bms.service.auth.model.PlatformRole;

public interface PlatformAccountAdminService {

	record Account(UUID id, String username, String name, boolean enabled, Set<PlatformRole> roles) {
		public Account {
			roles = Set.copyOf(roles);
		}
	}

	List<Account> listAccounts(AuthenticatedPrincipal actor) throws SQLException;

	Account createAccount(AuthenticatedPrincipal actor, String username, String name, char[] password,
			Set<PlatformRole> roles) throws SQLException;

	Account updateAccount(AuthenticatedPrincipal actor, UUID id, boolean enabled, Set<PlatformRole> roles)
			throws SQLException;

	void deleteAccount(AuthenticatedPrincipal actor, UUID id) throws SQLException;
}
