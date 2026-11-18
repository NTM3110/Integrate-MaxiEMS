package io.openems.edge.bms.service.reference.implement.persistence;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.UUID;

import io.openems.edge.bms.service.reference.model.ApprovedTestReference;

/** Selects the latest approval before resolving measurements, so a missing value never selects an older event. */
public final class R3ApprovedTestReferenceReader {

	private R3ApprovedTestReferenceReader() {
	}

	public static ApprovedTestReference read(Connection connection, UUID stringId) throws SQLException {
		try (var query = connection.prepareStatement("""
				WITH reference AS (
				    SELECT e.id,e.event_type,a.recorded_at AS approved_at
				    FROM bms.calibration_event e
				    JOIN LATERAL (
				        SELECT a.recorded_at FROM bms.calibration_action c
				        JOIN bms.audit_action a ON a.id=c.action_id
				        WHERE c.event_id=e.id AND c.effect_kind='BASELINE_APPROVAL' AND a.outcome='SUCCESS'
				        ORDER BY c.event_action_order DESC LIMIT 1
				    ) a ON true
				    WHERE e.string_id=? AND e.status='COMPLETED'
				        AND e.event_type IN ('INITIAL_BASELINE','SIX_MONTH_INSPECTION')
				    ORDER BY a.recorded_at DESC,e.id DESC LIMIT 1
				), final_samples AS (
				    SELECT DISTINCT ON (process.step_type)
				        process.step_type,u.id AS sample_id,u.measurement_id
				    FROM reference
				    JOIN bms.calibration_step stage ON stage.event_id=reference.id
				    JOIN bms.calibration_step process ON process.parent_stage_id=stage.id
				    JOIN bms.calibration_run run ON run.id=process.current_run_id AND run.step_id=process.id
				        AND run.parent_stage_run_id=stage.current_run_id AND run.state='COMPLETED'
				    JOIN bms.measurement_use u ON u.run_id=run.id AND u.purpose='CALIBRATION' AND u.quality='VALID'
				    JOIN bms.measurement m ON m.id=u.measurement_id
				    WHERE process.step_type IN ('VOC_BASELINE_CAPTURE','RECOVERY_FLOAT_STABILIZATION')
				        AND EXISTS (SELECT 1 FROM bms.measurement_reason reason
				                    WHERE reason.use_id=u.id AND reason.reason_code='FINAL_SNAPSHOT')
				    ORDER BY process.step_type,m.measured_at DESC,u.id DESC
				)
				SELECT r.id,r.event_type,r.approved_at,fs.sample_id,voc.battery_voltage_v,
				    floated.battery_voltage_v,abs(floated.domain_current_a),floated.average_cell_resistance_uohm,
				    floated.average_cell_temperature_c,floated.battery_soc_pct,floated.battery_soh_average_pct,
				    cell.cell_index,cell.resistance_uohm
				FROM reference r
				LEFT JOIN final_samples vs ON vs.step_type='VOC_BASELINE_CAPTURE'
				LEFT JOIN bms.measurement voc ON voc.id=vs.measurement_id
				LEFT JOIN final_samples fs ON fs.step_type='RECOVERY_FLOAT_STABILIZATION'
				LEFT JOIN bms.measurement floated ON floated.id=fs.measurement_id
				LEFT JOIN bms.measurement_cell cell ON cell.measurement_id=floated.id
				    AND cell.resistance_uohm>0 AND cell.quality_code IN ('VALID','FRESH')
				    AND cell.availability_warning IS NULL
				""")) {
			query.setObject(1, stringId);
			try (var rows = query.executeQuery()) {
				if (!rows.next()) {
					return null;
				}
				var identity = new ApprovedTestReference.Identity(rows.getLong(1), rows.getString(2),
						rows.getTimestamp(3).toInstant(), rows.getObject(4, Long.class));
				var vocV = rows.getBigDecimal(5);
				var floatVoltageV = rows.getBigDecimal(6);
				var floatCurrentA = rows.getBigDecimal(7);
				var averageResistance = rows.getBigDecimal(8);
				var temperature = rows.getBigDecimal(9);
				var soc = rows.getBigDecimal(10);
				var soh = rows.getBigDecimal(11);
				var resistances = new HashMap<Integer, Double>();
				do {
					var index = rows.getObject(12, Integer.class);
					if (index != null) {
						resistances.put(index, rows.getDouble(13));
					}
				} while (rows.next());
				return new ApprovedTestReference(identity, vocV, floatVoltageV, floatCurrentA, averageResistance,
						temperature, soc, soh, resistances);
			}
		}
	}
}
