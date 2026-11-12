package io.openems.edge.bms.service.calibration.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParser;

import io.openems.edge.bms.service.calibration.model.CalibrationEventConfiguration;

/** Explicit fixed-column calibration configuration. JSON exists only at the API/legacy adapter boundary. */
public final class CalibrationConfigurationRepository {
	private static final Gson GSON=new GsonBuilder().serializeNulls().create();
	private enum Kind { STRING, INT, LONG, NUM }
	private record Field(String name,String column,Kind kind) { }
	private static final Field[] FIELDS={
		new Field("eventType","event_type",Kind.STRING),
		new Field("stringKey","string_key_at_create",Kind.STRING),
		new Field("cellCount","cell_count",Kind.INT),
		new Field("ratedCapacityAh","rated_capacity_ah",Kind.NUM),
		new Field("capacityReferenceAh","capacity_basis_ah",Kind.NUM),
		new Field("referenceBaselineAh","initial_measured_capacity_ah",Kind.NUM),
		new Field("cutoffVoltagePerCell","cutoff_cell_voltage_v",Kind.NUM),
		new Field("floatVoltagePerCell","float_cell_voltage_v",Kind.NUM),
		new Field("boostVoltagePerCell","boost_cell_voltage_v",Kind.NUM),
		new Field("currentDirection","current_direction",Kind.STRING),
		new Field("mappingVersion","mapping_version",Kind.LONG),
		new Field("floatTemperatureCoefficientMvPerCellC","float_temperature_coefficient_mv_per_cell_c",Kind.NUM),
		new Field("boostTemperatureCoefficientMvPerCellC","boost_temperature_coefficient_mv_per_cell_c",Kind.NUM),
		new Field("currentDeadbandA","current_deadband_a",Kind.NUM),
		new Field("sampleIntervalSeconds","evaluation_interval_seconds",Kind.INT),
		new Field("snapshotFreshnessSeconds","snapshot_freshness_seconds",Kind.INT),
		new Field("dischargeMethod","discharge_method",Kind.STRING),
		new Field("dischargeEndpointMode","discharge_endpoint_mode",Kind.STRING),
		new Field("targetDodPercent","target_dod_pct",Kind.NUM),
		new Field("initialFloatCurrentLimitA","initial_float_current_limit_a",Kind.NUM),
		new Field("periodicFloatCurrentLimitA","periodic_float_current_limit_a",Kind.NUM),
		new Field("floatOvercurrentReferenceA","float_overcurrent_reference_a",Kind.NUM),
		new Field("dischargeVoltageFloorPolicy","discharge_voltage_floor_policy",Kind.STRING),
		new Field("floatStableDurationMinutes","float_stable_duration_minutes",Kind.INT),
		new Field("floatVoltageToleranceV","float_voltage_tolerance_v",Kind.NUM),
		new Field("floatCurrentMinA","float_current_min_a",Kind.NUM),
		new Field("floatCurrentMaxA","float_current_max_a",Kind.NUM),
		new Field("chargeCurrentLimitA","charge_current_limit_a",Kind.NUM),
		new Field("safetyFloorVoltagePerCell","safety_floor_cell_voltage_v",Kind.NUM),
		new Field("floatVoltageTolerancePerCellV","float_voltage_tolerance_per_cell_v",Kind.NUM),
		new Field("boostVoltageTolerancePerCellV","boost_voltage_tolerance_per_cell_v",Kind.NUM)
	};
	private static final Set<String> KEYS=Stream.of(FIELDS).map(Field::name).collect(Collectors.toUnmodifiableSet());
	private CalibrationConfigurationRepository() { }

