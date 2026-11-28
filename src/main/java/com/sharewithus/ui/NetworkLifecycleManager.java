package com.sharewithus.ui;

import com.sharewithus.common.NetworkLifecycleListener;
import com.sharewithus.common.UserSession;
import com.sharewithus.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Coordinates post-authentication startup and sign-out shutdown across all member network listeners.
 */
@Service
public class NetworkLifecycleManager {

    private static final Logger log = LoggerFactory.getLogger(NetworkLifecycleManager.class);

    private final List<NetworkLifecycleListener> listeners;
    private final AppProperties appProperties;
    private volatile boolean started;

    public NetworkLifecycleManager(List<NetworkLifecycleListener> listeners, AppProperties appProperties) {
        this.listeners = listeners;
        this.appProperties = appProperties;
    }

    public synchronized void notifyAuthenticated(UserSession session) {
        if (started) {
            return;
        }
        for (NetworkLifecycleListener listener : listeners) {
            try {
                listener.onAuthenticated(session, appProperties);
            } catch (Exception ex) {
                log.error("Network listener {} failed during onAuthenticated",
                        listener.getClass().getSimpleName(), ex);
            }
        }
        started = true;
    }

    public synchronized void notifySignOut() {
        if (!started) {
            return;
        }
        for (NetworkLifecycleListener listener : listeners) {
            try {
                listener.onSignOut();
            } catch (Exception ex) {
                log.error("Network listener {} failed during onSignOut",
                        listener.getClass().getSimpleName(), ex);
            }
        }
        started = false;
    }
}
