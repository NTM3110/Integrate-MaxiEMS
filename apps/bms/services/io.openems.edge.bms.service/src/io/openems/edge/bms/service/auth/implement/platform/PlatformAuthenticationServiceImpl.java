package io.openems.edge.bms.service.auth.implement.platform;

import io.openems.edge.bms.service.auth.model.AuthenticatedPrincipal;
import io.openems.edge.bms.service.auth.contracts.PlatformAuthenticationService;
import io.openems.edge.bms.service.auth.contracts.PlatformAccountAdminService;
import io.openems.edge.bms.service.auth.model.PlatformRole;

import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.net.HttpURLConnection;
import java.net.URI;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Base64;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Modified;
import org.osgi.service.component.annotations.Reference;
import org.osgi.service.metatype.annotations.Designate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonParser;

import io.openems.edge.bms.service.persistence.implement.BmsDatabase;

@Component(name = "io.openems.edge.bms.platform.auth.PlatformAuthenticationServiceImpl", service = { PlatformAuthenticationService.class, PlatformAccountAdminService.class, PlatformAuthenticationServiceImpl.class }, immediate = true)
@Designate(ocd = Config.class)
public class PlatformAuthenticationServiceImpl implements PlatformAuthenticationService, PlatformAccountAdminService {

	private static final int SALT_BYTES = 16;
	private static final int HASH_BYTES = 32;
	private static final int PBKDF2_ITERATIONS = 600_000;
	private static final SecureRandom RANDOM = new SecureRandom();

	private final Logger log = LoggerFactory.getLogger(PlatformAuthenticationServiceImpl.class);

	@Reference
	private BmsDatabase database;

	// Preserve the legacy NOT NULL column and rollback compatibility. Token validity
	// is controlled by explicit revocation and account enablement, never by time.
	private static final Instant NON_EXPIRING_STORAGE_DATE = Instant.parse("9999-12-31T23:59:59Z");

	@Activate
	@Modified
	protected void activate(Config config) {
		if (!config.bootstrapAdminPassword().isBlank()) {
			this.createInitialAdministrator(config.bootstrapAdminUsername(), config.bootstrapAdminName(),
					config.bootstrapAdminPassword().toCharArray());
		}
		if (config.importLegacyOpenmucAdministrator() && !this.hasUsers()) {
			this.importLegacyOpenmucAdministrator(config.legacyOpenmucAccountUrl());
		}
	}

	@Override
	public Optional<Login> authenticate(String username, char[] password) {
		if (!this.database.isAvailable() || username == null || password == null) {
			return Optional.empty();
		}
		try (var connection = this.database.getConnection();
				var statement = connection.prepareStatement(isR3(connection) ? """
						SELECT id,username,display_name,password_hash,salt,enabled,password_change_required
						FROM bms.account WHERE username=? AND algorithm='PBKDF2_SHA256_600000' FOR SHARE
						""" : """
						SELECT id,username,display_name,password_hash,salt,enabled,false AS password_change_required
						FROM bms.auth_user WHERE username=? FOR SHARE
						""")) {
			connection.setAutoCommit(false);
			statement.setString(1, username.trim());
			try (var result = statement.executeQuery()) {
				if (!result.next() || !result.getBoolean("enabled")) {
					this.audit(connection, null, "LOGIN_FAILED", username);
					connection.commit();
					return Optional.empty();
				}
				if (!matchesPassword(password, result.getBytes("salt"), result.getBytes("password_hash"))) {
					this.audit(connection, result.getObject("id", UUID.class), "LOGIN_FAILED", username);
					connection.commit();
					return Optional.empty();
				}

				var principal = this.principal(connection, result);
				var token = newToken();
				var expiresAt = NON_EXPIRING_STORAGE_DATE;
				this.createSession(connection, principal.id(), token, expiresAt);
				this.audit(connection, principal.id(), "LOGIN_SUCCEEDED", null);
				connection.commit();
				return Optional.of(new Login(token, principal, null));
			}
		} catch (SQLException e) {
			this.log.warn("Platform authentication database operation failed", e);
			return Optional.empty();
		} finally {
			Arrays.fill(password, '\0');
		}
	}

	@Override
	public boolean isAvailable() {
		return this.database.isAvailable();
	}

	@Override
	public Optional<AuthenticatedPrincipal> authenticateToken(String token) {
		return this.authenticateToken(token, false);
	}

	@Override
	public Optional<AuthenticatedPrincipal> authenticatePasswordChangeToken(String token) {
		return this.authenticateToken(token, true);
	}

