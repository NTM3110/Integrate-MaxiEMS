package io.openems.edge.bms.service.site.implement.persistence;

import java.sql.SQLException;
import java.sql.Types;
import java.util.Optional;
import java.util.UUID;

import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;

import io.openems.edge.bms.service.persistence.implement.BmsDatabase;

@Component(name = "io.openems.edge.bms.platform.site.PostgresSiteSettingRepository", service = SiteSettingRepository.class)
public class PostgresSiteSettingRepository implements SiteSettingRepository {

	@Reference
	private BmsDatabase database;

	@Override
	public Optional<String> find(String key) throws SQLException {
		try (var connection = this.database.getConnection();
				var statement = connection.prepareStatement(
						"SELECT site_name FROM bms.site_configuration WHERE id=1")) {
			requireSiteName(key);
			try (var result = statement.executeQuery()) {
				return result.next() ? Optional.ofNullable(result.getString(1)) : Optional.empty();
			}
		}
	}

	@Override
	public void save(String key, String value, UUID updatedBy) throws SQLException {
		try (var connection = this.database.getConnection();
				var statement = connection.prepareStatement("""
					INSERT INTO bms.site_configuration(id,site_name,updated_at,updated_by)
					VALUES (1,?,now(),?) ON CONFLICT(id) DO UPDATE SET site_name=EXCLUDED.site_name,
						updated_at=EXCLUDED.updated_at,updated_by=EXCLUDED.updated_by
					""")) {
			requireSiteName(key);
			statement.setString(1, value);
			statement.setObject(2, updatedBy, Types.OTHER);
			statement.executeUpdate();
		}
	}

	private static void requireSiteName(String key) {
		if (!"siteName".equals(key)) throw new IllegalArgumentException("Unknown typed site setting");
	}
}
