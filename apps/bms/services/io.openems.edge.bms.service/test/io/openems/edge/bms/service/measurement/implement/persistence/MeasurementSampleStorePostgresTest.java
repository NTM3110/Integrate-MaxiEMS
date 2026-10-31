package io.openems.edge.bms.service.measurement.implement.persistence;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;

import io.openems.edge.bms.service.measurement.model.CanonicalMeasurement;
import io.openems.edge.bms.service.measurement.model.CanonicalMeasurement.Cell;
import io.openems.edge.bms.service.measurement.model.CanonicalMeasurement.Context;
import io.openems.edge.bms.service.measurement.model.CanonicalMeasurement.Source;
import io.openems.edge.bms.service.measurement.model.CanonicalMeasurement.Values;

/** Destructive fixture, refused unless the actual database is named bms_test_*. */
public class MeasurementSampleStorePostgresTest {

	private PGSimpleDataSource dataSource;
	private boolean disposableValidated;
	private UUID stringId;
	private UUID generation;

	@Before
	public void setUp() throws Exception {
		var url = System.getenv("BMS_TEST_POSTGRES_URL");
		Assume.assumeTrue("Disposable PostgreSQL URL required", url != null && !url.isBlank());
		this.dataSource = new PGSimpleDataSource();
		this.dataSource.setUrl(url);
		this.dataSource.setUser(System.getenv("BMS_TEST_POSTGRES_USER"));
		this.dataSource.setPassword(System.getenv("BMS_TEST_POSTGRES_PASSWORD"));
		try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement();
				var rows = statement.executeQuery("SELECT current_database()")) {
			rows.next();
			if (!rows.getString(1).startsWith("bms_test_")) {
				throw new IllegalStateException("Refusing destructive fixture outside bms_test_* database");
			}
			this.disposableValidated = true;
		}
		this.stringId = UUID.randomUUID();
		this.generation = UUID.randomUUID();
		try (var connection = this.connection(); var statement = connection.createStatement()) {
			statement.execute("DROP SCHEMA IF EXISTS bms CASCADE");
			statement.execute("CREATE SCHEMA bms");
			statement.execute("CREATE TABLE bms.bms_string(id UUID PRIMARY KEY)");
			MeasurementSchemaMigration.migrate(connection);
			statement.execute("""
					CREATE TABLE bms.section14_record(sample_id BIGINT PRIMARY KEY
					REFERENCES bms.measurement_sample(id) ON DELETE CASCADE)
					""");
			statement.execute("""
					CREATE TABLE bms.calibration_sample(id BIGSERIAL PRIMARY KEY,measurement_sample_id BIGINT NOT NULL
					REFERENCES bms.measurement_sample(id) ON DELETE CASCADE)
					""");
			MeasurementSchemaMigration.installOwnershipGuard(connection);
			try (var insert = connection.prepareStatement("INSERT INTO bms.bms_string VALUES (?)")) {
				insert.setObject(1, this.stringId);
				insert.executeUpdate();
			}
			connection.commit();
		}
	}

	@After
	public void tearDown() throws Exception {
		if (!this.disposableValidated) {
			return;
		}
		try (var connection = this.dataSource.getConnection(); var statement = connection.createStatement()) {
			statement.execute("DROP SCHEMA IF EXISTS bms CASCADE");
		}
	}

	@Test
	public void roundTripPreservesNullsCellsAndComputationContext() throws Exception {
		var measurement = this.measurement(239.5, 1, true);
		long id;
		try (var connection = this.connection()) {
			id = MeasurementSampleStore.findOrInsert(connection, measurement);
			bindSection14(connection, id);
			connection.commit();
		}
		try (var connection = this.connection()) {
			assertEquals(measurement, MeasurementSampleStore.load(connection, id));
			assertEquals(id, MeasurementSampleStore.findOrInsert(connection, measurement));
			connection.commit();
		}
	}

	@Test
	public void samePhysicalSourceDoesNotMergeDifferentValuesOrContextOrCells() throws Exception {
		try (var connection = this.connection()) {
			long first = MeasurementSampleStore.findOrInsert(connection, this.measurement(239.5, 1, true));
			long changedValue = MeasurementSampleStore.findOrInsert(connection, this.measurement(239.6, 1, true));
			long changedContext = MeasurementSampleStore.findOrInsert(connection, this.measurement(239.5, 2, true));
			long changedCells = MeasurementSampleStore.findOrInsert(connection, this.measurement(239.5, 1, false));
			assertEquals(4, java.util.Set.of(first, changedValue, changedContext, changedCells).size());
			for (var id : List.of(first, changedValue, changedContext, changedCells)) {
				bindSection14(connection, id);
			}
			connection.commit();
		}
	}

	@Test
	public void noBindingCannotCommitAsDisguisedRawHistory() throws Exception {
		try (var connection = this.connection()) {
			MeasurementSampleStore.findOrInsert(connection, this.measurement(239.5, 1, true));
			assertEquals("23514", assertThrows(SQLException.class, connection::commit).getSQLState());
			connection.rollback();
			assertEquals(0L, count(connection));
		}
	}

	@Test
	public void removingLastOwnerFailsButRemovingOneOfTwoOwnersWorks() throws Exception {
		long id;
		try (var connection = this.connection()) {
			id = MeasurementSampleStore.findOrInsert(connection, this.measurement(239.5, 1, true));
			bindSection14(connection, id);
			connection.commit();
		}
		try (var connection = this.connection(); var statement = connection.createStatement()) {
			statement.executeUpdate("DELETE FROM bms.section14_record");
			assertEquals("23514", assertThrows(SQLException.class, connection::commit).getSQLState());
			connection.rollback();
			try (var insert = connection.prepareStatement("INSERT INTO bms.calibration_sample(measurement_sample_id) VALUES (?)")) {
				insert.setLong(1, id);
				insert.executeUpdate();
			}
			statement.executeUpdate("DELETE FROM bms.section14_record");
			connection.commit();
			assertEquals(1L, count(connection));
		}
	}

	@Test
	public void persistedObservationCannotBeRewrittenAndNoJsonColumnsExist() throws Exception {
		try (var connection = this.connection()) {
			long id = MeasurementSampleStore.findOrInsert(connection, this.measurement(239.5, 1, true));
			bindSection14(connection, id);
			connection.commit();
			try (var statement = connection.createStatement()) {
				assertEquals("23514", assertThrows(SQLException.class,
						() -> statement.executeUpdate("UPDATE bms.measurement_sample SET battery_voltage_v=999"))
						.getSQLState());
				connection.rollback();
				assertEquals("23514", assertThrows(SQLException.class,
						() -> statement.executeUpdate("DELETE FROM bms.measurement_cell_sample"))
						.getSQLState());
				connection.rollback();
				try (var rows = statement.executeQuery("""
						SELECT count(*) FROM information_schema.columns WHERE table_schema='bms'
						AND data_type IN ('json','jsonb')
						""")) {
					rows.next();
					assertEquals(0L, rows.getLong(1));
				}
			}
		}
	}

	@Test
	public void concurrentWritersReuseOnlyAfterFirstBindingCommits() throws Exception {
		var measurement = this.measurement(239.5, 1, true);
		var executor = Executors.newSingleThreadExecutor();
		var started = new CountDownLatch(1);
		try (var first = this.connection()) {
			long firstId = MeasurementSampleStore.findOrInsert(first, measurement);
			var second = executor.submit(() -> {
				try (var connection = this.connection()) {
					started.countDown();
					long id = MeasurementSampleStore.findOrInsert(connection, measurement);
					bindSection14(connection, id);
					connection.commit();
					return id;
				}
			});
			assertTrue(started.await(5, TimeUnit.SECONDS));
			bindSection14(first, firstId);
			first.commit();
			assertEquals(firstId, second.get(10, TimeUnit.SECONDS).longValue());
			assertEquals(1L, count(first));
		} finally {
			executor.shutdownNow();
			assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
		}
	}

	@Test
	public void concurrentLastOwnerDeletesCannotLeaveAnOrphan() throws Exception {
		this.concurrentOwnerDeletes(Connection.TRANSACTION_READ_COMMITTED, "23514");
	}

	@Test
	public void repeatableReadRejectsStaleConcurrentOwnerRemoval() throws Exception {
		this.concurrentOwnerDeletes(Connection.TRANSACTION_REPEATABLE_READ, "40001");
	}

	private void concurrentOwnerDeletes(int isolation, String expectedState) throws Exception {
		try (var connection = this.connection()) {
			long id = MeasurementSampleStore.findOrInsert(connection, this.measurement(239.5, 1, true));
			bindSection14(connection, id);
			try (var insert = connection.prepareStatement(
					"INSERT INTO bms.calibration_sample(measurement_sample_id) VALUES (?)")) {
				insert.setLong(1, id);
				insert.executeUpdate();
			}
			connection.commit();
		}
		var executor = Executors.newSingleThreadExecutor();
		var snapshotReady = new CountDownLatch(1);
		try (var first = this.connection(); var statement = first.createStatement()) {
			statement.executeUpdate("DELETE FROM bms.section14_record");
			var second = executor.submit(() -> {
				try (var connection = this.connection()) {
					connection.setTransactionIsolation(isolation);
					try (var delete = connection.createStatement()) {
						// Establish a snapshot before the first deletion commits.
						assertEquals(1L, count(connection));
						snapshotReady.countDown();
						try {
							delete.executeUpdate("DELETE FROM bms.calibration_sample");
							connection.commit();
							return "unexpected commit";
						} catch (SQLException expected) {
							connection.rollback();
							return expected.getSQLState();
						}
					}
				}
			});
			assertTrue(snapshotReady.await(5, TimeUnit.SECONDS));
			first.commit();
			assertEquals(expectedState, second.get(10, TimeUnit.SECONDS));
			assertEquals(1L, count(first));
			try (var rows = statement.executeQuery("SELECT count(*) FROM bms.calibration_sample")) {
				rows.next();
				assertEquals(1L, rows.getLong(1));
			}
		} finally {
			executor.shutdownNow();
			assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
		}
	}

	@Test
	public void directCellInsertCannotExceedConfiguredCellCount() throws Exception {
		try (var connection = this.connection(); var statement = connection.createStatement()) {
			long id = MeasurementSampleStore.findOrInsert(connection, this.measurement(239.5, 1, false));
			assertEquals("23514", assertThrows(SQLException.class, () -> statement.executeUpdate(
					"INSERT INTO bms.measurement_cell_sample(sample_id,cell_index) VALUES(" + id + ",111)"))
					.getSQLState());
			connection.rollback();
		}
	}

	@Test
	public void invalidMeasurementsFailBeforePersistence() {
		assertThrows(IllegalArgumentException.class, () -> this.measurement(Double.NaN, 1, true));
		var source = new Source(this.generation, 1, Instant.parse("2026-10-29T00:00:00.123456789Z"));
		assertEquals(Instant.parse("2026-10-29T00:00:00.123456Z"), source.measuredAt());
		var one = this.measurement(239.5, 1, true);
		var other = this.measurement(239.6, 1, true);
		assertNotEquals(one, other);
		assertThrows(IllegalArgumentException.class, () -> new CanonicalMeasurement(one.stringId(), one.source(),
				one.context(), one.values(), List.of(new Cell(111, 2.2, null, null, null, null, null,
						"FRESH", null, null, null, null))));
	}

	private CanonicalMeasurement measurement(double voltage, long mappingVersion, boolean includeCells) {
		var source = new Source(this.generation, 42, Instant.parse("2026-10-29T00:00:00.123456789Z"));
		var context = new Context(110, 1793232000123L, "FRESH", "POSITIVE", mappingVersion, "VALID", null,
				null, "COULOMB_COUNTING", "CAPACITY", 2.5, 2.5, false);
		var values = new Values(voltage, 119.5, 2.5, 598.75, null, 2.1, 2.2, 2.17, 1500D, 1400D,
				25D, 27D, 26D, 80D, 4.5, 92D, 85D, 1, 2, 1, 2, 1, 110);
		var cells = includeCells
				? List.of(new Cell(2, 2.2, 1400D, 27D, 81D, 99D, 0.96, "FRESH", null, 1793232000123L, null, null),
						new Cell(1, 2.1, 1500D, 25D, 79D, 85D, 0.95, "FRESH", null, 1793232000123L, null, null))
				: List.<Cell>of();
		return new CanonicalMeasurement(this.stringId, source, context, values, cells);
	}

	private Connection connection() throws SQLException {
		var connection = this.dataSource.getConnection();
		connection.setAutoCommit(false);
		return connection;
	}

	private static void bindSection14(Connection connection, long id) throws SQLException {
		try (var insert = connection.prepareStatement("INSERT INTO bms.section14_record VALUES (?) ON CONFLICT DO NOTHING")) {
			insert.setLong(1, id);
			insert.executeUpdate();
		}
	}

	private static long count(Connection connection) throws SQLException {
		try (var statement = connection.createStatement();
				var rows = statement.executeQuery("SELECT count(*) FROM bms.measurement_sample")) {
			rows.next();
			return rows.getLong(1);
		}
	}
}
