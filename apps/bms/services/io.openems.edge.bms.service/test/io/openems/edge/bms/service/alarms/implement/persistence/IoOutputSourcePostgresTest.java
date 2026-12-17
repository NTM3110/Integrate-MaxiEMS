package io.openems.edge.bms.service.alarms.implement.persistence;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Set;
import java.util.UUID;

import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;

import io.openems.edge.bms.service.monitoring.model.BmsMonitoringSnapshot.Alarm;
import io.openems.edge.bms.service.io.implement.BmsIoModuleServiceImpl;
import io.openems.edge.bms.service.io.model.IoModuleModels.StringOption;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;
import io.openems.edge.bms.service.strings.implement.persistence.repository.R3StringRepository;
import io.openems.edge.bms.service.strings.model.BmsStringModels.Definition;

/** Externally migrated, isolated R3 fixture; never accepts an operational database. */
public class IoOutputSourcePostgresTest {

	private PGSimpleDataSource source;
	private MonitoringAlarmStore store;
	private BmsDatabase database;
	private final UUID generation = UUID.randomUUID();
	private final Set<Alarm> selected = Set.of(Alarm.LOW_CELL_VOLTAGE, Alarm.BATTERY_VOLTAGE_HIGH);

	@Before
	public void setUp() throws Exception {
		var url = System.getenv("BMS_IO_TEST_POSTGRES_URL");
		Assume.assumeTrue("Explicit disposable I/O database is required", url != null && !url.isBlank());
		this.source = new PGSimpleDataSource();
		this.source.setUrl(url);
		this.source.setUser(System.getenv("BMS_IO_TEST_POSTGRES_USER"));
		this.source.setPassword(System.getenv("BMS_IO_TEST_POSTGRES_PASSWORD"));
		try (var connection = this.source.getConnection(); var statement = connection.createStatement();
				var rows = statement.executeQuery("""
					SELECT current_database(), installed_schema_version,
					    (SELECT count(*) FROM pg_tables WHERE schemaname='bms')
					FROM bms.site WHERE id=1
					""")) {
			assertTrue(rows.next());
			if (!rows.getString(1).startsWith("bms_test_io_")) {
				throw new IllegalStateException("Refusing I/O fixture outside bms_test_io_* database");
			}
			assertEquals(17, rows.getInt(2));
			assertEquals(29, rows.getInt(3));
		}
		try (var connection = this.source.getConnection(); var statement = connection.createStatement()) {
			statement.execute("TRUNCATE bms.battery_string CASCADE");
		}
		this.database = new BmsDatabase() {
			@Override
			public Connection getConnection() throws SQLException {
				return source.getConnection();
			}

			@Override
			public boolean isAvailable() {
				return true;
			}

			@Override
			public boolean usesR3Schema() {
				return true;
			}
		};
		var strings = new R3StringRepository(this.database);
		for (int index = 1; index <= 2; index++) {
			strings.synchronize(new Definition(index, "I/O fixture " + index, 24, "Brand", "Model", 100,
					1.8, 2.25, 2.35, 500, 0, 0, 0, 0, "fixtureBridge" + index, 1)
					.withNominalVoltages(2.0, 110));
		}
		this.store = new MonitoringAlarmStore(this.database);
	}

	@Test
	public void serviceListsConfiguredStringsUsingVersionedR3Names() throws Exception {
		var service = new StringOptionsService();
		var field = BmsIoModuleServiceImpl.class.getDeclaredField("database");
		field.setAccessible(true);
		field.set(service, this.database);
		var options = service.options();
		assertEquals(2, options.size());
		assertEquals("str1", options.get(0).stringKey());
		assertEquals("I/O fixture 1", options.get(0).alias());
		assertEquals("str2", options.get(1).stringKey());
		assertEquals("I/O fixture 2", options.get(1).alias());
	}

	private static final class StringOptionsService extends BmsIoModuleServiceImpl {
		java.util.List<StringOption> options() throws Exception {
			return this.strings();
		}
	}

	@Test
	public void configuredSourceWaitsForCurrentGenerationAndCompleteCheckpoint() throws Exception {
		var initial = this.store.ioOutputSource("str1", this.selected, this.generation, 1);
		assertTrue(initial.configured());
		assertFalse(initial.known());
		this.initialize("str1");
		assertTrue(this.store.ioOutputSource("str1", this.selected, this.generation, 1).known());
		assertFalse(this.store.ioOutputSource("str1", this.selected, UUID.randomUUID(), 1).known());
		assertTrue("An unprocessed newer frame must not starve the last confirmed source",
				this.store.ioOutputSource("str1", this.selected, this.generation, 2).known());
		assertFalse("A checkpoint ahead of the provider is not the observed source",
				this.store.ioOutputSource("str1", this.selected, this.generation, 0).known());
		assertFalse(this.store.ioOutputSource("str1", this.selected, null, 1).known());
		try (var connection = this.source.getConnection(); var statement = connection.createStatement()) {
			statement.execute("DELETE FROM bms.alarm_condition WHERE alarm_type='SENSOR_MODULE_FAILURE'");
		}
		assertFalse(this.store.ioOutputSource("str1", this.selected, this.generation, 1).known());
	}

