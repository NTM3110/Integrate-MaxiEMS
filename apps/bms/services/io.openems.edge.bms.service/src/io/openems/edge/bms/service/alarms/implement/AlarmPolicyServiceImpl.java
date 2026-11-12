package io.openems.edge.bms.service.alarms.implement;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.openems.edge.bms.service.monitoring.contracts.AlarmPolicyService;
import io.openems.edge.bms.service.monitoring.model.AlarmPolicy;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;

@Component(service = AlarmPolicyService.class, immediate = true)
public final class AlarmPolicyServiceImpl implements AlarmPolicyService {
	private static final Logger LOG = LoggerFactory.getLogger(AlarmPolicyServiceImpl.class);
	private static final String COLUMNS = "low_cell_deviation_fraction,high_cell_deviation_fraction,battery_voltage_low_v,battery_voltage_high_v,resistance_baseline_multiplier,cell_temperature_above_average_c,cell_temperature_above_ambient_c,float_current_baseline_multiplier,charge_overcurrent_capacity_fraction,low_soc_pct,high_ambient_temperature_c,midpoint_imbalance_v";
	@Reference private BmsDatabase database;
	private record Cache(Map<String,AlarmPolicy> policies,Map<String,Double> capacities) { }
	private volatile Cache cache = new Cache(Map.of(),Map.of());
	private ScheduledExecutorService executor;
	@Activate protected void activate() {
		this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
			var thread = new Thread(r, "bms-alarm-policy-cache"); thread.setDaemon(true); return thread;
		});
		this.executor.scheduleWithFixedDelay(this::refresh, 0, 10, TimeUnit.SECONDS);
	}
	@Deactivate protected void deactivate() {
		if (this.executor != null) this.executor.shutdownNow();
	}
	@Override public double cachedRatedCapacityAh(String key) { return this.cache.capacities().getOrDefault(key,Double.NaN); }
	@Override public AlarmPolicy cached(String key) { return this.cache.policies().getOrDefault(key, AlarmPolicy.defaults(key)); }
	@Override public CachedConfiguration cachedConfiguration(String key) {
		var snapshot=this.cache;
		return new CachedConfiguration(snapshot.policies().getOrDefault(key,AlarmPolicy.defaults(key)),snapshot.capacities().getOrDefault(key,Double.NaN));
	}

	@Override public synchronized AlarmPolicy get(String key) throws SQLException {
		validateKey(key);
		try (var connection = this.database.getConnection()) {
			var result = this.database.usesR3Schema() ? readR3(connection, key) : read(connection, key);
			remember(result);
			return result;
		}
	}
	@Override public synchronized AlarmPolicy save(String key, long expectedVersion, AlarmPolicy.Mode mode,
			AlarmPolicy.Thresholds requested, String actor) throws SQLException {
		validateKey(key);
		if (expectedVersion < 0 || expectedVersion==Long.MAX_VALUE || mode == null || requested == null || actor == null || actor.isBlank())
			throw new IllegalArgumentException("Invalid alarm policy command");
		var thresholds = mode == AlarmPolicy.Mode.DEFAULT ? AlarmPolicy.Thresholds.defaults() : requested;
		try (var connection = this.database.getConnection()) {
			connection.setAutoCommit(false);
			try {
				java.util.UUID stringId;
				try (var lock = connection.prepareStatement("SELECT id FROM bms.bms_string WHERE string_key=? FOR UPDATE")) {
					lock.setString(1, key);
					try (var row = lock.executeQuery()) {
						if (!row.next()) throw new IllegalArgumentException("BMS string not found");
						stringId = row.getObject(1, java.util.UUID.class);
					}
				}
				var previous = read(connection, key);
				if (previous.version() != expectedVersion) throw new IllegalArgumentException("ALARM_POLICY_VERSION_CONFLICT");
				try (var statement = connection.prepareStatement("INSERT INTO bms.alarm_policy(string_id,version,mode," + COLUMNS
						+ ",updated_at,updated_by) VALUES (?, ?, ?, ?,?,?,?,?,?,?,?,?,?,?,?, ?, ?) ON CONFLICT(string_id) DO UPDATE SET version=excluded.version,mode=excluded.mode,"
						+ "low_cell_deviation_fraction=excluded.low_cell_deviation_fraction,high_cell_deviation_fraction=excluded.high_cell_deviation_fraction,battery_voltage_low_v=excluded.battery_voltage_low_v,battery_voltage_high_v=excluded.battery_voltage_high_v,resistance_baseline_multiplier=excluded.resistance_baseline_multiplier,cell_temperature_above_average_c=excluded.cell_temperature_above_average_c,cell_temperature_above_ambient_c=excluded.cell_temperature_above_ambient_c,float_current_baseline_multiplier=excluded.float_current_baseline_multiplier,charge_overcurrent_capacity_fraction=excluded.charge_overcurrent_capacity_fraction,low_soc_pct=excluded.low_soc_pct,high_ambient_temperature_c=excluded.high_ambient_temperature_c,midpoint_imbalance_v=excluded.midpoint_imbalance_v" + ",updated_at=excluded.updated_at,updated_by=excluded.updated_by")) {
					int index = 1;
					statement.setObject(index++, stringId); statement.setLong(index++, expectedVersion + 1);
					statement.setString(index++, mode.name());
					statement.setDouble(index++, thresholds.lowCellDeviationFraction());
					statement.setDouble(index++, thresholds.highCellDeviationFraction());
					statement.setDouble(index++, thresholds.batteryVoltageLowV());
					statement.setDouble(index++, thresholds.batteryVoltageHighV());
					statement.setDouble(index++, thresholds.resistanceBaselineMultiplier());
					statement.setDouble(index++, thresholds.cellTemperatureAboveAverageC());
					statement.setDouble(index++, thresholds.cellTemperatureAboveAmbientC());
					statement.setDouble(index++, thresholds.floatCurrentBaselineMultiplier());
					statement.setDouble(index++, thresholds.chargeOvercurrentCapacityFraction());
					statement.setDouble(index++, thresholds.lowSocPct());
					statement.setDouble(index++, thresholds.highAmbientTemperatureC());
					statement.setDouble(index++, thresholds.midpointImbalanceV());
					statement.setTimestamp(index++, Timestamp.from(Instant.now())); statement.setString(index, actor);
					statement.executeUpdate();
				}
				var saved = read(connection, key);
				connection.commit(); remember(saved); return saved;
			} catch (SQLException | RuntimeException error) { connection.rollback(); throw error; }
		}
	}
	private static AlarmPolicy read(Connection connection, String key) throws SQLException {
		try (var statement = connection.prepareStatement("SELECT s.string_key,p.version,p.mode,p.updated_at,p.updated_by," + COLUMNS
				+ " FROM bms.bms_string s LEFT JOIN bms.alarm_policy p ON p.string_id=s.id WHERE s.string_key=?")) {
			statement.setString(1, key);
			try (var row = statement.executeQuery()) {
				if (!row.next()) throw new IllegalArgumentException("BMS string not found");
				if (row.getObject(2) == null) return AlarmPolicy.defaults(key);
				return new AlarmPolicy(key, row.getLong(2), AlarmPolicy.Mode.valueOf(row.getString(3)),
						new AlarmPolicy.Thresholds(row.getDouble(6), row.getDouble(7), row.getDouble(8), row.getDouble(9), row.getDouble(10), row.getDouble(11), row.getDouble(12), row.getDouble(13), row.getDouble(14), row.getDouble(15), row.getDouble(16), row.getDouble(17)),
						row.getTimestamp(4).toInstant(), row.getString(5));
			}
		}
	}
	private static AlarmPolicy readR3(Connection connection, String key) throws SQLException {
		var fields = java.util.Arrays.stream(COLUMNS.split(",")).map(column -> "s.alarm_" + column)
				.collect(java.util.stream.Collectors.joining(","));
		try (var statement = connection.prepareStatement("""
				SELECT s.alarm_policy_epoch,s.alarm_mode,a.recorded_at,a.actor_name_at_action,%s
				FROM bms.battery_string s
				LEFT JOIN LATERAL (
				    SELECT action.recorded_at,action.actor_name_at_action FROM bms.string_change change
				    JOIN bms.audit_action action ON action.id=change.action_id
				    WHERE change.string_id=s.id AND change.change_kind='ALARM_POLICY'
				    ORDER BY action.id DESC LIMIT 1
				) a ON true WHERE s.config_present AND s.string_key=?
				""".formatted(fields))) {
			statement.setString(1, key);
			try (var row = statement.executeQuery()) {
				if (!row.next()) throw new IllegalArgumentException("BMS string not found");
				var updated = row.getTimestamp(3);
				return new AlarmPolicy(key, row.getLong(1), AlarmPolicy.Mode.valueOf(row.getString(2)),
						new AlarmPolicy.Thresholds(row.getDouble(5), row.getDouble(6), row.getDouble(7),
								row.getDouble(8), row.getDouble(9), row.getDouble(10), row.getDouble(11),
								row.getDouble(12), row.getDouble(13), row.getDouble(14), row.getDouble(15),
								row.getDouble(16)), updated == null ? null : updated.toInstant(), row.getString(4));
			}
		}
	}

	private synchronized void remember(AlarmPolicy value) {
		var next = new java.util.HashMap<>(this.cache.policies()); next.put(value.stringKey(), value); this.cache = new Cache(Map.copyOf(next),this.cache.capacities());
	}
	private synchronized void refresh() {
		if (!this.database.isAvailable()) return;
		try (var connection = this.database.getConnection();
				var query = connection.prepareStatement(this.database.usesR3Schema() ? """
					SELECT s.string_key,v.capacity_ah FROM bms.battery_string s
					JOIN bms.battery_string_config_version v ON (v.string_id,v.id)=(s.id,s.current_config_version_id)
					WHERE s.config_present
					""" : "SELECT string_key,capacity_ah FROM bms.bms_string"); var rows = query.executeQuery()) {
			var next = new java.util.HashMap<String, AlarmPolicy>();
			var capacity = new java.util.HashMap<String,Double>();
			while (rows.next()) { var key = rows.getString(1); next.put(key, this.database.usesR3Schema() ? readR3(connection, key) : read(connection, key));var value=rows.getBigDecimal(2);if(value!=null)capacity.put(key,value.doubleValue()); }
			synchronized (this) { this.cache = new Cache(Map.copyOf(next),Map.copyOf(capacity)); }
		} catch (Exception error) { LOG.warn("Unable to refresh alarm policy; retaining last-known-good cache", error); }
	}
	private static void validateKey(String key) {
		if (key == null || !key.matches("str[1-9][0-9]*")) throw new IllegalArgumentException("Invalid stringKey");
	}
}
