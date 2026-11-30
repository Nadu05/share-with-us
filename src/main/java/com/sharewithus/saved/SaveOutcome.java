package com.sharewithus.saved;

/**
 * Result of saving an item into the Saved Area, indicating whether an existing snapshot was reused.
 */
public record SaveOutcome(
        SavedItem item,
        boolean alreadySaved
) {
}
