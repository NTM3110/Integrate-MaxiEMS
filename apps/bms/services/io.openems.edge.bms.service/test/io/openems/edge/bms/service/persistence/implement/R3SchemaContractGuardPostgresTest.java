package io.openems.edge.bms.service.persistence.implement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.Assume;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;

/** Checks the R3 readiness guard against the real, pre-provisioned schema. */
public class R3SchemaContractGuardPostgresTest {
	@Test
	public void cleanR3PassesReadiness() throws SQLException {
		try (var connection = openFixture()) {
			assertVersionAndTableCount(connection);
			SchemaContractGuard.requireR3(connection);
		}
	}

	@Test
	public void nullableAuditDiffFailsReadinessWithoutChangingVersionOrTableCount() throws SQLException {
		try (var connection = openFixture(); var statement = connection.createStatement()) {
			requireDisposableDatabase(statement);
			connection.setAutoCommit(false);
			try {
				statement.execute("ALTER TABLE bms.asset_change ALTER COLUMN changes DROP NOT NULL");
				assertVersionAndTableCount(connection);
				var error = assertThrows(SQLException.class, () -> SchemaContractGuard.requireR3(connection));
				assertEquals("55000", error.getSQLState());
				assertTrue(error.getMessage().contains("Expected native JSONB audit diffs"));
			} finally {
				connection.rollback();
			}
			SchemaContractGuard.requireR3(connection);
		}
	}

	@Test
	public void directJsonStorageFailsReadinessWithoutChangingVersionOrTableCount() throws SQLException {
		assertRejected("""
				ALTER TABLE bms.site ADD COLUMN readiness_test_payload JSON
				""");
		assertRejected("""
				ALTER TABLE bms.site ADD COLUMN readiness_test_payload JSONB
				""");
	}

	@Test
	public void nestedJsonStorageFailsReadinessWithoutChangingVersionOrTableCount() throws SQLException {
		assertRejected("""
				CREATE DOMAIN bms.readiness_test_domain AS JSONB;
				CREATE TYPE bms.readiness_test_composite AS (payload bms.readiness_test_domain[]);
				ALTER TABLE bms.site ADD COLUMN readiness_test_payload bms.readiness_test_composite
				""");
	}

	private static Connection openFixture() throws SQLException {
		var url = System.getenv("BMS_R3_TEST_POSTGRES_URL");
		Assume.assumeTrue("Disposable R3 PostgreSQL fixture required", url != null && !url.isBlank());
		var source = new PGSimpleDataSource();
		source.setUrl(url);
		source.setUser(System.getenv("BMS_R3_TEST_POSTGRES_USER"));
		source.setPassword(System.getenv("BMS_R3_TEST_POSTGRES_PASSWORD"));
		return source.getConnection();
	}

	private static void assertRejected(String ddl) throws SQLException {
		try (var connection = openFixture(); var statement = connection.createStatement()) {
			requireDisposableDatabase(statement);
			connection.setAutoCommit(false);
			try {
				SchemaContractGuard.requireR3(connection);
				statement.execute(ddl);
				assertVersionAndTableCount(connection);
				var error = assertThrows(SQLException.class, () -> SchemaContractGuard.requireR3(connection));
				assertEquals("55000", error.getSQLState());
				assertTrue(error.getMessage().contains("bms.site.readiness_test_payload"));
			} finally {
				connection.rollback();
			}
			SchemaContractGuard.requireR3(connection);
		}
	}

	private static void requireDisposableDatabase(Statement statement) throws SQLException {
		try (var row = statement.executeQuery("SELECT current_database()")) {
			assertTrue(row.next());
			assertEquals("bms_test_r3_verification", row.getString(1));
		}
	}

	private static void assertVersionAndTableCount(Connection connection) throws SQLException {
		try (var statement = connection.createStatement(); var row = statement.executeQuery("""
				SELECT installed_schema_version, (SELECT count(*) FROM pg_tables WHERE schemaname='bms')
				FROM bms.site WHERE id=1
				""")) {
			assertTrue(row.next());
			assertEquals(15, row.getInt(1));
			assertEquals(29, row.getInt(2));
		}
	}
}