	public static void migrate(Connection connection) throws SQLException {
		try (var sql=connection.createStatement()) {
			sql.execute("""
				CREATE TABLE IF NOT EXISTS bms.calibration_event_configuration (
					event_id BIGINT PRIMARY KEY REFERENCES bms.calibration_event(id) ON DELETE CASCADE,
					event_type VARCHAR(32) NOT NULL,
					string_key_at_create VARCHAR(80) NOT NULL,
					cell_count INTEGER NOT NULL,
					rated_capacity_ah NUMERIC NOT NULL,
					capacity_basis_ah NUMERIC NOT NULL,
					initial_measured_capacity_ah NUMERIC,
					cutoff_cell_voltage_v NUMERIC NOT NULL,
					float_cell_voltage_v NUMERIC NOT NULL,
					boost_cell_voltage_v NUMERIC NOT NULL,
					current_direction VARCHAR(16) NOT NULL,
					mapping_version BIGINT NOT NULL,
					float_temperature_coefficient_mv_per_cell_c NUMERIC NOT NULL,
					boost_temperature_coefficient_mv_per_cell_c NUMERIC NOT NULL,
					current_deadband_a NUMERIC NOT NULL,
					evaluation_interval_seconds INTEGER NOT NULL,
					snapshot_freshness_seconds INTEGER NOT NULL,
					discharge_method VARCHAR(32),
					discharge_endpoint_mode VARCHAR(32),
					target_dod_pct NUMERIC,
					initial_float_current_limit_a NUMERIC NOT NULL,
					periodic_float_current_limit_a NUMERIC NOT NULL,
					float_overcurrent_reference_a NUMERIC NOT NULL,
					discharge_voltage_floor_policy VARCHAR(80) NOT NULL,
					float_stable_duration_minutes INTEGER NOT NULL,
					float_voltage_tolerance_v NUMERIC NOT NULL,
					float_current_min_a NUMERIC NOT NULL,
					float_current_max_a NUMERIC NOT NULL,
					charge_current_limit_a NUMERIC NOT NULL,
					safety_floor_cell_voltage_v NUMERIC NOT NULL,
					CHECK(cell_count>0 AND rated_capacity_ah>0 AND capacity_basis_ah>0),
					CHECK(mapping_version>=0 AND current_deadband_a>=0 AND evaluation_interval_seconds BETWEEN 1 AND 300 AND snapshot_freshness_seconds>0),
					CHECK(current_direction IN ('POSITIVE','NEGATIVE')),
					CHECK(cutoff_cell_voltage_v>0 AND float_cell_voltage_v>0 AND boost_cell_voltage_v>0),
					CHECK(initial_measured_capacity_ah IS NULL OR initial_measured_capacity_ah>0),
					CHECK(safety_floor_cell_voltage_v>0 AND safety_floor_cell_voltage_v<cutoff_cell_voltage_v),
					CHECK(float_current_min_a>=0 AND float_current_max_a>=float_current_min_a AND charge_current_limit_a>0),
					CHECK(float_stable_duration_minutes>0 AND float_voltage_tolerance_v>0),
					CHECK(initial_float_current_limit_a>0 AND periodic_float_current_limit_a>0 AND float_overcurrent_reference_a>periodic_float_current_limit_a))
				""");
			sql.execute("""
				ALTER TABLE bms.calibration_event_configuration ADD COLUMN IF NOT EXISTS string_config_version_id BIGINT
					REFERENCES bms.battery_string_config_version(id)
				""");
			sql.execute("ALTER TABLE bms.calibration_event_configuration ADD COLUMN IF NOT EXISTS float_voltage_tolerance_per_cell_v NUMERIC CHECK (float_voltage_tolerance_per_cell_v >= 0)");
			sql.execute("ALTER TABLE bms.calibration_event_configuration ADD COLUMN IF NOT EXISTS boost_voltage_tolerance_per_cell_v NUMERIC CHECK (boost_voltage_tolerance_per_cell_v >= 0)");
			sql.execute("""
				DO $$ BEGIN
				 IF NOT EXISTS(SELECT 1 FROM pg_constraint WHERE conrelid='bms.calibration_event_configuration'::regclass AND conname='calibration_voltage_range_pair') THEN
				  ALTER TABLE bms.calibration_event_configuration ADD CONSTRAINT calibration_voltage_range_pair CHECK (
				   (float_voltage_tolerance_per_cell_v IS NULL AND boost_voltage_tolerance_per_cell_v IS NULL)
				   OR (float_voltage_tolerance_per_cell_v IS NOT NULL AND boost_voltage_tolerance_per_cell_v IS NOT NULL));
				 END IF;
				END $$
				""");
			boolean legacy;
			try (var rows=sql.executeQuery("SELECT 1 FROM information_schema.columns WHERE table_schema='bms' AND table_name='calibration_event' AND column_name='configuration_snapshot'")) { legacy=rows.next(); }
			if (legacy) {
				try (var query=connection.prepareStatement("SELECT id,configuration_snapshot FROM bms.calibration_event ORDER BY id");var rows=query.executeQuery()) {
					while (rows.next()) {
						var raw=JsonParser.parseString(rows.getString(2));
						if (!raw.isJsonObject() || !KEYS.containsAll(raw.getAsJsonObject().keySet()))
							throw new SQLException("Unknown calibration configuration field for event "+rows.getLong(1),"22023");
						CalibrationEventConfiguration value;
						try { value=CalibrationEventStore.configuration(rows.getString(2)); }
						catch (RuntimeException error) { throw new SQLException("Invalid calibration configuration for event "+rows.getLong(1),"22023",error); }
						insert(connection,rows.getLong(1),value);
					}
				}
				sql.execute("ALTER TABLE bms.calibration_event DROP COLUMN configuration_snapshot");
			}
			// This function builds an API projection from columns; it stores no document.
			sql.execute("""
				CREATE OR REPLACE FUNCTION bms.calibration_configuration_json(owner_event_id BIGINT) RETURNS jsonb
				LANGUAGE sql STABLE AS $$ SELECT jsonb_build_object(
					'eventType',config.event_type,
					'stringKey',config.string_key_at_create,
					'cellCount',config.cell_count,
					'ratedCapacityAh',config.rated_capacity_ah,
					'capacityReferenceAh',config.capacity_basis_ah,
					'referenceBaselineAh',config.initial_measured_capacity_ah,
					'cutoffVoltagePerCell',config.cutoff_cell_voltage_v,
					'floatVoltagePerCell',config.float_cell_voltage_v,
					'floatVoltageTolerancePerCellV',config.float_voltage_tolerance_per_cell_v,
					'boostVoltageTolerancePerCellV',config.boost_voltage_tolerance_per_cell_v,
					'boostVoltagePerCell',config.boost_cell_voltage_v,
					'currentDirection',config.current_direction,
					'mappingVersion',config.mapping_version,
					'floatTemperatureCoefficientMvPerCellC',config.float_temperature_coefficient_mv_per_cell_c,
					'boostTemperatureCoefficientMvPerCellC',config.boost_temperature_coefficient_mv_per_cell_c,
					'currentDeadbandA',config.current_deadband_a,
					'sampleIntervalSeconds',config.evaluation_interval_seconds,
					'snapshotFreshnessSeconds',config.snapshot_freshness_seconds,
					'dischargeMethod',config.discharge_method,
					'dischargeEndpointMode',config.discharge_endpoint_mode,
					'targetDodPercent',config.target_dod_pct,
					'initialFloatCurrentLimitA',config.initial_float_current_limit_a,
					'periodicFloatCurrentLimitA',config.periodic_float_current_limit_a,
					'floatOvercurrentReferenceA',config.float_overcurrent_reference_a,
					'dischargeVoltageFloorPolicy',config.discharge_voltage_floor_policy,
					'floatStableDurationMinutes',config.float_stable_duration_minutes,
					'floatVoltageToleranceV',config.float_voltage_tolerance_v,
					'floatCurrentMinA',config.float_current_min_a,
					'floatCurrentMaxA',config.float_current_max_a,
					'chargeCurrentLimitA',config.charge_current_limit_a,
					'safetyFloorVoltagePerCell',config.safety_floor_cell_voltage_v) FROM bms.calibration_event_configuration config WHERE config.event_id=owner_event_id $$
				""");
			sql.execute("""
				CREATE OR REPLACE FUNCTION bms.guard_calibration_configuration() RETURNS trigger AS $$
				BEGIN
					IF TG_OP='DELETE' AND COALESCE(current_setting('bms.calibration.delete_draft_event_id',true)=OLD.event_id::text,false)
						AND EXISTS(SELECT 1 FROM bms.calibration_event e WHERE e.id=OLD.event_id AND e.status='DRAFT') THEN RETURN OLD; END IF;
					IF TG_OP='UPDATE' AND current_setting('bms.calibration.start_draft_event_id',true)=OLD.event_id::text
						AND EXISTS(SELECT 1 FROM bms.calibration_event e
							JOIN bms.battery_string_config_version v ON v.string_id=e.string_id
							WHERE e.id=OLD.event_id AND e.status='DRAFT' AND v.id=NEW.string_config_version_id)
						THEN RETURN NEW; END IF;
					RAISE EXCEPTION 'calibration configuration is immutable' USING ERRCODE='55000';
				END $$ LANGUAGE plpgsql
				""");
			sql.execute("DROP TRIGGER IF EXISTS calibration_configuration_immutable ON bms.calibration_event_configuration");
			sql.execute("CREATE TRIGGER calibration_configuration_immutable BEFORE UPDATE OR DELETE ON bms.calibration_event_configuration FOR EACH ROW EXECUTE FUNCTION bms.guard_calibration_configuration()");
		}
	}

