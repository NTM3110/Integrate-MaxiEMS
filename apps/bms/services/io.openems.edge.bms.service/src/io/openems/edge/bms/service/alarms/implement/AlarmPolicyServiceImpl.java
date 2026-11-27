package io.openems.edge.bms.service.alarms.implement;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Reference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonObject;
import io.openems.edge.bms.service.monitoring.contracts.AlarmPolicyService;
import io.openems.edge.bms.service.monitoring.model.AlarmPolicy;
import io.openems.edge.bms.service.persistence.implement.AuditChangeEntries;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;
import io.openems.edge.bms.service.reference.implement.persistence.R3ApprovedTestReferenceReader;
import io.openems.edge.bms.service.reference.model.ApprovedTestReference;

@Component(service = AlarmPolicyService.class, immediate = true)
public final class AlarmPolicyServiceImpl implements AlarmPolicyService {
	private static final Logger LOG = LoggerFactory.getLogger(AlarmPolicyServiceImpl.class);
	private static final String COLUMNS = "low_cell_deviation_fraction,high_cell_deviation_fraction,battery_voltage_low_v,battery_voltage_high_v,resistance_baseline_multiplier,cell_temperature_above_average_c,cell_temperature_above_ambient_c,float_current_baseline_multiplier,charge_overcurrent_capacity_fraction,low_soc_pct,high_ambient_temperature_c,midpoint_imbalance_v";
	@Reference private BmsDatabase database;
	private record Cache(Map<String, AlarmPolicy> policies, Map<String, Double> capacities,
			Map<String, ApprovedTestReference> testReferences, Map<String, Double> configuredFloatVoltages) { }
	private volatile Cache cache = new Cache(Map.of(), Map.of(), Map.of(), Map.of());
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
		boolean r3 = this.database.usesR3Schema();
		return new CachedConfiguration(snapshot.policies().getOrDefault(key, AlarmPolicy.defaults(key)),
				snapshot.capacities().getOrDefault(key, Double.NaN), r3, r3 ? snapshot.testReferences().get(key) : null,
				r3 ? snapshot.configuredFloatVoltages().getOrDefault(key, Double.NaN) : Double.NaN);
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
				if (this.database.usesR3Schema()) {
					var saved = saveR3(connection, key, expectedVersion, mode, thresholds, actor);
					connection.commit();
					remember(saved);
					return saved;
				}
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
	private static AlarmPolicy saveR3(Connection connection, String key, long version, AlarmPolicy.Mode mode,
			AlarmPolicy.Thresholds thresholds, String actor) throws SQLException {
		var columns = COLUMNS.split(",");
		var assignments = java.util.Arrays.stream(columns).map(column -> "alarm_" + column + "=?").toList();
		try (var lock = connection.prepareStatement("""
				SELECT alarm_policy_epoch FROM bms.battery_string WHERE string_key=? AND config_present FOR UPDATE
				""")) {
			lock.setString(1, key);
			try (var row = lock.executeQuery()) {
				if (!row.next()) throw new IllegalArgumentException("BMS string not found");
				if (row.getLong(1) != version) throw new IllegalArgumentException("ALARM_POLICY_VERSION_CONFLICT");
			}
		}
		try (var write = connection.prepareStatement("""
				WITH previous AS MATERIALIZED (
				    SELECT * FROM bms.battery_string WHERE string_key=? AND config_present
				), next AS (
				    UPDATE bms.battery_string s SET alarm_mode=?,alarm_policy_epoch=s.alarm_policy_epoch+1,%s
				    FROM previous p WHERE s.id=p.id RETURNING s.*
				), audit AS (
				    INSERT INTO bms.audit_action (recorded_at,actor_kind,actor_account_id,actor_name_at_action,
				        actor_role_at_action,command_code,outcome)
				    SELECT now(),'ACCOUNT',a.id,a.display_name,a.bms_role,'SAVE_ALARM_POLICY','SUCCESS'
				    FROM bms.account a CROSS JOIN next WHERE a.username=? AND a.enabled AND a.bms_role='PLATFORM_ADMIN'
				    RETURNING id
				)
				INSERT INTO bms.string_change (action_id,string_id,change_kind,observation_state,
				    expected_alarm_policy_epoch,changes)
				SELECT a.id,p.id,'ALARM_POLICY','KNOWN',p.alarm_policy_epoch,bms.audit_jsonb_diff(%s,%s)
				FROM previous p CROSS JOIN next n CROSS JOIN audit a
				""".formatted(String.join(",", assignments), alarmAuditValues("p", columns),
						alarmAuditValues("n", columns)))) {
			write.setString(1, key);
			write.setString(2, mode.name());
			double[] values = { thresholds.lowCellDeviationFraction(), thresholds.highCellDeviationFraction(),
					thresholds.batteryVoltageLowV(), thresholds.batteryVoltageHighV(), thresholds.resistanceBaselineMultiplier(),
					thresholds.cellTemperatureAboveAverageC(), thresholds.cellTemperatureAboveAmbientC(),
					thresholds.floatCurrentBaselineMultiplier(), thresholds.chargeOvercurrentCapacityFraction(),
					thresholds.lowSocPct(), thresholds.highAmbientTemperatureC(), thresholds.midpointImbalanceV() };
			for (int i = 0; i < values.length; i++) write.setDouble(3 + i, values[i]);
			write.setString(3 + values.length, actor);
			if (write.executeUpdate() != 1) throw new SecurityException("Administrator permission is required to save alarm policy");
		}
		return readR3(connection, key);
	}