	private Optional<AuthenticatedPrincipal> authenticateToken(String token, boolean allowPendingPasswordChange) {
		if (!this.database.isAvailable() || token == null || token.isBlank()) {
			return Optional.empty();
		}
		var tokenHash = sha256(token);
		try (var connection = this.database.getConnection()) {
			var r3 = isR3(connection);
			try (var statement = connection.prepareStatement(r3 ? """
					UPDATE bms.account_session s SET last_used_at=now()
					FROM bms.account u WHERE u.id=s.account_id AND s.token_hash=?
					    AND s.revoked_at IS NULL AND u.enabled AND s.credential_epoch=u.credential_epoch
					    AND (s.expires_at IS NULL OR s.expires_at>now())
					    AND (? OR NOT u.password_change_required)
					RETURNING u.id, u.username, u.display_name, u.password_change_required
					""" : """
					SELECT u.id, u.username, u.display_name, false AS password_change_required
					FROM bms.auth_session s
					JOIN bms.auth_user u ON u.id = s.user_id
					WHERE s.token_hash = ? AND s.revoked_at IS NULL AND u.enabled = TRUE
					""")) {
				statement.setBytes(1, tokenHash);
				if (r3) {
					statement.setBoolean(2, allowPendingPasswordChange);
				}
				try (var result = statement.executeQuery()) {
					if (!result.next()) {
						return Optional.empty();
					}
					if (!r3) {
						try (var update = connection.prepareStatement(
								"UPDATE bms.auth_session SET last_used_at = now() WHERE token_hash = ?")) {
							update.setBytes(1, tokenHash);
							update.executeUpdate();
						}
					}
					return Optional.of(this.principal(connection, result));
				}
			}
		} catch (SQLException e) {
			this.log.warn("Platform session validation failed", e);
			return Optional.empty();
		} finally {
			Arrays.fill(tokenHash, (byte) 0);
		}
	}

	private AuthenticatedPrincipal principal(Connection connection, ResultSet row) throws SQLException {
		var id = row.getObject("id", UUID.class);
		var passwordChangeRequired = row.getBoolean("password_change_required");
		return new AuthenticatedPrincipal(id, row.getString("username"), row.getString("display_name"),
				passwordChangeRequired ? Set.of() : this.roles(connection, id), passwordChangeRequired);
	}

	@Override
	public boolean logout(String token) {
		if (!this.database.isAvailable() || token == null || token.isBlank()) {
			return false;
		}
		var tokenHash = sha256(token);
		try (var connection = this.database.getConnection();
				var statement = connection.prepareStatement(isR3(connection)
						? "UPDATE bms.account_session SET revoked_at=now() WHERE token_hash=? AND revoked_at IS NULL"
						: "UPDATE bms.auth_session SET revoked_at=now() WHERE token_hash=? AND revoked_at IS NULL")) {
			statement.setBytes(1, tokenHash);
			return statement.executeUpdate() == 1;
		} catch (SQLException e) {
			this.log.warn("Platform logout failed", e);
			return false;
		} finally {
			Arrays.fill(tokenHash, (byte) 0);
		}
	}

	void recoverAdministrator(String consoleAdministrator, String username, char[] password) throws SQLException {
		try {
			if (username == null || username.isBlank() || username.trim().length() > 128) {
				throw new IllegalArgumentException("Enter the administrator username.");
			}
			if (!isNonBlankPassword(password)) {
				throw new IllegalArgumentException("Enter a non-blank password.");
			}
			if (!this.database.isAvailable() || !this.database.usesR3Schema()) {
				throw new SQLException("R3 account storage is unavailable");
			}
			try (var connection = this.database.getConnection()) {
				connection.setAutoCommit(false);
				try (var select = connection.prepareStatement("""
						SELECT id,display_name,credential_epoch FROM bms.account
						WHERE username=? AND enabled AND bms_role='PLATFORM_ADMIN' FOR UPDATE
						""")) {
					select.setString(1, username.trim());
					try (var row = select.executeQuery()) {
						if (!row.next()) {
							throw new IllegalArgumentException("Enter an active BMS administrator username.");
						}
						var id = row.getObject("id", UUID.class);
						var name = row.getString("display_name");
						var epoch = row.getLong("credential_epoch");
						var revoked = replaceR3Credential(connection, id, password, true);
						recordRecovery(connection, consoleAdministrator, id, name, epoch, revoked);
						connection.commit();
					}
				} catch (SQLException | RuntimeException e) {
					connection.rollback();
					throw e;
				}
			}
		} finally {
			if (password != null) {
				Arrays.fill(password, '\0');
			}
		}
	}

	private static int replaceR3Credential(Connection connection, UUID id, char[] password,
			boolean passwordChangeRequired) throws SQLException {
		var salt = newSalt();
		var credential = hash(password, salt);
		try (var update = connection.prepareStatement("""
				UPDATE bms.account SET password_hash=?,salt=?,algorithm='PBKDF2_SHA256_600000',
				    password_change_required=?, credential_epoch=credential_epoch+1,row_epoch=row_epoch+1,changed_at=now()
				WHERE id=?
				""")) {
			update.setBytes(1, credential);
			update.setBytes(2, salt);
			update.setBoolean(3, passwordChangeRequired);
			update.setObject(4, id);
			update.executeUpdate();
		} finally {
			Arrays.fill(credential, (byte) 0);
			Arrays.fill(salt, (byte) 0);
		}
		try (var revoke = connection.prepareStatement("""
				UPDATE bms.account_session SET revoked_at=now() WHERE account_id=? AND revoked_at IS NULL
				""")) {
			revoke.setObject(1, id);
			return revoke.executeUpdate();
		}
	}

