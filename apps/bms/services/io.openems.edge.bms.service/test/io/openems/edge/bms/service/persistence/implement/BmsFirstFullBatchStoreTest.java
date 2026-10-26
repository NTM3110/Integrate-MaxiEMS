package io.openems.edge.bms.service.persistence.implement;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.doThrow;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;

import org.junit.Test;

import io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.CompletedBatch;
import io.openems.edge.bms.bridge.modbus.api.BmsModbusBatchBridge.Outcome;

public class BmsFirstFullBatchStoreTest {
	@Test
	public void requiresAllConfiguredDevicesAndSuccessfulCommit() throws Exception {
		var database = mock(BmsDatabase.class);
		var connection = mock(Connection.class);
		var query = mock(PreparedStatement.class);
		var insert = mock(PreparedStatement.class);
		var rows = mock(ResultSet.class);
		when(database.isAvailable()).thenReturn(true);
		when(database.getConnection()).thenReturn(connection);
		when(connection.prepareStatement(anyString())).thenReturn(query, insert);
		when(query.executeQuery()).thenReturn(rows);
		when(rows.next()).thenReturn(true, false);
		when(rows.getString(1)).thenReturn("str1");
		when(rows.getInt(2)).thenReturn(1);
		var store = new BmsFirstFullBatchStoreImpl();
		var field = BmsFirstFullBatchStoreImpl.class.getDeclaredField("database");
		field.setAccessible(true);
		field.set(store, database);
		var batch = new CompletedBatch(UUID.randomUUID().toString(), 1, 0, 1000,
				Map.of("bmsHuasuTc-str1", Outcome.SUCCESS, "bmsHuasuTa-str1-cell1", Outcome.SUCCESS));
		assertTrue(store.save("bridge0", batch));
		verify(connection).commit();

		when(connection.prepareStatement(anyString())).thenReturn(query);
		when(rows.next()).thenReturn(true, false);
		assertFalse(store.save("bridge0", new CompletedBatch(batch.generation(), 2, 0, 1000,
				Map.of("bmsHuasuTc-str1", Outcome.SUCCESS))));
		verify(connection).rollback();

		when(connection.prepareStatement(anyString())).thenReturn(query, insert);
		when(rows.next()).thenReturn(true, false);
		doThrow(new SQLException("unavailable")).when(connection).commit();
		assertFalse(store.save("bridge0", batch));
		verify(connection, times(2)).rollback();
	}
}
