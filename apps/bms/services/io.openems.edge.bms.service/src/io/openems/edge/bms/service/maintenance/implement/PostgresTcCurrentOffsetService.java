package io.openems.edge.bms.service.maintenance.implement;

import java.sql.ResultSet;
import java.sql.SQLException;

import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.openems.edge.bms.service.maintenance.contracts.TcCurrentOffsetService;
import io.openems.edge.bms.service.persistence.implement.BmsDatabase;

@Component(service = TcCurrentOffsetService.class)
public class PostgresTcCurrentOffsetService implements TcCurrentOffsetService {

	private static final Logger LOG = LoggerFactory.getLogger(PostgresTcCurrentOffsetService.class);
	private static final String OFFSET_COLUMNS =
			"tc_current_offset_modbus0, tc_current_offset_modbus1, tc_current_offset_modbus2";
	private static final Offsets ZERO_OFFSETS = new Offsets(0, 0, 0);

	private final BmsDatabase database;
	private volatile Offsets offsets;

	@Activate
	public PostgresTcCurrentOffsetService(@Reference BmsDatabase database) {
		this.database = database;
		if (database.usesR3Schema()) {
			try {
				this.offsets = this.loadOffsets();
			} catch (SQLException e) {
				LOG.warn("Unable to load TC current offsets from PostgreSQL; will retry on read", e);
			}
		}
	}

	@Override
	public int offsetRaw(String bridgeId) {
		return switch (bridgeId) {
		case "modbus0" -> this.currentOffsets().port1();
		case "modbus1" -> this.currentOffsets().port2();
		case "modbus2" -> this.currentOffsets().port3();
		case null, default -> 0;
		};
	}

	private Offsets currentOffsets() {
		var current = this.offsets;
		if (current != null) {
			return current;
		}
		if (!this.database.usesR3Schema()) {
			if (!this.database.isAvailable()) {
				throw new IllegalStateException("BMS PostgreSQL is unavailable");
			}
			return ZERO_OFFSETS;
		}
		synchronized (this) {
			if (this.offsets == null) {
				try {
					this.offsets = this.loadOffsets();
				} catch (SQLException e) {
					throw new IllegalStateException("Unable to load TC current offsets from PostgreSQL", e);
				}
			}
			return this.offsets;
		}
	}

	private Offsets loadOffsets() throws SQLException {
		try (var connection = this.database.getConnection();
				var query = connection.prepareStatement("SELECT " + OFFSET_COLUMNS + " FROM bms.site WHERE id = 1");
				var rows = query.executeQuery()) {
			return readOffsets(rows);
		}
	}

	@Override
	public synchronized int saveOffsetRaw(String bridgeId, int offsetRaw) throws SQLException {
		// Only these fixed column names may enter the statement.
		String column = switch (bridgeId) {
		case "modbus0" -> "tc_current_offset_modbus0";
		case "modbus1" -> "tc_current_offset_modbus1";
		case "modbus2" -> "tc_current_offset_modbus2";
		case null, default -> throw new IllegalArgumentException("Select an onboard serial port");
		};
		if (offsetRaw < -32767 || offsetRaw > 32767) {
			throw new IllegalArgumentException("TC current offset must be between -32767 and 32767");
		}
		this.writeOffsets(column + " = ?", offsetRaw);
		return this.offsetRaw(bridgeId);
	}

	@Override
	public synchronized void resetAllOffsets() throws SQLException {
		this.writeOffsets("tc_current_offset_modbus0 = 0, tc_current_offset_modbus1 = 0, "
				+ "tc_current_offset_modbus2 = 0", null);
	}

	private void writeOffsets(String assignments, Integer offsetRaw) throws SQLException {
		if (!this.database.usesR3Schema()) {
			throw new SQLException("TC current offset requires the BMS R3 database");
		}
		try (var connection = this.database.getConnection()) {
			connection.setAutoCommit(false);
			Offsets committed;
			try {
				try (var update = connection.prepareStatement(
						"UPDATE bms.site SET " + assignments + " WHERE id = 1 RETURNING " + OFFSET_COLUMNS)) {
					if (offsetRaw != null) {
						update.setInt(1, offsetRaw);
					}
					try (var rows = update.executeQuery()) {
						committed = readOffsets(rows);
					}
				}
				connection.commit();
			} catch (SQLException e) {
				try {
					connection.rollback();
				} catch (SQLException rollback) {
					e.addSuppressed(rollback);
				}
				throw e;
			}
			this.offsets = committed;
		}
	}

	private static Offsets readOffsets(ResultSet rows) throws SQLException {
		if (!rows.next()) {
			throw new SQLException("BMS R3 site settings row is missing");
		}
		return new Offsets(rows.getInt(1), rows.getInt(2), rows.getInt(3));
	}

	private record Offsets(int port1, int port2, int port3) { }
}