	private static void recordRecovery(Connection connection, String consoleAdministrator, UUID id, String name,
			long epoch, int revoked) throws SQLException {
		try (var insert = connection.prepareStatement("""
				INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_name_at_action,command_code,outcome,reason,
				    account_target_account_id,account_observation_state,account_credential_epoch_before,
				    account_credential_epoch_after,account_revoked_session_count,account_before_display_name,
				    account_before_enabled,account_before_bms_role,account_after_display_name,
				    account_after_enabled,account_after_bms_role)
				VALUES (now(),'SYSTEM',?,'ADMINISTRATOR_RECOVERED','SUCCESS','Felix Web Console',?,'PRESENT',
				    ?,?,?,?,true,'PLATFORM_ADMIN',?,true,'PLATFORM_ADMIN')
				""")) {
			insert.setString(1, consoleAdministrator);
			insert.setObject(2, id);
			insert.setLong(3, epoch);
			insert.setLong(4, epoch + 1);
			insert.setInt(5, revoked);
			insert.setString(6, name);
			insert.setString(7, name);
			insert.executeUpdate();
		}
	}

	@Override
	public boolean changePassword(AuthenticatedPrincipal principal, char[] oldPassword, char[] newPassword) {
		try {
			if (!this.database.isAvailable() || principal == null || oldPassword == null
					|| !isNonBlankPassword(newPassword)) {
				return false;
			}
			try (var connection = this.database.getConnection()) {
				connection.setAutoCommit(false);
				try {
					var r3 = isR3(connection);
					var changed = this.changePassword(connection, principal, oldPassword, newPassword, r3);
					connection.commit();
					return changed;
				} catch (SQLException | RuntimeException e) {
					connection.rollback();
					throw e;
				}
			}
		} catch (SQLException e) {
			this.log.warn("Platform password change failed", e);
			return false;
		} finally {
			if (oldPassword != null) {
				Arrays.fill(oldPassword, '\0');
			}
			if (newPassword != null) {
				Arrays.fill(newPassword, '\0');
			}
		}
	}

	private boolean changePassword(Connection connection, AuthenticatedPrincipal principal, char[] oldPassword,
			char[] newPassword, boolean r3) throws SQLException {
		try (var select = connection.prepareStatement(r3 ? """
				SELECT password_hash,salt,username,display_name,bms_role,credential_epoch,password_change_required
				FROM bms.account
				WHERE id=? AND enabled AND algorithm='PBKDF2_SHA256_600000' FOR UPDATE
				""" : """
				SELECT password_hash,salt FROM bms.auth_user WHERE id=? AND enabled FOR UPDATE
				""")) {
			select.setObject(1, principal.id());
			try (var row = select.executeQuery()) {
				if (!row.next() || !matchesPassword(oldPassword, row.getBytes("salt"), row.getBytes("password_hash"))
						|| (r3 && row.getBoolean("password_change_required") && (Arrays.equals(oldPassword, newPassword)
							|| CharBuffer.wrap(newPassword).chars().allMatch(Character::isWhitespace)))) {
					this.audit(connection, principal.id(), "PASSWORD_CHANGE_FAILED", null);
					return false;
				}
				if (r3) {
					var revoked = replaceR3Credential(connection, principal.id(), newPassword, false);
					var account = new Account(principal.id(), row.getString("username"), row.getString("display_name"),
							true, Set.of(PlatformRole.valueOf(row.getString("bms_role"))));
					var epoch = row.getLong("credential_epoch");
					auditAccountChangeR3(connection, principal, "PASSWORD_CHANGED", account, account, epoch, epoch + 1, revoked);
				} else {
					this.changeLegacyPassword(connection, principal.id(), newPassword);
				}
				return true;
			}
		}
	}

	private void changeLegacyPassword(Connection connection, UUID id, char[] password) throws SQLException {
		var salt = newSalt();
		var credential = hash(password, salt);
		try (var update = connection.prepareStatement("""
				UPDATE bms.auth_user SET password_hash=?,salt=?,updated_at=now(),password_changed_at=now() WHERE id=?
				""")) {
			update.setBytes(1, credential);
			update.setBytes(2, salt);
			update.setObject(3, id);
			update.executeUpdate();
		} finally {
			Arrays.fill(credential, (byte) 0);
			Arrays.fill(salt, (byte) 0);
		}
		try (var revoke = connection.prepareStatement(
				"UPDATE bms.auth_session SET revoked_at=now() WHERE user_id=? AND revoked_at IS NULL")) {
			revoke.setObject(1, id);
			revoke.executeUpdate();
		}
		this.audit(connection, id, "PASSWORD_CHANGED", null);
	}