	@Test
	public void selectedConfirmedAlarmsAggregateAcrossCellAndStringSubjects() throws Exception {
		this.initialize("str1");
		this.condition("str1", Alarm.LOW_CELL_VOLTAGE, "CELL:1", "ACTIVE");
		this.condition("str1", Alarm.LOW_CELL_VOLTAGE, "CELL:2", "ACTIVE");
		this.condition("str1", Alarm.BATTERY_VOLTAGE_HIGH, "STRING", "ACTIVE");
		this.condition("str1", Alarm.CHARGE_OVERCURRENT, "STRING", "ACTIVE");
		var value = this.store.ioOutputSource("str1", this.selected, this.generation, 1);
		assertTrue(value.known());
		assertTrue(value.dataActive());
		assertFalse(value.sensorActive());
		assertEquals(Set.of("LOW_CELL_VOLTAGE", "BATTERY_VOLTAGE_HIGH"), Set.copyOf(value.activeDataAlarms()));
		assertEquals(2, value.activeDataAlarms().size());
	}

	@Test
	public void pendingRaiseAndUnselectedDataDoNotLeakIntoDataOutput() throws Exception {
		this.initialize("str1");
		this.condition("str1", Alarm.LOW_CELL_VOLTAGE, "CELL:1", "PENDING_RAISE");
		this.condition("str1", Alarm.CHARGE_OVERCURRENT, "STRING", "ACTIVE");
		this.condition("str1", Alarm.SENSOR_MODULE_FAILURE, "STRING", "ACTIVE");
		var value = this.store.ioOutputSource("str1", this.selected, this.generation, 1);
		assertTrue(value.known());
		assertFalse(value.dataActive());
		assertTrue(value.sensorActive());
		assertTrue(value.activeDataAlarms().isEmpty());
		this.condition("str1", Alarm.LOW_CELL_VOLTAGE, "CELL:1", "ACTIVE");
		var emptySelection = this.store.ioOutputSource("str1", Set.of(), this.generation, 1);
		assertFalse(emptySelection.dataActive());
		assertTrue(emptySelection.sensorActive());
	}

	@Test
	public void legacyPerCellSensorStateCannotDriveGroupedSensorOutput() throws Exception {
		this.initialize("str1");
		this.condition("str1", Alarm.SENSOR_MODULE_FAILURE, "CELL:7", "ACTIVE");
		var groupedNormal = this.store.ioOutputSource("str1", this.selected, this.generation, 1);
		assertTrue(groupedNormal.known());
		assertFalse(groupedNormal.sensorActive());
		try (var connection = this.source.getConnection(); var statement = connection.createStatement()) {
			statement.execute("""
				DELETE FROM bms.alarm_condition
				WHERE alarm_type='SENSOR_MODULE_FAILURE' AND subject_key='STRING'
				""");
		}
		assertFalse("Legacy cell state is not the current grouped source",
				this.store.ioOutputSource("str1", this.selected, this.generation, 1).known());
	}

	@Test
	public void clearingAndLatchedAlarmsKeepOutputUntilInactive() throws Exception {
		this.initialize("str1");
		for (var status : new String[] { "ACTIVE", "PENDING_CLEAR", "LATCHED" }) {
			this.condition("str1", Alarm.LOW_CELL_VOLTAGE, "CELL:1", status);
			this.condition("str1", Alarm.SENSOR_MODULE_FAILURE, "STRING", status);
			var value = this.store.ioOutputSource("str1", this.selected, this.generation, 1);
			assertTrue(status, value.dataActive());
			assertTrue(status, value.sensorActive());
		}
		this.condition("str1", Alarm.LOW_CELL_VOLTAGE, "CELL:1", "INACTIVE");
		this.condition("str1", Alarm.SENSOR_MODULE_FAILURE, "STRING", "INACTIVE");
		var cleared = this.store.ioOutputSource("str1", this.selected, this.generation, 1);
		assertFalse(cleared.dataActive());
		assertFalse(cleared.sensorActive());
	}

	@Test
	public void freshProcessorLagIsUsableButStalledProcessorIsUnknown() throws Exception {
		this.initialize("str1");
		this.condition("str1", Alarm.SENSOR_MODULE_FAILURE, "STRING", "ACTIVE");
		assertTrue(this.store.ioOutputSource("str1", this.selected, this.generation, 2).known());
		try (var connection = this.source.getConnection(); var statement = connection.createStatement()) {
			statement.execute("""
				UPDATE bms.string_runtime SET alarm_updated_at=statement_timestamp()-interval '10 minutes'
				WHERE string_id=(SELECT id FROM bms.battery_string WHERE string_key='str1')
				""");
		}
		var currentCommitted = this.store.ioOutputSource("str1", this.selected, this.generation, 1);
		assertTrue("Old physical data must not clear a current committed sensor failure", currentCommitted.known());
		assertTrue(currentCommitted.sensorActive());
		assertFalse("A processor falling behind indefinitely is not a synchronized source",
				this.store.ioOutputSource("str1", this.selected, this.generation, 2).known());
	}

