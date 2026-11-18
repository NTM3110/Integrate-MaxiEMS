package io.openems.edge.bms.service.auth.implement.platform;

import static org.apache.felix.webconsole.servlet.ServletConstants.PLUGIN_CATEGORY;
import static org.apache.felix.webconsole.servlet.ServletConstants.PLUGIN_LABEL;
import static org.apache.felix.webconsole.servlet.ServletConstants.PLUGIN_TITLE;

import java.io.IOException;
import java.security.Principal;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Set;

import org.apache.felix.webconsole.servlet.AbstractServlet;
import org.apache.felix.webconsole.servlet.User;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.servlet.Servlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@Component(service = Servlet.class, property = {
		PLUGIN_LABEL + "=bms-admin-recovery",
		PLUGIN_TITLE + "=BMS Administrator Recovery",
		PLUGIN_CATEGORY + "=Main"
})
public class AdministratorRecoveryServlet extends AbstractServlet {

	private static final long serialVersionUID = 1L;
	private static final String RECOVERY_PERMISSION = "bms-admin-recovery";
	private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "::1", "[::1]");
	private static final Set<String> LOOPBACK_ADDRESSES = Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1");
	private static final Logger LOG = LoggerFactory.getLogger(AdministratorRecoveryServlet.class);

	private final PlatformAuthenticationServiceImpl authentication;

	@Activate
	public AdministratorRecoveryServlet(@Reference PlatformAuthenticationServiceImpl authentication) {
		this.authentication = authentication;
	}

	@Override
	protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
		setNoCache(response);
		if (consoleAdministrator(request) == null) {
			reply(response, HttpServletResponse.SC_FORBIDDEN, "Use the device-local Felix Web Console administrator.");
		}
	}

	@Override
	public void renderContent(HttpServletRequest request, HttpServletResponse response) throws IOException {
		if (consoleAdministrator(request) == null) {
			reply(response, HttpServletResponse.SC_FORBIDDEN, "Use the device-local Felix Web Console administrator.");
			return;
		}
		response.getWriter().write("""
				<h1>BMS Administrator Recovery</h1>
				<p>Set a temporary password for an active BMS administrator. This signs out all sessions for that account.
				   The administrator must sign in to MAXiCom and choose a different password to regain access.</p>
				<form method="post" autocomplete="off">
				  <p><label>Administrator username <input name="username" required maxlength="128"></label></p>
				  <p><label>Temporary password <input name="password" type="password" required autocomplete="new-password"></label></p>
				  <p><label>Confirm temporary password <input name="confirmation" type="password" required autocomplete="new-password"></label></p>
				  <button type="submit">Recover administrator</button>
				</form>
				""");
	}

	@Override
	protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
		setNoCache(response);
		var actor = consoleAdministrator(request);
		if (actor == null || !sameOrigin(request)) {
			reply(response, HttpServletResponse.SC_FORBIDDEN, "Submit from the device-local Felix Web Console.");
			return;
		}
		if (request.getQueryString() != null) {
			reply(response, HttpServletResponse.SC_BAD_REQUEST, "Use the recovery form to submit a temporary password.");
			return;
		}
		var username = request.getParameter("username");
		var password = request.getParameter("password");
		if (password == null || !password.equals(request.getParameter("confirmation"))) {
			reply(response, HttpServletResponse.SC_BAD_REQUEST, "Enter and confirm the same temporary password.");
			return;
		}
		var secret = password.toCharArray();
		try {
			this.authentication.recoverAdministrator(actor, username, secret);
			reply(response, HttpServletResponse.SC_OK, "Temporary administrator password set and existing sessions revoked. Sign in to MAXiCom to change the temporary password.");
		} catch (IllegalArgumentException e) {
			reply(response, HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
		} catch (SQLException e) {
			LOG.warn("BMS administrator recovery transaction failed (SQL state {})", e.getSQLState());
			reply(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "The account database is unavailable.");
		} finally {
			Arrays.fill(secret, '\0');
		}
	}

	private static String consoleAdministrator(HttpServletRequest request) {
		if (!(request.getAttribute(User.USER_ATTRIBUTE) instanceof User user)
				|| !user.authorize(RECOVERY_PERMISSION) || !isLocal(request)) {
			return null;
		}
		var name = request.getRemoteUser();
		if (name == null) {
			name = switch (user.getUserObject()) {
				case Principal principal -> principal.getName();
				case String username -> username;
				case null, default -> null;
			};
		}
		return name != null && !name.isBlank() && name.length() <= 160 ? name : null;
	}

	private static boolean isLocal(HttpServletRequest request) {
		if (!LOCAL_HOSTS.contains(request.getServerName()) || request.getHeader("Forwarded") != null
				|| request.getHeader("X-Forwarded-For") != null) {
			return false;
		}
		return LOOPBACK_ADDRESSES.contains(request.getRemoteAddr());
	}

	private static boolean sameOrigin(HttpServletRequest request) {
		var scheme = request.getScheme();
		var host = request.getServerName();
		if ("::1".equals(host)) {
			host = "[::1]";
		}
		var port = request.getServerPort();
		var defaultPort = "https".equals(scheme) ? 443 : 80;
		var origin = scheme + "://" + host + (port == defaultPort ? "" : ":" + port);
		return origin.equals(request.getHeader("Origin"));
	}

	private static void reply(HttpServletResponse response, int status, String message) throws IOException {
		response.setStatus(status);
		response.setContentType("text/plain;charset=UTF-8");
		response.getWriter().println(message);
	}
}
