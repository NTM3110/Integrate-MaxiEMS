package io.openems.edge.bms.service.auth.contracts;

import java.time.Instant;
import java.util.Optional;

import io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal;

public interface PlatformAuthenticationService {

	/** expiresAt is null when the session has no automatic expiry. */
	record Login(String token, AuthenticatedPrincipal principal, Instant expiresAt) {
	}

	Optional<Login> authenticate(String username, char[] password);

	boolean isAvailable();

	Optional<AuthenticatedPrincipal> authenticateToken(String token);

	/** Authenticates sessions for session status and password rotation, including recovery sessions. */
	default Optional<AuthenticatedPrincipal> authenticatePasswordChangeToken(String token) {
		return this.authenticateToken(token);
	}

	boolean logout(String token);

	boolean changePassword(AuthenticatedPrincipal principal, char[] oldPassword, char[] newPassword);

	Optional<AuthenticatedPrincipal> updateName(AuthenticatedPrincipal principal, String name);
}