	@Test
	public void uncommittedTransitionAndOtherStringCannotChangeOutput() throws Exception {
		this.initialize("str1");
		this.initialize("str2");
		this.condition("str1", Alarm.LOW_CELL_VOLTAGE, "CELL:1", "ACTIVE");
		this.condition("str2", Alarm.SENSOR_MODULE_FAILURE, "STRING", "ACTIVE");
		try (var transaction = this.source.getConnection(); var statement = transaction.createStatement()) {
			transaction.setAutoCommit(false);
			statement.execute("""
				UPDATE bms.alarm_condition SET lifecycle_status='INACTIVE'
				WHERE alarm_type='LOW_CELL_VOLTAGE'
				""");
			statement.execute("""
				UPDATE bms.string_runtime SET alarm_last_publication_revision=2
				WHERE string_id=(SELECT id FROM bms.battery_string WHERE string_key='str1')
				""");
			var beforeCommit = this.store.ioOutputSource("str1", this.selected, this.generation, 1);
			assertTrue(beforeCommit.known());
			assertTrue(beforeCommit.dataActive());
			assertFalse(beforeCommit.sensorActive());
			var other = this.store.ioOutputSource("str2", this.selected, this.generation, 1);
			assertFalse(other.dataActive());
			assertTrue(other.sensorActive());
			transaction.commit();
		}
		assertFalse(this.store.ioOutputSource("str1", this.selected, this.generation, 1).known());
		var committed = this.store.ioOutputSource("str1", this.selected, this.generation, 2);
		assertTrue(committed.known());
		assertFalse(committed.dataActive());
	}

	@Test
	public void removedStringsAndReadFailureCannotReportAnActiveKnownSource() throws Exception {
		this.initialize("str1");
		this.condition("str1", Alarm.SENSOR_MODULE_FAILURE, "STRING", "ACTIVE");
		try (var connection = this.source.getConnection(); var statement = connection.createStatement()) {
			statement.execute("UPDATE bms.battery_string SET config_present=false WHERE string_key='str1'");
		}
		assertFalse(this.store.ioOutputSource("str1", this.selected, this.generation, 1).configured());
		assertFalse(this.store.ioOutputSource("str9", this.selected, this.generation, 1).configured());
		var failedStore = new MonitoringAlarmStore(new BmsDatabase() {
			@Override
			public Connection getConnection() throws SQLException {
				throw new SQLException("Fixture database unavailable");
			}

			@Override
			public boolean isAvailable() {
				return false;
			}

			@Override
			public boolean usesR3Schema() {
				return true;
			}
		});
		assertThrows(SQLException.class,
				() -> failedStore.ioOutputSource("str1", this.selected, this.generation, 1));
	}

	private void initialize(String key) throws Exception {
		try (var connection = this.source.getConnection(); var statement = connection.prepareStatement("""
			INSERT INTO bms.string_runtime
			(string_id,soc_initialized,history_initialized,alarm_initialized,
			 alarm_last_publication_generation,alarm_last_publication_revision,alarm_updated_at)
			SELECT id,false,false,true,?,1,statement_timestamp() FROM bms.battery_string WHERE string_key=?
			""")) {
			statement.setObject(1, this.generation);
			statement.setString(2, key);
			statement.executeUpdate();
		}
		this.condition(key, Alarm.SENSOR_MODULE_FAILURE, "STRING", "INACTIVE");
	}

	private void condition(String key, Alarm alarm, String subject, String status) throws Exception {
		try (var connection = this.source.getConnection(); var statement = connection.prepareStatement("""
			INSERT INTO bms.alarm_condition
			(string_id,alarm_type,subject_key,cell_index,lifecycle_status,raise_count,clear_count,
			 condition_active,updated_at)
			SELECT id,?,?,?,?,0,0,?,statement_timestamp() FROM bms.battery_string WHERE string_key=?
			ON CONFLICT (string_id,alarm_type,subject_key) DO UPDATE SET
			lifecycle_status=EXCLUDED.lifecycle_status,condition_active=EXCLUDED.condition_active
			""")) {
			statement.setString(1, alarm.name());
			statement.setString(2, subject);
			if (subject.startsWith("CELL:")) statement.setInt(3, Integer.parseInt(subject.substring(5)));
			else statement.setNull(3, java.sql.Types.INTEGER);
			statement.setString(4, status);
			statement.setBoolean(5, !"INACTIVE".equals(status) && !"LATCHED".equals(status));
			statement.setString(6, key);
			statement.executeUpdate();
		}
	}
}
