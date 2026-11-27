package io.openems.edge.bms.service.persistence.implement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import org.junit.Assume;
import org.junit.Test;
import org.postgresql.ds.PGSimpleDataSource;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.openems.edge.bms.service.alarms.implement.AlarmPolicyServiceImpl;
import io.openems.edge.bms.service.assets.implement.PostgresAssetManagementService;
import io.openems.edge.bms.service.monitoring.model.AlarmPolicy;
import io.openems.edge.bms.service.strings.implement.persistence.repository.R3StringRepository;
import io.openems.edge.bms.service.strings.model.BmsStringModels.Definition;

/** Uses its own disposable database prepared with the real R3 migrations. */
public class R3AssetManagementPostgresTest {
	@Test
	public void readsCurrentConfigurationAndSavesOnlyAssetOwnedValues() throws Exception {
		var url = System.getenv("BMS_R3_ASSET_TEST_POSTGRES_URL");
		Assume.assumeTrue("Fresh R3 Asset fixture required", url != null && !url.isBlank());
		var source = new PGSimpleDataSource();
		source.setUrl(url);
		source.setUser(System.getenv("BMS_R3_ASSET_TEST_POSTGRES_USER"));
		source.setPassword(System.getenv("BMS_R3_ASSET_TEST_POSTGRES_PASSWORD"));
		try (var connection = source.getConnection(); var query = connection.createStatement();
				var rows = query.executeQuery("SELECT current_database()")) {
			assertTrue(rows.next());
			assertEquals("bms_test_r3_asset", rows.getString(1));
			SchemaContractGuard.requireR3(connection);
		}
		var database = new BmsDatabase() {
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
		var assets = new PostgresAssetManagementService();
		var databaseReference = PostgresAssetManagementService.class.getDeclaredField("database");
		databaseReference.setAccessible(true);
		databaseReference.set(assets, database);
		var strings = new R3StringRepository(database);
		var string = strings.synchronize(config("Config vendor A", 100));
		var actor = UUID.randomUUID();

		var first = assets.getString(1);
		assertTrue(first.get("profile").isJsonNull());
		var firstConfig = first.getAsJsonObject("configuration");
		assertEquals("Config vendor A", firstConfig.get("manufacturer").getAsString());
		assertEquals(100, firstConfig.get("ratedCapacity").getAsInt());
		assertEquals(24, firstConfig.get("cellQty").getAsInt());
		assertEquals(2.25, firstConfig.get("floatVoltage").getAsDouble(), 0);
		assertEquals(2.35, firstConfig.get("boostVoltage").getAsDouble(), 0);
		assertEquals(0.1, firstConfig.get("floatVoltageToleranceV").getAsDouble(), 0);
		assertEquals(0.1, firstConfig.get("boostVoltageToleranceV").getAsDouble(), 0);
		assertTrue(firstConfig.get("nominalCellVoltageV").isJsonNull());
		assertTrue(firstConfig.get("ratedVoltageV").isJsonNull());
		assertEquals(10, firstConfig.get("chargeCurrentLimitA").getAsDouble(), 0);

		try (var connection = source.getConnection();
				var insertActor = connection.prepareStatement("""
						INSERT INTO bms.account (id,username,credential_epoch,display_name,enabled,bms_role,
						    password_hash,salt,algorithm,changed_at,row_epoch)
						VALUES (?,'asset-r3-test',0,'Asset Test',true,'PLATFORM_ADMIN',
						    decode('01','hex'),decode('01','hex'),'fixture',now(),0)
						""");
				var insertLegacyValues = connection.prepareStatement("""
						INSERT INTO bms.asset (id,string_id,asset_type,manufacturer,normal_voltage,current_limit,
						    test_ocv,batch_lot_number,row_epoch,model)
						VALUES (?,?,'BMS_STRING_PROFILE','Legacy vendor',52.5,12.5,53,'Old lot',0,'Old model')
						""")) {
			insertActor.setObject(1, actor);
			insertActor.executeUpdate();
			insertLegacyValues.setObject(1, UUID.randomUUID());
			insertLegacyValues.setObject(2, string.id());
			insertLegacyValues.executeUpdate();
		}
		var configWithLegacyProfile = assets.getString(1);
		assertEquals(firstConfig, configWithLegacyProfile.get("configuration"));
		assertEquals("Config vendor A", configWithLegacyProfile.getAsJsonObject("profile").get("manufacturer").getAsString());
		assertEquals("", configWithLegacyProfile.getAsJsonObject("profile").get("normalVoltage").getAsString());
		assertEquals(10, configWithLegacyProfile.getAsJsonObject("profile").get("currentLimit").getAsBigDecimal().doubleValue(), 0);
		assertEquals("", configWithLegacyProfile.getAsJsonObject("profile").get("testOcv").getAsString());

		strings.synchronize(config("Config vendor B", 200).withNominalVoltages(1.2, 220));
		var latest = assets.getString(1);
		var latestConfig = latest.getAsJsonObject("configuration");
		assertNotEquals(firstConfig.get("versionId"), latestConfig.get("versionId"));
		assertEquals("Config vendor B", latestConfig.get("manufacturer").getAsString());
		assertEquals(200, latestConfig.get("ratedCapacity").getAsInt());
		assertEquals(1.2, latestConfig.get("nominalCellVoltageV").getAsDouble(), 0);
		assertEquals(220, latestConfig.get("ratedVoltageV").getAsInt());
		assertEquals(20, latestConfig.get("chargeCurrentLimitA").getAsDouble(), 0);

		strings.synchronize(config("Config vendor B", 250).withNominalVoltages(2.0, 110));
		var activeConfig = assets.getString(1).getAsJsonObject("configuration");
		assertNotEquals(latestConfig.get("versionId"), activeConfig.get("versionId"));
		assertEquals(2, activeConfig.get("nominalCellVoltageV").getAsDouble(), 0);
		assertEquals(110, activeConfig.get("ratedVoltageV").getAsInt());
		assertEquals(25, activeConfig.get("chargeCurrentLimitA").getAsDouble(), 0);
		try (var connection = source.getConnection();
				var query = connection.prepareStatement("""
						SELECT nominal_cell_voltage_v,rated_voltage_v,capacity_ah
						FROM bms.battery_string_config_version WHERE id=?
						""")) {
			query.setLong(1, latestConfig.get("versionId").getAsLong());
			try (var row = query.executeQuery()) {
				assertTrue(row.next());
				assertEquals(1.2, row.getDouble(1), 0);
				assertEquals(220, row.getInt(2));
				assertEquals(200, row.getDouble(3), 0);
			}
		}

		var site = blank("owner", "operationalTeam", "substation", "coordinates", "maxicomSerial");
		var asset = blank("dcLevel", "batteryBankId", "technology", "batchLotNumber", "manufacturingDate",
				"commissioningDate", "installationDate", "responsiblePerson", "sensorMapping", "sensorCalibrationStatus",
				"sohWarningThreshold", "sohReplaceThreshold", "replacementDate");
		asset.addProperty("batchLotNumber", "New lot");
		assets.save(site, 1, asset, actor); // The R3 form can omit source-owned fields.
		asset.addProperty("batchLotNumber", "Another lot");
		asset.addProperty("manufacturer", "Submitted vendor");
		asset.addProperty("normalVoltage", "54.3");
		asset.addProperty("currentLimit", "99");
		asset.addProperty("testOcv", "75");
		var saved = assets.save(site, 1, asset, actor); // An older client can still send them.
		assertEquals(activeConfig, saved.get("configuration"));
		assertEquals("Another lot", saved.getAsJsonObject("stringProfile").get("batchLotNumber").getAsString());
		assertEquals("Old model", saved.getAsJsonObject("stringProfile").get("model").getAsString());
		assertEquals("Config vendor B", saved.getAsJsonObject("stringProfile").get("manufacturer").getAsString());
		assertEquals(110, saved.getAsJsonObject("stringProfile").get("normalVoltage").getAsInt());
		assertEquals(25, saved.getAsJsonObject("stringProfile").get("currentLimit").getAsDouble(), 0);
		try (var connection = source.getConnection();
				var statement = connection.prepareStatement("""
						SELECT a.manufacturer,a.normal_voltage,a.current_limit,a.test_ocv,
						    c.changes,aa.actor_account_id
						FROM bms.asset a JOIN bms.asset_change c ON c.asset_id=a.id
						JOIN bms.audit_action aa ON aa.id=c.action_id
						WHERE a.string_id=? ORDER BY c.action_id DESC LIMIT 1
						""")) {
			statement.setObject(1, string.id());
			try (var rows = statement.executeQuery()) {
				assertTrue(rows.next());
				assertEquals("Legacy vendor", rows.getString(1));
				assertEquals(52.5, rows.getDouble(2), 0);
				assertEquals(12.5, rows.getDouble(3), 0);
				assertEquals(53, rows.getDouble(4), 0);
				assertEquals(JsonParser.parseString("""
						{"asset.batch_lot_number":{"old":"New lot","new":"Another lot"}}
						"""), JsonParser.parseString(rows.getString(5)));
				assertEquals(actor, rows.getObject(6, UUID.class));
			}
		}

		asset.addProperty("model", "New model");
		assets.save(site, 1, asset, actor);
		var change = latestChange(assets.listChanges(1, 1));
		assertEquals("Asset Test", change.get("actorName").getAsString());
		assertEquals(JsonParser.parseString("""
				{"asset.model":{"old":"Old model","new":"New model"}}
				"""), change.get("changes"));
		asset.remove("model");
		assets.save(site, 1, asset, actor);
		assertEquals("New model", assets.getString(1).getAsJsonObject("profile").get("model").getAsString());
		assertEquals(change, latestChange(assets.listChanges(1, 1)));
		try (var connection = source.getConnection(); var query = connection.createStatement();
				var rows = query.executeQuery("SELECT changes FROM bms.asset_change ORDER BY action_id DESC LIMIT 1")) {
			assertTrue(rows.next());
			assertEquals(new JsonObject(), JsonParser.parseString(rows.getString(1)));
		}

		asset.addProperty("model", "");
		site.addProperty("owner", "New owner");
		assets.save(site, 1, asset, actor);
		assertEquals(JsonParser.parseString("""
				{"asset.model":{"old":"New model","new":null},"site.owner":{"old":null,"new":"New owner"}}
				"""), latestChange(assets.listChanges(1, 1)).get("changes"));
		assertEquals(JsonParser.parseString("""
				{"site.owner":{"old":null,"new":"New owner"}}
				"""), latestChange(assets.listChanges(null, 1)).get("changes"));

		var alarm = new AlarmPolicyServiceImpl();
		var alarmDatabase = AlarmPolicyServiceImpl.class.getDeclaredField("database");
		alarmDatabase.setAccessible(true);
		alarmDatabase.set(alarm, database);
		var previous = alarm.get("str1");
		var defaults = previous.policy();
		var updated = new AlarmPolicy.Thresholds(defaults.lowCellDeviationFraction(),
				defaults.highCellDeviationFraction(), defaults.batteryVoltageLowV(), defaults.batteryVoltageHighV(),
				defaults.resistanceBaselineMultiplier(), defaults.cellTemperatureAboveAverageC(),
				defaults.cellTemperatureAboveAmbientC(), defaults.floatCurrentBaselineMultiplier(),
				defaults.chargeOvercurrentCapacityFraction(), 75, defaults.highAmbientTemperatureC(),
				defaults.midpointImbalanceV());
		var firstAlarmSave = alarm.save("str1", previous.version(), AlarmPolicy.Mode.CUSTOM, updated, "asset-r3-test");
		var alarmChange = latestChange(alarm.listChanges("str1", 1));
		assertEquals(JsonParser.parseString("""
				{"alarm.mode":{"old":"DEFAULT","new":"CUSTOM"},"alarm.low_soc_pct":{"old":70,"new":75}}
				"""), alarmChange.get("changes"));
		alarm.save("str1", firstAlarmSave.version(), AlarmPolicy.Mode.CUSTOM, updated, "asset-r3-test");
		assertEquals(alarmChange, latestChange(alarm.listChanges("str1", 1)));
	}

	private static JsonObject latestChange(JsonObject report) {
		return report.getAsJsonArray("entries").get(0).getAsJsonObject();
	}

	private static Definition config(String name, double capacity) {
		return new Definition(1, "Asset test string", 24, name, "Model", capacity, 1.8, 2.25, 2.35, 500,
				0, 0, 0, 0, "bridge0", 1);
	}

	private static JsonObject blank(String... fields) {
		var result = new JsonObject();
		for (var field : List.of(fields)) result.addProperty(field, "");
		return result;
	}
}
