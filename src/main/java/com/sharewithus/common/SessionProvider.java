package com.sharewithus.common;

import java.util.Optional;
import java.util.function.Consumer;

/**
 * Provides the currently authenticated local user session across all member services.
 */
public interface SessionProvider {

    Optional<UserSession> getCurrentUser();

    default boolean isAuthenticated() {
        return getCurrentUser().isPresent();
    }

    void addSessionListener(Consumer<Optional<UserSession>> listener);

    void removeSessionListener(Consumer<Optional<UserSession>> listener);
}
