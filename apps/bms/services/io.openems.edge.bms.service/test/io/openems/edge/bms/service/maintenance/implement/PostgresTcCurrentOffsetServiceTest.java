package io.openems.edge.bms.service.maintenance.implement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import org.junit.jupiter.api.Test;

import io.openems.edge.bms.service.persistence.implement.BmsDatabase;

public class PostgresTcCurrentOffsetServiceTest {

	// The module's Gradle runner still discovers tests through JUnit 4.
	@Test
	@org.junit.Test
	public void publishesOffsetAfterCommitOnly() throws SQLException {
		var db = mock(BmsDatabase.class);
		var load = connection("SELECT ", 0, -11, 0);
		var save = connection("UPDATE bms.site SET tc_current_offset_modbus2 = ?", 0, -11, 47);
		when(db.usesR3Schema()).thenReturn(true);
		when(db.getConnection()).thenReturn(load, save);
		var service = new PostgresTcCurrentOffsetService(db);

		doAnswer(ignored -> {
			assertEquals(0, service.offsetRaw("modbus2"));
			return null;
		}).when(save).commit();
		assertEquals(47, service.saveOffsetRaw("modbus2", 47));
		assertEquals(47, service.offsetRaw("modbus2"));
		assertEquals(-11, service.offsetRaw("modbus1"));
		assertEquals(0, service.offsetRaw("other"));
		verify(save).commit();
	}

	@Test
	@org.junit.Test
	public void rollsBackFailedCommitAndRetainsPreviousOffsets() throws SQLException {
		var db = mock(BmsDatabase.class);
		var load = connection("SELECT ", 2, -11, 10);
		var save = connection("UPDATE bms.site SET tc_current_offset_modbus1 = ?", 2, 12, 10);
		when(db.usesR3Schema()).thenReturn(true);
		when(db.getConnection()).thenReturn(load, save);
		var service = new PostgresTcCurrentOffsetService(db);
		doThrow(new SQLException("Commit failed")).when(save).commit();

		assertThrows(SQLException.class, () -> service.saveOffsetRaw("modbus1", 12));
		assertEquals(-11, service.offsetRaw("modbus1"));
		verify(save).rollback();
	}

	@Test
	@org.junit.Test
	public void resetsAllOffsetsAfterCommitAndRetainsThemOnFailure() throws SQLException {
		var db = mock(BmsDatabase.class);
		var load = connection("SELECT ", 2, -11, 10);
		var sql = "UPDATE bms.site SET tc_current_offset_modbus0 = 0, tc_current_offset_modbus1 = 0, "
				+ "tc_current_offset_modbus2 = 0";
		var failedReset = connection(sql, 0, 0, 0);
		var successfulReset = connection(sql, 0, 0, 0);
		when(db.usesR3Schema()).thenReturn(true);
		when(db.getConnection()).thenReturn(load, failedReset, successfulReset);
		var service = new PostgresTcCurrentOffsetService(db);
		doThrow(new SQLException("Commit failed")).when(failedReset).commit();
		doAnswer(ignored -> {
			assertEquals(2, service.offsetRaw("modbus0"));
			assertEquals(-11, service.offsetRaw("modbus1"));
			assertEquals(10, service.offsetRaw("modbus2"));
			return null;
		}).when(successfulReset).commit();

		assertThrows(SQLException.class, service::resetAllOffsets);
		assertEquals(2, service.offsetRaw("modbus0"));
		assertEquals(-11, service.offsetRaw("modbus1"));
		assertEquals(10, service.offsetRaw("modbus2"));
		verify(failedReset).rollback();

		service.resetAllOffsets();
		assertEquals(0, service.offsetRaw("modbus0"));
		assertEquals(0, service.offsetRaw("modbus1"));
		assertEquals(0, service.offsetRaw("modbus2"));
		verify(successfulReset).commit();
	}

	@Test
	@org.junit.Test
	public void rejectsInvalidPortOrOffsetBeforeConnecting() throws SQLException {
		var db = mock(BmsDatabase.class);
		var service = new PostgresTcCurrentOffsetService(db);
		clearInvocations(db);

		assertThrows(IllegalArgumentException.class, () -> service.saveOffsetRaw("other", 0));
		assertThrows(IllegalArgumentException.class, () -> service.saveOffsetRaw("modbus0", -32768));
		assertThrows(IllegalArgumentException.class, () -> service.saveOffsetRaw("modbus1", 32768));
		verifyNoMoreInteractions(db);
	}

	@Test
	@org.junit.Test
	public void retriesUnavailableR3OffsetsWithoutReturningAnIncorrectZero() throws SQLException {
		var db = mock(BmsDatabase.class);
		var loaded = connection("SELECT ", 7, -11, 0);
		when(db.usesR3Schema()).thenReturn(true);
		when(db.getConnection()).thenThrow(new SQLException("Unavailable"))
				.thenThrow(new SQLException("Still unavailable")).thenReturn(loaded);
		var service = new PostgresTcCurrentOffsetService(db);

		assertThrows(IllegalStateException.class, () -> service.offsetRaw("modbus0"));
		assertEquals(7, service.offsetRaw("modbus0"));
		assertEquals(-11, service.offsetRaw("modbus1"));
		verify(db, times(3)).getConnection();
	}

	@Test
	@org.junit.Test
	public void failedDatabaseStartupDoesNotLookLikeAZeroOffset() {
		var db = mock(BmsDatabase.class);
		var service = new PostgresTcCurrentOffsetService(db);

		assertThrows(IllegalStateException.class, () -> service.offsetRaw("modbus0"));

		when(db.isAvailable()).thenReturn(true);
		assertEquals(0, service.offsetRaw("modbus0"));
	}

	private static Connection connection(String sqlPrefix, int port1, int port2, int port3) throws SQLException {
		var connection = mock(Connection.class);
		var statement = mock(PreparedStatement.class);
		var rows = mock(ResultSet.class);
		when(connection.prepareStatement(startsWith(sqlPrefix))).thenReturn(statement);
		when(statement.executeQuery()).thenReturn(rows);
		when(rows.next()).thenReturn(true);
		when(rows.getInt(1)).thenReturn(port1);
		when(rows.getInt(2)).thenReturn(port2);
		when(rows.getInt(3)).thenReturn(port3);
		return connection;
	}
}