	private static boolean matchesPassword(char[] password, byte[] salt, byte[] expected) {
		var candidate = hash(password, salt);
		try {
			return MessageDigest.isEqual(candidate, expected);
		} finally {
			Arrays.fill(candidate, (byte) 0);
			Arrays.fill(expected, (byte) 0);
			Arrays.fill(salt, (byte) 0);
		}
	}

	@Override
	public Optional<AuthenticatedPrincipal> updateName(AuthenticatedPrincipal principal, String name) {
		if (!this.database.isAvailable() || principal == null || name == null) {
			return Optional.empty();
		}
		var normalized = name.trim();
		if (normalized.isEmpty() || normalized.length() > 160) {
			return Optional.empty();
		}
		try (var connection = this.database.getConnection();
				var update = connection.prepareStatement("""
					UPDATE bms.auth_user SET display_name=?,updated_at=now() WHERE id=? AND enabled=TRUE
					""")) {
			update.setString(1, normalized);
			update.setObject(2, principal.id());
			if (update.executeUpdate() != 1) {
				return Optional.empty();
			}
			this.audit(connection, principal.id(), "ACCOUNT_NAME_CHANGED", null);
			return Optional.of(new AuthenticatedPrincipal(principal.id(), principal.username(), normalized,
					principal.roles()));
		} catch (SQLException e) {
			this.log.warn("Platform account name change failed", e);
			return Optional.empty();
		}
	}

	private boolean createInitialAdministrator(String username, String name, char[] password) {
		if (!this.database.isAvailable() || username == null || username.isBlank()
				|| name == null || name.isBlank() || name.trim().length() > 160) {
			return false;
		}
		try (var connection = this.database.getConnection()) {
			if (isR3(connection)) {
				return this.createR3Administrator(connection, username, name, password);
			}
			try (var query = connection.createStatement(); var count = query.executeQuery("SELECT count(*) FROM bms.auth_user")) {
				if (!count.next() || count.getLong(1) != 0) {
					return false;
				}
			}
			var id = UUID.randomUUID();
			var salt = newSalt();
			var hash = hash(password, salt);
			try (var insert = connection.prepareStatement("INSERT INTO bms.auth_user(id, username, display_name, password_hash, salt) VALUES (?, ?, ?, ?, ?)");
					var role = connection.prepareStatement("INSERT INTO bms.auth_user_role(user_id, role) VALUES (?, ?)")) {
				insert.setObject(1, id); insert.setString(2, username); insert.setString(3, name.trim());
				insert.setBytes(4, hash); insert.setBytes(5, salt); insert.executeUpdate();
				role.setObject(1, id); role.setString(2, PlatformRole.PLATFORM_ADMIN.name()); role.executeUpdate();
			}
			Arrays.fill(hash, (byte) 0); Arrays.fill(salt, (byte) 0);
			this.log.info("Created the configured bootstrap MaxiEMS platform administrator [{}].", username);
			return true;
		} catch (SQLException e) {
			this.log.warn("Unable to create bootstrap platform administrator", e);
			return false;
		} finally {
			Arrays.fill(password, '\0');
		}
	}

	private boolean createR3Administrator(java.sql.Connection connection, String username, String name,
			char[] password) throws SQLException {
		connection.setAutoCommit(false);
		try (var lock = connection.createStatement()) {
			lock.execute("LOCK TABLE bms.account IN SHARE ROW EXCLUSIVE MODE");
		}
		var salt = newSalt();
		var credential = hash(password, salt);
		try (var insert = connection.prepareStatement("""
				INSERT INTO bms.account (id,username,credential_epoch,display_name,enabled,bms_role,password_hash,
				    salt,algorithm,changed_at,row_epoch)
				SELECT ?,?,1,?,true,'PLATFORM_ADMIN',?,?,'PBKDF2_SHA256_600000',now(),1
				WHERE NOT EXISTS (SELECT 1 FROM bms.account)
				""")) {
			insert.setObject(1, UUID.randomUUID());
			insert.setString(2, username.trim());
			insert.setString(3, name.trim());
			insert.setBytes(4, credential);
			insert.setBytes(5, salt);
			var created = insert.executeUpdate() == 1;
			if (created) {
				this.audit(connection, null, "ACCOUNT_BOOTSTRAPPED", null);
			}
			connection.commit();
			return created;
		} catch (SQLException | RuntimeException e) {
			connection.rollback();
			throw e;
		} finally {
			Arrays.fill(salt, (byte) 0);
			Arrays.fill(credential, (byte) 0);
		}
	}

