/*
 * Copyright The WildFly Authors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.wildfly.extension.localobservability;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Holds serialized telemetry in capture order with independent limits on age, entries, and payload bytes.
 */
final class RecentTelemetryStore {
    private final Deque<Entry> entries = new ArrayDeque<>();
    private final long retentionNanos;
    private final int maxEntries;
    private final long maxBytes;
    private final LongSupplier nanoTime;
    private long bytes;
    private long dropped;

    /**
     * Creates an empty store with limits chosen by the capture service.
     *
     * @param retention the maximum age since capture
     * @param maxEntries the maximum number of retained payloads
     * @param maxBytes the maximum total size of retained payloads
     * @param nanoTime a monotonic clock in nanoseconds for measuring elapsed time
     */
    RecentTelemetryStore(Duration retention, int maxEntries, long maxBytes, LongSupplier nanoTime) {
        this.retentionNanos = retention.toNanos();
        if (retentionNanos <= 0 || maxEntries <= 0 || maxBytes <= 0) {
            throw new IllegalArgumentException("Retention, entry limit and byte limit must be positive");
        }
        this.maxEntries = maxEntries;
        this.maxBytes = maxBytes;
        this.nanoTime = Objects.requireNonNull(nanoTime);
    }

    /**
     * Copies an incoming payload, evicting the oldest entries to make room when needed.
     *
     * @param payload the serialized telemetry to retain
     * @return whether the payload fit within the configured limit
     */
    synchronized boolean append(byte[] payload) {
        long now = nanoTime.getAsLong();
        expire(now);
        if (payload.length > maxBytes) {
            dropped++;
            return false;
        }
        while (entries.size() == maxEntries || payload.length > maxBytes - bytes) {
            bytes -= entries.removeFirst().payload().length;
            dropped++;
        }
        entries.addLast(new Entry(now, payload.clone()));
        bytes += payload.length;
        return true;
    }

    /**
     * Copies the retained telemetry so consumers cannot modify the stored payloads.
     *
     * @return a snapshot in oldest-first capture order
     */
    synchronized List<byte[]> snapshot() {
        expire(nanoTime.getAsLong());
        return entries.stream().map(entry -> entry.payload().clone()).toList();
    }

    /**
     * Reports data lost to capacity pressure, excluding ordinary expiry.
     *
     * @return the number of rejected or capacity-evicted payloads
     */
    synchronized long droppedEntries() {
        return dropped;
    }

    /**
     * Removes entries that are outside the configured retention window.
     *
     * @param now the current monotonic time
     */
    private void expire(long now) {
        Entry oldest = entries.peekFirst();
        while (oldest != null && now - oldest.capturedAt() >= retentionNanos) {
            bytes -= entries.removeFirst().payload().length;
            oldest = entries.peekFirst();
        }
    }

    /** Associates a privately owned payload with its monotonic capture time for eviction. */
    private record Entry(long capturedAt, byte[] payload) {
    }
}
