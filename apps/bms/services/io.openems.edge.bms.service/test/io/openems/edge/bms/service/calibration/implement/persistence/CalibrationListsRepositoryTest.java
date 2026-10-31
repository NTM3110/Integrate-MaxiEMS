package io.openems.edge.bms.service.calibration.implement.persistence;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import java.sql.SQLException;
import java.util.List;

import org.junit.Test;

public class CalibrationListsRepositoryTest {

	@Test
	public void legacyCodesPreserveOrderDuplicatesAndSqlNullPresence() throws SQLException {
		assertEquals(List.of("CURRENT_MISSING", "SNAPSHOT_STALE", "CURRENT_MISSING"),
				CalibrationListsSchemaMigration.decodeLegacy(
						"[\"CURRENT_MISSING\",\"SNAPSHOT_STALE\",\"CURRENT_MISSING\"]", false));
		assertEquals(List.of(), CalibrationListsSchemaMigration.decodeLegacy("[]", true));
		assertNull(CalibrationListsSchemaMigration.decodeLegacy(null, true));
	}

	@Test
	public void unknownDocumentTypesAndNullEntriesBlockMigration() {
		for (var input : List.of("{}", "null", "42", "true", "\"CURRENT_MISSING\"", "[null]", "[1]",
				"[true]", "[{\"code\":\"CURRENT_MISSING\"}]", "[[\"CURRENT_MISSING\"]]", "[\"\"]",
				"[\"   \"]")) {
			var error = assertThrows(SQLException.class,
					() -> CalibrationListsSchemaMigration.decodeLegacy(input, true));
			assertEquals("22023", error.getSQLState());
		}
		assertThrows(SQLException.class, () -> CalibrationListsSchemaMigration.decodeLegacy(null, false));
	}
}
