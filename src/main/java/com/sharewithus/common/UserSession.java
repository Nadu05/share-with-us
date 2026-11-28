package com.sharewithus.common;

/**
 * Immutable authenticated user session exposed by Member 5 to all modules.
 */
public record UserSession(
        String userId,
        String displayName,
        String usernameNormalized
) {
}
