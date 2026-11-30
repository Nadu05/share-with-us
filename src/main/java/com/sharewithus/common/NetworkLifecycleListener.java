package com.sharewithus.common;

import com.sharewithus.config.AppProperties;

/**
 * Lifecycle hook invoked after local authentication succeeds (with finalized ports) and on sign-out.
 * Members 1, 2, 4, and 5 implement this so network sockets bind only after port configuration.
 */
public interface NetworkLifecycleListener {

    void onAuthenticated(UserSession session, AppProperties properties);

    void onSignOut();
}
