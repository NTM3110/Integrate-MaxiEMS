package io.openems.edge.bms.service.calibration.implement.persistence;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.sql.SQLException;

import org.junit.Test;

import com.google.gson.JsonParser;

public class CalibrationReportRepositoryTest {

	@Test
	public void retirementRemovesOnlyNamedTracingFieldsAndPreservesBusinessFacts() {
		var input = JsonParser.parseString("""
			{"auditManifest":{"sampleCount":2},"auditManifestSha256":"retired","referenceCalibrationEventId":8,
			"calibrationEventId":9,"configuration":{"referenceBaselineAh":200},
			"stages":[{"properties":{"referenceEventId":7,"referenceValue":1.25,"calibrationProcessId":3}}]}
			""");
		var normalized = CalibrationReportRepository.retire(input).getAsJsonObject();
		assertFalse(normalized.has("auditManifest"));
		assertFalse(normalized.has("auditManifestSha256"));
		assertFalse(normalized.has("referenceCalibrationEventId"));
		assertEquals(9, normalized.get("calibrationEventId").getAsInt());
		assertEquals(200, normalized.getAsJsonObject("configuration").get("referenceBaselineAh").getAsInt());
		var properties = normalized.getAsJsonArray("stages").get(0).getAsJsonObject().getAsJsonObject("properties");
		assertFalse(properties.has("referenceEventId"));
		assertTrue(properties.has("referenceValue"));
		assertTrue(properties.has("calibrationProcessId"));
		assertTrue(input.getAsJsonObject().has("auditManifest"));
	}

	@Test
	public void unknownOrIncompleteReportDocumentsAndNonIntegerKeysFailClosed() {
		assertThrows(SQLException.class, () -> CalibrationReportRepository.normalize(JsonParser.parseString("{}")));
		assertThrows(SQLException.class,
				() -> CalibrationReportRepository.normalize(JsonParser.parseString("{\"unknownBusinessFact\":42}")));
		assertThrows(SQLException.class, () -> CalibrationReportRepository.integer(JsonParser.parseString("1.5")));
		assertThrows(SQLException.class, () -> CalibrationReportRepository.integer(JsonParser.parseString("\"12\"")));
		assertThrows(SQLException.class,
				() -> CalibrationReportRepository.integer(JsonParser.parseString("9223372036854775808")));
	}
}
