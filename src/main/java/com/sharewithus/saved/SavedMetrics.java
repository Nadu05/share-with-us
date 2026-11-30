package com.sharewithus.saved;

/**
 * Aggregated counts and local disk usage for a user's Saved Area.
 */
public record SavedMetrics(
        long messageCount,
        long fileCount,
        long totalStorageBytes
) {
}