	/**
	 * Imports the single legacy BMS administrator only before any MaxiEMS user
	 * exists. The legacy password is never returned by this bundle or written to
	 * the MaxiEMS database in clear text.
	 */
	private void importLegacyOpenmucAdministrator(String endpoint) {
		if (endpoint == null || endpoint.isBlank()) {
			this.log.warn("Legacy OpenMUC account import is enabled but no endpoint was configured.");
			return;
		}
		try {
			var connection = (HttpURLConnection) URI.create(endpoint).toURL().openConnection();
			connection.setRequestMethod("GET");
			connection.setConnectTimeout(5_000);
			connection.setReadTimeout(5_000);
			connection.setRequestProperty("Accept", "application/json");
			try {
				if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
					this.log.warn("Legacy OpenMUC account import returned HTTP {}.", connection.getResponseCode());
					return;
				}
				var response = JsonParser.parseString(new String(connection.getInputStream().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
				if (!response.has("success") || !response.get("success").getAsBoolean() || !response.has("data") || response.get("data").isJsonNull()) {
					this.log.warn("Legacy OpenMUC account import did not return an account.");
					return;
				}
				var account = response.getAsJsonObject("data");
				var username = account.has("username") ? account.get("username").getAsString().trim() : "";
				var password = account.has("password") ? account.get("password").getAsString().toCharArray() : new char[0];
				try {
					if (username.isBlank() || password.length == 0) {
						this.log.warn("Legacy OpenMUC account was not imported: username or password is blank.");
						return;
					}
					if (this.createInitialAdministrator(username, username, password)) {
						this.log.info("Imported the legacy OpenMUC BMS administrator [{}] into MaxiEMS platform authentication.", username);
					}
				} finally {
					Arrays.fill(password, '\0');
				}
			} finally {
				connection.disconnect();
			}
		} catch (Exception e) {
			this.log.warn("Unable to import the legacy OpenMUC BMS administrator", e);
		}
	}

	private boolean hasUsers() {
		if (!this.database.isAvailable()) return false;
		try (var connection = this.database.getConnection(); var query = connection.createStatement();
				var result = query.executeQuery(isR3(connection)
						? "SELECT 1 FROM bms.account LIMIT 1" : "SELECT 1 FROM bms.auth_user LIMIT 1")) {
			return result.next();
		} catch (SQLException e) {
			this.log.warn("Unable to check for existing platform users", e);
			return true;
		}
	}

	@Override
	public List<Account> listAccounts(AuthenticatedPrincipal actor) throws SQLException {
		requireAdministrator(actor);
		try (var connection = this.database.getConnection(); var query = connection.prepareStatement(
				isR3(connection)
						? "SELECT id,username,display_name,enabled FROM bms.account WHERE deleted_at IS NULL ORDER BY username"
						: "SELECT id,username,display_name,enabled FROM bms.auth_user WHERE deleted_at IS NULL ORDER BY username");
				var result = query.executeQuery()) {
			var accounts = new ArrayList<Account>();
			while (result.next()) {
				var id = result.getObject(1, UUID.class);
				accounts.add(new Account(id, result.getString(2), result.getString(3), result.getBoolean(4),
						this.roles(connection, id)));
			}
			return List.copyOf(accounts);
		}
	}

	@Override
	public Account createAccount(AuthenticatedPrincipal actor, String username, String name, char[] password,
			Set<PlatformRole> roles) throws SQLException {
		try {
			requireAdministrator(actor);
			validateRoles(roles);
			if (username.isBlank() || username.length() > 128 || name.isBlank() || name.length() > 160) {
				throw new IllegalArgumentException("Enter a username and name within the allowed lengths");
			}
			if (!isNonBlankPassword(password)) {
				throw new IllegalArgumentException("Enter a non-blank password.");
			}
			var id = UUID.randomUUID();
			var salt = newSalt();
			var hashed = hash(password, salt);
			try (var connection = this.database.getConnection()) {
				connection.setAutoCommit(false);
				try {
					if (isR3(connection)) {
						var role = singleRole(roles);
						try (var insert = connection.prepareStatement("""
								INSERT INTO bms.account (id,username,credential_epoch,display_name,enabled,bms_role,
								    password_hash,salt,algorithm,changed_at,row_epoch)
								VALUES (?,?,1,?,true,?,?,?,'PBKDF2_SHA256_600000',now(),1)
								""")) {
							insert.setObject(1, id);
							insert.setString(2, username);
							insert.setString(3, name);
							insert.setString(4, role.name());
							insert.setBytes(5, hashed);
							insert.setBytes(6, salt);
							insert.executeUpdate();
						}
						auditAccountChangeR3(connection, actor, "ACCOUNT_CREATED", null,
								new Account(id, username, name, true, roles), null, 1, 0);
					} else {
						try (var insert = connection.prepareStatement("""
									INSERT INTO bms.auth_user(id,username,display_name,password_hash,salt) VALUES (?,?,?,?,?)
									""")) {
								insert.setObject(1, id);
								insert.setString(2, username);
								insert.setString(3, name);
								insert.setBytes(4, hashed);
								insert.setBytes(5, salt);
								insert.executeUpdate();
								saveRoles(connection, id, roles);
								this.audit(connection, actor.id(), "ACCOUNT_CREATED", id + " roles=" + roleList(roles));
						}
					}
					connection.commit();
					return new Account(id, username, name, true, roles);
				} catch (SQLException | RuntimeException error) {
					connection.rollback();
					if (error instanceof SQLException sql && "23505".equals(sql.getSQLState())) {
						throw new IllegalArgumentException("This username already exists", sql);
					}
					throw error;
				}
			} finally {
				Arrays.fill(hashed, (byte) 0);
				Arrays.fill(salt, (byte) 0);
			}
		} finally {
			if (password != null) {
				Arrays.fill(password, '\0');
			}
		}
	}

	@Override
	public Account updateAccount(AuthenticatedPrincipal actor, UUID id, boolean enabled, Set<PlatformRole> roles)
			throws SQLException {
		requireAdministrator(actor);
		validateRoles(roles);
		try (var connection = this.database.getConnection()) {
			connection.setAutoCommit(false);
			try {
				if (isR3(connection)) {
					var updated = updateAccountR3(connection, actor, id, enabled, singleRole(roles), false);
					connection.commit();
					return updated;
				}
				// Serialize admin availability checks with account updates.
				try (var lock = connection.createStatement()) {
					lock.execute("LOCK TABLE bms.auth_user IN SHARE ROW EXCLUSIVE MODE");
				}
				var before = account(connection, id);
				if (before.enabled() && before.roles().contains(PlatformRole.PLATFORM_ADMIN)
						&& (!enabled || !roles.contains(PlatformRole.PLATFORM_ADMIN))) {
					requireAnotherAdministrator(connection, id);
				}
				if (enabled == before.enabled() && roles.equals(before.roles())) {
					connection.commit();
					return before;
				}
				try (var update = connection.prepareStatement("UPDATE bms.auth_user SET enabled=?,updated_at=now() WHERE id=?")) {
					update.setBoolean(1, enabled);
					update.setObject(2, id);
					update.executeUpdate();
				}
				saveRoles(connection, id, roles);
				revokeSessions(connection, id, false);
				this.audit(connection, actor.id(), "ACCOUNT_UPDATED", id + " enabled=" + before.enabled() + "->" + enabled
						+ " roles=" + roleList(before.roles()) + "->" + roleList(roles));
				connection.commit();
				return new Account(id, before.username(), before.name(), enabled, roles);
			} catch (SQLException | RuntimeException error) {
				connection.rollback();
				throw error;
			}
		}
	}

	@Override
	public void deleteAccount(AuthenticatedPrincipal actor, UUID id) throws SQLException {
		requireAdministrator(actor);
		if (actor.id().equals(id)) {
			throw new IllegalArgumentException("You cannot delete your own account");
		}
		try (var connection = this.database.getConnection()) {
			connection.setAutoCommit(false);
			try {
				if (isR3(connection)) {
					updateAccountR3(connection, actor, id, false, null, true);
				} else {
					try (var lock = connection.createStatement()) {
						lock.execute("LOCK TABLE bms.auth_user IN SHARE ROW EXCLUSIVE MODE");
					}
					var currentActor = account(connection, actor.id());
					if (!currentActor.enabled() || !currentActor.roles().contains(PlatformRole.PLATFORM_ADMIN)) {
						throw new SecurityException("Administrator permission is required");
					}
					var target = account(connection, id);
					if (target.enabled() && target.roles().contains(PlatformRole.PLATFORM_ADMIN)) {
						requireAnotherAdministrator(connection, id);
					}
					try (var delete = connection.prepareStatement("""
							UPDATE bms.auth_user SET enabled=false,deleted_at=now(),updated_at=now() WHERE id=?
							""")) {
						delete.setObject(1, id);
						delete.executeUpdate();
					}
					revokeSessions(connection, id, false);
					this.audit(connection, actor.id(), "ACCOUNT_DELETED", id.toString());
				}
				connection.commit();
			} catch (SQLException | RuntimeException error) {
				connection.rollback();
				throw error;
			}
		}
	}

	private static PlatformRole singleRole(Set<PlatformRole> roles) {
		if (roles.size() != 1) throw new IllegalArgumentException("Select one role for the account");
		return roles.iterator().next();
	}

	private static Account updateAccountR3(Connection connection, AuthenticatedPrincipal actor, UUID id,
			boolean enabled, PlatformRole role, boolean deleting) throws SQLException {
		try (var lock = connection.createStatement()) {
			lock.execute("LOCK TABLE bms.account IN SHARE ROW EXCLUSIVE MODE");
		}
		if (deleting) {
			try (var query = connection.prepareStatement("""
					SELECT 1 FROM bms.account WHERE id=? AND enabled AND bms_role='PLATFORM_ADMIN'
					""")) {
				query.setObject(1, actor.id());
				try (var row = query.executeQuery()) {
					if (!row.next()) throw new SecurityException("Administrator permission is required");
				}
			}
		}
		Account before;
		long epoch;
		try (var query = connection.prepareStatement(
				"SELECT username,display_name,enabled,bms_role,credential_epoch FROM bms.account WHERE id=? AND deleted_at IS NULL")) {
			query.setObject(1, id);
			try (var row = query.executeQuery()) {
				if (!row.next()) throw new IllegalArgumentException("Account was not found");
				before = new Account(id, row.getString(1), row.getString(2), row.getBoolean(3),
						Set.of(PlatformRole.valueOf(row.getString(4))));
				epoch = row.getLong(5);
			}
		}
		if (before.enabled() && before.roles().contains(PlatformRole.PLATFORM_ADMIN)
				&& (!enabled || role != PlatformRole.PLATFORM_ADMIN)) {
			try (var query = connection.prepareStatement(
					"SELECT 1 FROM bms.account WHERE enabled AND bms_role='PLATFORM_ADMIN' AND id<>? LIMIT 1")) {
				query.setObject(1, id);
				try (var row = query.executeQuery()) {
					if (!row.next()) throw new IllegalArgumentException("The device must retain an active administrator");
				}
			}
		}
		var after = new Account(id, before.username(), before.name(), enabled, deleting ? before.roles() : Set.of(role));
		if (!deleting && before.equals(after)) return before;
		try (var update = connection.prepareStatement("""
				UPDATE bms.account SET enabled=?,bms_role=?,credential_epoch=credential_epoch+1,
				    row_epoch=row_epoch+1,changed_at=now(),deleted_at=CASE WHEN ? THEN now() ELSE NULL END
				WHERE id=?
				""")) {
			update.setBoolean(1, enabled);
			update.setString(2, singleRole(after.roles()).name());
			update.setBoolean(3, deleting);
			update.setObject(4, id);
			update.executeUpdate();
		}
		int revoked = revokeSessions(connection, id, true);
		auditAccountChangeR3(connection, actor, deleting ? "ACCOUNT_DELETED" : "ACCOUNT_UPDATED", before, after,
				epoch, epoch + 1, revoked);
		return after;
	}

	private static int revokeSessions(Connection connection, UUID id, boolean r3) throws SQLException {
		try (var revoke = connection.prepareStatement(r3
				? "UPDATE bms.account_session SET revoked_at=now() WHERE account_id=? AND revoked_at IS NULL"
				: "UPDATE bms.auth_session SET revoked_at=now() WHERE user_id=? AND revoked_at IS NULL")) {
			revoke.setObject(1, id);
			return revoke.executeUpdate();
		}
	}

	private static void auditAccountChangeR3(java.sql.Connection connection, AuthenticatedPrincipal actor,
			String command, Account before, Account after, Long priorEpoch, long epoch, int revoked) throws SQLException {
		try (var insert = connection.prepareStatement("""
				INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
				    actor_role_at_action,command_code,outcome,account_target_account_id,account_observation_state,
				    account_credential_epoch_before,account_credential_epoch_after,account_revoked_session_count,
				    account_before_display_name,account_before_enabled,account_before_bms_role,
				    account_after_display_name,account_after_enabled,account_after_bms_role)
				SELECT now(),'ACCOUNT',id,display_name,bms_role,?,'SUCCESS',?,?,?,?,?,?,?,?,?,?,?
				FROM bms.account WHERE id=?
				""")) {
			insert.setString(1, command);
			insert.setObject(2, after.id());
			insert.setString(3, before == null ? "ABSENT" : "PRESENT");
			insert.setObject(4, priorEpoch);
			insert.setLong(5, epoch);
			insert.setInt(6, revoked);
			insert.setString(7, before == null ? null : before.name());
			insert.setObject(8, before == null ? null : before.enabled());
			insert.setString(9, before == null ? null : singleRole(before.roles()).name());
			insert.setString(10, after.name());
			insert.setBoolean(11, after.enabled());
			insert.setString(12, singleRole(after.roles()).name());
			insert.setObject(13, actor.id());
			if (insert.executeUpdate() != 1) throw new SQLException("Unable to record the account change");
		}
	}

	private Account account(Connection connection, UUID id) throws SQLException {
		try (var query = connection.prepareStatement(
				"SELECT username,display_name,enabled FROM bms.auth_user WHERE id=? AND deleted_at IS NULL")) {
			query.setObject(1, id);
			try (var result = query.executeQuery()) {
				if (!result.next()) throw new IllegalArgumentException("Account was not found");
				return new Account(id, result.getString(1), result.getString(2), result.getBoolean(3),
						this.roles(connection, id));
			}
		}
	}

	private static boolean isNonBlankPassword(char[] password) {
		return password != null && CharBuffer.wrap(password).chars()
				.anyMatch(character -> !Character.isWhitespace(character) && !Character.isSpaceChar(character));
	}

	private static void requireAdministrator(AuthenticatedPrincipal actor) {
		if (actor == null || !actor.hasRole(PlatformRole.PLATFORM_ADMIN)) {
			throw new SecurityException("Administrator permission is required");
		}
	}

	private static void validateRoles(Set<PlatformRole> roles) {
		if (roles == null || roles.isEmpty()) throw new IllegalArgumentException("Select at least one role");
	}

	private static void requireAnotherAdministrator(Connection connection, UUID excluded) throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT 1 FROM bms.auth_user u JOIN bms.auth_user_role r ON r.user_id=u.id
				WHERE u.enabled AND r.role='PLATFORM_ADMIN' AND u.id<>? LIMIT 1
				""")) {
			query.setObject(1, excluded);
			try (var result = query.executeQuery()) {
				if (!result.next()) throw new IllegalArgumentException("The device must retain an active administrator");
			}
		}
	}

	private static void saveRoles(Connection connection, UUID id, Set<PlatformRole> roles) throws SQLException {
		try (var delete = connection.prepareStatement("DELETE FROM bms.auth_user_role WHERE user_id=?");
				var insert = connection.prepareStatement("INSERT INTO bms.auth_user_role(user_id,role) VALUES (?,?)")) {
			delete.setObject(1, id);
			delete.executeUpdate();
			for (var role : roles) {
				insert.setObject(1, id);
				insert.setString(2, role.name());
				insert.addBatch();
			}
			insert.executeBatch();
		}
	}

	private static String roleList(Set<PlatformRole> roles) {
		return String.join(",", roles.stream().map(PlatformRole::name).sorted().toList());
	}

	private Set<PlatformRole> roles(java.sql.Connection connection, UUID userId) throws SQLException {
		var roles = EnumSet.noneOf(PlatformRole.class);
		try (var statement = connection.prepareStatement(isR3(connection)
				? "SELECT bms_role FROM bms.account WHERE id=?" : "SELECT role FROM bms.auth_user_role WHERE user_id=?")) {
			statement.setObject(1, userId);
			try (var result = statement.executeQuery()) {
				while (result.next()) {
					try { roles.add(PlatformRole.valueOf(result.getString(1))); } catch (IllegalArgumentException ignored) { }
				}
			}
		}
		return Set.copyOf(roles);
	}

	private void createSession(java.sql.Connection connection, UUID userId, String token, Instant expiresAt) throws SQLException {
		var hash = sha256(token);
		try {
			if (isR3(connection)) {
				try (var statement = connection.prepareStatement("""
						INSERT INTO bms.account_session (id, token_hash, account_id, credential_epoch, issued_at, last_used_at)
						SELECT ?, ?, id, credential_epoch, now(), now() FROM bms.account WHERE id=?
						""")) {
					statement.setObject(1, UUID.randomUUID());
					statement.setBytes(2, hash);
					statement.setObject(3, userId);
					statement.executeUpdate();
				}
			} else {
				try (var statement = connection.prepareStatement(
						"INSERT INTO bms.auth_session(token_hash, user_id, expires_at) VALUES (?, ?, ?)")) {
					statement.setBytes(1, hash);
					statement.setObject(2, userId);
					statement.setTimestamp(3, Timestamp.from(expiresAt));
					statement.executeUpdate();
				}
			}
		} finally {
			Arrays.fill(hash, (byte) 0);
		}
	}

	private void audit(java.sql.Connection connection, UUID userId, String event, String detail) throws SQLException {
		if (isR3(connection)) {
			try (var statement = connection.prepareStatement("""
					INSERT INTO bms.audit_action (recorded_at, actor_kind, actor_account_id, actor_name_at_action,
					    actor_role_at_action, command_code, outcome)
					SELECT now(), CASE WHEN a.id IS NULL THEN 'SYSTEM' ELSE 'ACCOUNT' END, a.id,
					    COALESCE(a.display_name,'BMS'), a.bms_role, ?, ?
					FROM (VALUES (CAST(? AS uuid))) candidate(id) LEFT JOIN bms.account a ON a.id=candidate.id
					""")) {
				statement.setString(1, event);
				statement.setString(2, event.endsWith("_FAILED") ? "FAILURE" : "SUCCESS");
				statement.setObject(3, userId);
				statement.executeUpdate();
			}
			return;
		}
		try (var statement = connection.prepareStatement("INSERT INTO bms.auth_audit(user_id, event_type, detail) VALUES (?, ?, ?)")) {
			statement.setObject(1, userId); statement.setString(2, event); statement.setString(3, detail); statement.executeUpdate();
		}
	}

	private static boolean isR3(java.sql.Connection connection) throws SQLException {
		try (var query = connection.prepareStatement("SELECT to_regclass('bms.account_session') IS NOT NULL");
				var result = query.executeQuery()) {
			result.next();
			return result.getBoolean(1);
		}
	}

	private static byte[] newSalt() { var salt = new byte[SALT_BYTES]; RANDOM.nextBytes(salt); return salt; }
	private static String newToken() { var token = new byte[32]; RANDOM.nextBytes(token); return Base64.getUrlEncoder().withoutPadding().encodeToString(token); }
	private static byte[] sha256(String value) { try { return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)); } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); } }
	private static byte[] hash(char[] password, byte[] salt) {
		var specification = new PBEKeySpec(password, salt, PBKDF2_ITERATIONS, HASH_BYTES * 8);
		try {
			return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(specification).getEncoded();
		} catch (java.security.GeneralSecurityException e) {
			throw new IllegalStateException("Unable to hash password", e);
		} finally {
			specification.clearPassword();
		}
	}
}
