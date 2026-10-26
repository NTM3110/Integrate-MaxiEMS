package io.openems.edge.bms.service.journal.model;

/** Limits for the dedicated maxiems-edge systemd journal namespace. */
public record BmsJournalLimits(int maximumUseMiB, int keepFreeMiB, int maximumFileSizeMiB,
		int maximumFiles, int retentionDays, int rateLimitIntervalSeconds, int rateLimitBurst) {
}