	public static void insert(Connection connection,long eventId,CalibrationEventConfiguration value) throws SQLException {
		var columns=Stream.of(FIELDS).map(Field::column).collect(Collectors.joining(","));
		var parameters=Stream.of(FIELDS).map(field->"?").collect(Collectors.joining(","));
		var object=GSON.toJsonTree(value).getAsJsonObject();
		try (var insert=connection.prepareStatement("INSERT INTO bms.calibration_event_configuration(event_id,"+columns+") VALUES(?,"+parameters+") ON CONFLICT(event_id) DO NOTHING")) {
			insert.setLong(1,eventId);
			for (var index=0;index<FIELDS.length;index++) {
				var field=FIELDS[index];var item=object.get(field.name());var parameter=index+2;
				if (item==null || item.isJsonNull()) insert.setNull(parameter,field.kind()==Kind.STRING?Types.VARCHAR:Types.NUMERIC);
				else switch(field.kind()) {
				case STRING -> insert.setString(parameter,item.getAsString());
				case INT -> insert.setInt(parameter,item.getAsInt());
				case LONG -> insert.setLong(parameter,item.getAsLong());
				case NUM -> insert.setBigDecimal(parameter,item.getAsBigDecimal());
				}
			}
			if (insert.executeUpdate()==0) {
				try (var query=connection.prepareStatement("SELECT bms.calibration_configuration_json(?)")) {
					query.setLong(1,eventId);
					try(var rows=query.executeQuery()) {
						if (!rows.next() || !object.equals(JsonParser.parseString(rows.getString(1))))
							throw new SQLException("Conflicting typed configuration for event "+eventId,"22023");
					}
				}
			}
		}
	}
}
