package com.tomato.live.tracking.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.tracking")
public record TrackingProperties(
        long keepaliveIntervalSeconds,
        long snapshotTtlSeconds
)
{
    public long effectiveKeepaliveSeconds() {
        return keepaliveIntervalSeconds > 0 ? keepaliveIntervalSeconds : 20L;
    }

    public long effectiveSnapshotTtlSeconds() {
        return snapshotTtlSeconds > 0 ? snapshotTtlSeconds : 86400L;
    }
}
