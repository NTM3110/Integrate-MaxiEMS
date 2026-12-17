package io.openems.edge.bms.service.persistence.implement;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/** Schema checks for migrations and runtime readiness. */
final class SchemaContractGuard {
	private SchemaContractGuard() { }

	static void requireLegacySchema(Connection connection) throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT to_regclass('bms.battery_string') IS NOT NULL
				    OR to_regtype('bms.finite_numeric') IS NOT NULL
				"""); var result = query.executeQuery()) {
			if (result.next() && result.getBoolean(1)) {
				throw new SQLException("BMS R3 requires an R3 backend; refusing to apply legacy schema migrations",
						"55000");
			}
		}
	}

	static void requireR3(Connection connection) throws SQLException {
		try (var query = connection.prepareStatement("""
				SELECT installed_schema_version,
				    (SELECT count(*) FROM pg_tables WHERE schemaname='bms'),
				    to_regclass('bms.schema_version') IS NULL
				FROM bms.site WHERE id=1
				"""); var result = query.executeQuery()) {
			if (!result.next() || result.getInt(1) != 17 || result.getInt(2) != 29 || !result.getBoolean(3)) {
				throw new SQLException("Expected pre-provisioned BMS R3 schema version 17 with 29 tables", "55000");
			}
		}
		try (var query = connection.prepareStatement("""
				SELECT EXISTS(SELECT 1 FROM information_schema.columns
				    WHERE table_schema='bms' AND table_name='account' AND column_name='deleted_at'
				        AND data_type='timestamp with time zone')
				"""); var result = query.executeQuery()) {
			if (!result.next() || !result.getBoolean(1)) {
				throw new SQLException("Expected account deletion timestamp in bms.account", "55000");
			}
		}
		assertTypedStorage(connection, true);
		try (var query = connection.prepareStatement("""
				SELECT count(*) = 3 FROM information_schema.columns
				WHERE table_schema = 'bms' AND table_name = 'site'
				    AND column_name IN ('tc_current_offset_modbus0', 'tc_current_offset_modbus1', 'tc_current_offset_modbus2')
				    AND data_type = 'smallint' AND is_nullable = 'NO'
				"""); var result = query.executeQuery()) {
			if (!result.next() || !result.getBoolean(1)) {
				throw new SQLException("Expected typed TC current offsets in bms.site", "55000");
			}
		}
		try (var query = connection.prepareStatement("""
				SELECT count(*) = 2 AND to_regprocedure('bms.audit_jsonb_diff(jsonb,jsonb)') IS NOT NULL
				FROM information_schema.columns
				WHERE table_schema = 'bms' AND table_name IN ('asset_change', 'string_change')
				    AND column_name = 'changes' AND udt_schema = 'pg_catalog' AND udt_name = 'jsonb'
				    AND domain_name IS NULL AND is_nullable = 'NO'
				"""); var result = query.executeQuery()) {
			if (!result.next() || !result.getBoolean(1)) {
				throw new SQLException("Expected native JSONB audit diffs in bms.asset_change and bms.string_change",
						"55000");
			}
		}
	}

	static void requireSupportedVersion(Connection connection) throws SQLException {
		try(var query=connection.prepareStatement("SELECT max(version) FROM bms.schema_version");var row=query.executeQuery()) {
			if(row.next() && row.getInt(1)>14)throw new SQLException("Installed BMS schema is newer than this backend; refusing downgrade","55000");
		}
	}

	static void retireUnusedTables(Connection connection) throws SQLException {
		for(var table:List.of("string_operation","soh_schedule","latest_value","measurement_raw","measurement_hourly")) {
			boolean exists;
			try(var query=connection.prepareStatement("SELECT to_regclass(?)")) {
				query.setString(1,"bms."+table);try(var row=query.executeQuery()){row.next();exists=row.getString(1)!=null;}
			}
			if(!exists)continue;
			try(var query=connection.prepareStatement("SELECT EXISTS(SELECT 1 FROM bms."+table+")");var row=query.executeQuery()) {
				row.next();if(row.getBoolean(1))throw new SQLException("Retired table contains unclassified records: bms."+table,"22023");
			}
			try(var sql=connection.createStatement()){sql.execute("DROP TABLE bms."+table);}
		}
	}

	static void retireLegacyStringThreshold(Connection connection)throws SQLException {
		boolean exists;
		try(var q=connection.prepareStatement("SELECT to_regclass('bms.string_threshold')");var row=q.executeQuery()){row.next();exists=row.getString(1)!=null;}
		if(!exists)return;
		try(var sql=connection.createStatement()) {
			for(var column:List.of("low_voltage","high_voltage","high_temperature","high_resistance"))
				if(TypedNonCalibrationMigration.columnExists(connection,"string_threshold",column))
					try(var q=connection.prepareStatement("SELECT 1 FROM bms.string_threshold WHERE COALESCE("+column+",0)<>0 LIMIT 1");var row=q.executeQuery()) {
						if(row.next())throw new SQLException("Legacy absolute alarm thresholds require explicit mapping to the new alarm policy","22023");
					}
			if(TypedNonCalibrationMigration.columnExists(connection,"string_threshold","rated_resistance_uohm")) {
				try(var q=connection.prepareStatement("SELECT 1 FROM bms.string_threshold legacy JOIN bms.bms_string current ON current.id=legacy.string_id WHERE legacy.rated_resistance_uohm<0 OR legacy.rated_resistance_uohm::text IN ('NaN','Infinity','-Infinity') OR (legacy.rated_resistance_uohm>0 AND current.rated_resistance_uohm>0 AND legacy.rated_resistance_uohm<>current.rated_resistance_uohm) LIMIT 1");var row=q.executeQuery()) {
					if(row.next())throw new SQLException("Conflicting legacy R_NEW blocks threshold retirement","22023");
				}
				sql.execute("UPDATE bms.bms_string current SET rated_resistance_uohm=legacy.rated_resistance_uohm FROM bms.string_threshold legacy WHERE current.id=legacy.string_id AND legacy.rated_resistance_uohm>0 AND (current.rated_resistance_uohm IS NULL OR current.rated_resistance_uohm=0)");
			}
			sql.execute("DROP TABLE bms.string_threshold");
		}
	}

	static void assertTypedStorage(Connection connection) throws SQLException {
		assertTypedStorage(connection, false);
	}

	private static void assertTypedStorage(Connection connection, boolean allowAuditDiffs) throws SQLException {
		try (var query = connection.prepareStatement("""
			WITH RECURSIVE reachable(relation_name,column_name,type_oid,visited) AS (
			 SELECT relation.relname,attribute.attname,attribute.atttypid,ARRAY[attribute.atttypid]
			 FROM pg_class relation JOIN pg_namespace ns ON ns.oid=relation.relnamespace
			 JOIN pg_attribute attribute ON attribute.attrelid=relation.oid AND attribute.attnum>0 AND NOT attribute.attisdropped
			 WHERE ns.nspname='bms' AND relation.relkind IN ('r','p')
			 AND NOT (? AND relation.relname IN ('asset_change','string_change')
			     AND attribute.attname='changes' AND attribute.atttypid='pg_catalog.jsonb'::regtype)
			 UNION ALL
			 SELECT parent.relation_name,parent.column_name,edge.type_oid,parent.visited||edge.type_oid
			 FROM reachable parent JOIN pg_type datatype ON datatype.oid=parent.type_oid
			 CROSS JOIN LATERAL (
			  SELECT datatype.typbasetype AS type_oid WHERE datatype.typbasetype<>0
			  UNION SELECT datatype.typelem WHERE datatype.typelem<>0
			  UNION SELECT child.atttypid FROM pg_attribute child WHERE child.attrelid=datatype.typrelid AND child.attnum>0 AND NOT child.attisdropped
			 ) edge WHERE NOT edge.type_oid=ANY(parent.visited)
			)
			SELECT DISTINCT relation_name,column_name FROM reachable JOIN pg_type datatype ON datatype.oid=reachable.type_oid
			WHERE datatype.typname IN ('json','jsonb') ORDER BY relation_name,column_name
			""")) {
			query.setBoolean(1, allowAuditDiffs);
			try (var row = query.executeQuery()) {
				if (row.next()) {
					throw new SQLException("Unmigrated JSON storage remains: bms." + row.getString(1) + "." + row.getString(2),
							"55000");
				}
			}
		}
		try(var query=connection.prepareStatement("""
			SELECT table_name,column_name FROM information_schema.columns WHERE table_schema='bms'
			AND (table_name,column_name) IN (('calibration_process_runtime','quality_signature'),('calibration_event','final_result'),
			 ('calibration_stage','properties'),('calibration_process','properties'),('calibration_report','report_data'))
			""");var row=query.executeQuery()) {
			if(row.next())throw new SQLException("Unmigrated document field remains: bms."+row.getString(1)+"."+row.getString(2),"55000");
		}
	}
}
