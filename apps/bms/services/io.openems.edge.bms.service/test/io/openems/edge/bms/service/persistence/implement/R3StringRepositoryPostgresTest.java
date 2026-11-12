package io.openems.edge.bms.service.persistence.implement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;

import org.junit.Assume;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;

import io.openems.edge.bms.service.strings.implement.persistence.repository.R3StringRepository;
import io.openems.edge.bms.service.strings.model.BmsStringModels.Definition;

public class R3StringRepositoryPostgresTest {

	@Test
	public void versionsAndAuditSurviveDeleteAndLegacyInitializerCannotChangeR3() throws Exception {
		var url = System.getenv("BMS_R3_TEST_POSTGRES_URL");
		Assume.assumeTrue("Fresh R3 PostgreSQL fixture required", url != null && !url.isBlank());
		var source = new PGSimpleDataSource();
		source.setUrl(url);
		source.setUser(System.getenv("BMS_R3_TEST_POSTGRES_USER"));
		source.setPassword(System.getenv("BMS_R3_TEST_POSTGRES_PASSWORD"));
		try (var connection = source.getConnection(); var query = connection.createStatement();
				var rows = query.executeQuery("SELECT current_database()")) {
			assertTrue(rows.next());
			assertTrue("Use a disposable R3 database", rows.getString(1).startsWith("bms_test_r3_"));
		}
		assertEquals("55000", assertThrows(SQLException.class, () -> BmsSchema.migrate(source)).getSQLState());

		var database = new BmsDatabase() {
			@Override
			public Connection getConnection() throws SQLException {
				return source.getConnection();
			}

			@Override
			public boolean isAvailable() {
				return true;
			}
		};
		var store = new R3StringRepository(database);
		assertEquals("55000", assertThrows(SQLException.class, () -> FeatureSchemaMigration.migrate(database))
				.getSQLState());
		var initial = store.synchronize(definition(500));
		var oldVersion = store.currentConfigVersion(1);
		assertEquals(initial, store.synchronize(definition(500)));
		assertEquals(oldVersion, store.currentConfigVersion(1));
		var updated = store.synchronize(definition(550), oldVersion, null);
		assertEquals(initial.id(), updated.id());
		assertEquals(550, store.findByIndex(1).orElseThrow().ratedResistanceUohm(), 0);
		assertEquals("40001", assertThrows(SQLException.class, () -> store.synchronize(definition(600),
				oldVersion, null)).getSQLState());

		try (var connection = source.getConnection()) {
			assertEquals(500, ((Number) StringConfigVersionStore.settingsUsed(connection, initial.id(), oldVersion)
					.get("rated_resistance_uohm")).doubleValue(), 0);
		}

		store.delete(updated);
		assertFalse(store.findByIndex(1).isPresent());
		assertTrue(store.list().isEmpty());
		try (var connection = source.getConnection(); var query = connection.createStatement();
				var rows = query.executeQuery("""
						SELECT (SELECT count(*) FROM bms.battery_string_config_version),
						       (SELECT count(*) FROM bms.string_change),
						       (SELECT count(*) FROM bms.audit_action),
						       (SELECT count(*) FROM pg_tables WHERE schemaname='bms')
						""")) {
			assertTrue(rows.next());
			assertEquals(2, rows.getInt(1));
			assertEquals(3, rows.getInt(2));
			assertEquals(3, rows.getInt(3));
			assertEquals(29, rows.getInt(4));
		}
	}

	private static Definition definition(double resistance) {
		return new Definition(1, "R3 test string", 24, "Brand", "Model", 100, 1.8, 2.25, 2.35, resistance,
				0, 0, 0, 0, "bridge0", 1);
	}
}
