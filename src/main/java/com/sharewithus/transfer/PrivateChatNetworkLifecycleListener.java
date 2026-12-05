package com.sharewithus.transfer;

import com.sharewithus.common.NetworkLifecycleListener;
import com.sharewithus.common.UserSession;
import com.sharewithus.config.AppProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Objects;

@Component
public final class PrivateChatNetworkLifecycleListener implements NetworkLifecycleListener {

    private final ObjectProvider<PrivateChatService> serviceProvider;
    private final PrivateChatEventCoordinator eventCoordinator;
    private volatile PrivateChatService service;

    public PrivateChatNetworkLifecycleListener(
            ObjectProvider<PrivateChatService> serviceProvider,
            PrivateChatEventCoordinator eventCoordinator) {
        this.serviceProvider = Objects.requireNonNull(serviceProvider);
        this.eventCoordinator = Objects.requireNonNull(eventCoordinator);
    }

    @Override
    public void onAuthenticated(UserSession session, AppProperties properties) {
        if (session == null || session.userId() == null || session.userId().isBlank()) {
            throw new IllegalArgumentException("An authenticated user session is required");
        }
        PrivateChatService current = serviceProvider.getObject();
        eventCoordinator.attach(current, session);
        try {
            current.startForAuthenticatedUser(session.userId());
            service = current;
        } catch (IOException e) {
            eventCoordinator.detach(current);
            throw new IllegalStateException("Could not start the private TLS listener", e);
        } catch (RuntimeException e) {
            eventCoordinator.detach(current);
            throw e;
        }
    }

    @Override
    public void onSignOut() {
        PrivateChatService current = service;
        service = null;
        if (current != null) {
            eventCoordinator.detach(current);
            current.stop();
        }
    }

    /** Returns the lifecycle-owned service only while the authenticated listener is running. */
    public PrivateChatService getRunningService() {
        PrivateChatService current = service;
        return current != null && current.isRunning() ? current : null;
    }
}