	private static String alarmAuditValues(String alias, String[] columns) {
		var thresholds = java.util.Arrays.stream(columns)
				.map(column -> "'alarm." + column + "'," + alias + ".alarm_" + column).toList();
		return "jsonb_build_object('alarm.mode'," + alias + ".alarm_mode," + String.join(",", thresholds) + ")";
	}

	@Override
	public JsonObject listChanges(String key, int limit) throws SQLException {
		validateKey(key);
		AuditChangeEntries.validateLimit(limit);
		if (!this.database.usesR3Schema()) return AuditChangeEntries.empty();
		try (var connection = this.database.getConnection();
				var query = connection.prepareStatement("""
					SELECT a.id,a.recorded_at,a.actor_name_at_action,c.changes
					FROM bms.battery_string s
					JOIN bms.string_change c ON c.string_id=s.id
					JOIN bms.audit_action a ON a.id=c.action_id
					WHERE s.string_key=? AND s.config_present AND c.change_kind='ALARM_POLICY'
					    AND c.changes <> '{}'::jsonb
					ORDER BY a.recorded_at DESC,a.id DESC LIMIT ?
					""")) {
			query.setString(1, key);
			query.setInt(2, limit);
			return AuditChangeEntries.read(query);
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
		var next = new HashMap<>(this.cache.policies());
		next.put(value.stringKey(), value);
		this.cache = new Cache(Map.copyOf(next), this.cache.capacities(), this.cache.testReferences(), this.cache.configuredFloatVoltages());
	}

	synchronized void refresh() {
		boolean r3 = this.database.usesR3Schema();
		if (!this.database.isAvailable()) {
			this.clearTestReferences();
			return;
		}
		try (var connection = this.database.getConnection();
				var query = connection.prepareStatement(r3 ? """
					SELECT s.string_key,v.capacity_ah,s.id,v.float_voltage*v.cell_count FROM bms.battery_string s
					JOIN bms.battery_string_config_version v ON (v.string_id,v.id)=(s.id,s.current_config_version_id)
					WHERE s.config_present
					""" : "SELECT string_key,capacity_ah FROM bms.bms_string"); var rows = query.executeQuery()) {
			var policies = new HashMap<String, AlarmPolicy>();
			var capacities = new HashMap<String, Double>();
			var references = new HashMap<String, ApprovedTestReference>();
			var configuredFloatVoltages = new HashMap<String, Double>();
			while (rows.next()) {
				var key = rows.getString(1);
				policies.put(key, r3 ? readR3(connection, key) : read(connection, key));
				var capacity = rows.getBigDecimal(2);
				if (capacity != null) {
					capacities.put(key, capacity.doubleValue());
				}
				if (r3) {
					var floatVoltage = rows.getBigDecimal(4);
					if (floatVoltage != null && floatVoltage.signum() > 0) {
						configuredFloatVoltages.put(key, floatVoltage.doubleValue());
					}
					var reference = R3ApprovedTestReferenceReader.read(connection, rows.getObject(3, UUID.class));
					if (reference != null) {
						references.put(key, reference);
					}
				}
			}
			this.cache = new Cache(Map.copyOf(policies), Map.copyOf(capacities), Map.copyOf(references), Map.copyOf(configuredFloatVoltages));
		} catch (SQLException | RuntimeException error) {
			this.clearTestReferences();
			LOG.warn("Unable to refresh alarm configuration; approved test references are unavailable", error);
		}
	}

	private void clearTestReferences() {
		if (!this.cache.testReferences().isEmpty()) {
			this.cache = new Cache(this.cache.policies(), this.cache.capacities(), Map.of(), this.cache.configuredFloatVoltages());
		}
	}

	private static void validateKey(String key) {
		if (key == null || !key.matches("str[1-9][0-9]*")) throw new IllegalArgumentException("Invalid stringKey");
	}
}
