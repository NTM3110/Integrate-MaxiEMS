package io.openems.edge.bms.service.maintenance.contracts;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import io.openems.common.OpenemsConstants;
import io.openems.common.exceptions.OpenemsException;

/** Exclusive, temporary diagnostic access to a configured BMS Modbus bridge. */
public interface BmsMaintenanceService {
	static Path exportDirectory() {
		return Path.of(OpenemsConstants.getOpenemsDataDir(), "bms", "measurement-exports");
	}

	record ExportFile(String filename, int stringIndex, String format, Instant createdAt, long bytes, boolean expired) {
	}

	record ExportRetention(boolean enabled, int days, Instant nextRunAt, List<ExportFile> files,
			long expiredCount, Instant lastRunAt, int deleted, int skipped, int failed) {
	}

	ExportRetention exportRetention() throws IOException;

	ExportRetention saveExportRetention(boolean enabled, int days) throws IOException;

	ExportRetention deleteExpiredExports() throws IOException;

	record HistoryRetention(boolean enabled, int days, Instant nextRunAt, long expiredCount,
			Instant lastRunAt, long deleted) {
	}

	HistoryRetention historyRetention() throws IOException, java.sql.SQLException;

	HistoryRetention saveHistoryRetention(boolean enabled, int days) throws IOException, java.sql.SQLException;

	HistoryRetention deleteExpiredHistory() throws IOException, java.sql.SQLException;


	record IdleReturnSettings(boolean enabled, int minutes) {
		public IdleReturnSettings {
			if (minutes < 1 || minutes > 1440) {
				throw new IllegalArgumentException("Idle time must be between 1 and 1440 minutes");
			}
		}
	}

	IdleReturnSettings idleReturnSettings() throws IOException;

	IdleReturnSettings saveIdleReturnSettings(IdleReturnSettings settings) throws IOException;

	public record IrScanLoop(int loop, List<Integer> activeIds, List<Integer> missingIds) {}

	public record TaskStatus(String type, String state, Integer stringIndex, String bridgeId, String serialPort,
			Integer startId, Integer endId, boolean running, Integer currentId, Integer nextId,
			List<Integer> activeIds, List<Integer> missingIds,
			List<Integer> activatedIds, List<Integer> notActivatedIds, Integer transformerRange,
			Integer calibrationSigned, Integer calibrationRaw, Integer firstCurrentSignedRaw, Integer latestCurrentRaw,
			Integer latestCurrentSignedRaw, Double latestCurrentAmps, Integer currentSampleIndex,
			Integer successfulCurrentSamples, Boolean currentChanged, String error, List<String> output,
			String moduleType, Integer oldId, Integer newId, String phase, String verification,
			Integer scanLoops, Integer currentLoop, List<Integer> intermittentIds, List<IrScanLoop> scanResults) {
		public Double transformerRangeAmps() {
			return this.transformerRange == null ? null : this.transformerRange / 10.0;
		}
	}

	/** Address operations change only the physical module; BMS polling configuration is untouched. */
	TaskStatus addressChange(int stringIndex, String moduleType, int oldId, int newId) throws OpenemsException;

	TaskStatus status();
	TaskStatus status(int session) throws OpenemsException;
	TaskStatus scanIr(int stringIndex, int startId, int endId, int loops) throws OpenemsException;
	TaskStatus activateIr(int stringIndex, int startId, int endId) throws OpenemsException;
	TaskStatus tcTask(int stringIndex, String action, Integer value) throws OpenemsException;
	TaskStatus scanIr(String bridgeId, int startId, int endId, int loops) throws OpenemsException;
	TaskStatus scanIr(String bridgeId, int startId, int endId, int loops, int moduleRestMs, int responseTimeoutMs) throws OpenemsException;
	TaskStatus activateIr(String bridgeId, int startId, int endId) throws OpenemsException;
	TaskStatus scanIr(int session, String bridgeId, int startId, int endId, int loops, int moduleRestMs,
			int responseTimeoutMs) throws OpenemsException;
	TaskStatus activateIr(int session, String bridgeId, int startId, int endId) throws OpenemsException;
	TaskStatus tcTask(String bridgeId, String action, Integer value) throws OpenemsException;
	int tcOffsetRaw(String bridgeId) throws OpenemsException;
	void resetAllTcOffsets() throws OpenemsException;
	TaskStatus addressChange(String bridgeId, String moduleType, int oldId, int newId) throws OpenemsException;

	TaskStatus stop() throws OpenemsException;
	TaskStatus stop(int session) throws OpenemsException;
	String wifi(String action, String ssid, String bssid, String password) throws OpenemsException;
	String gpio(String action, String settingsJson) throws OpenemsException;
}
