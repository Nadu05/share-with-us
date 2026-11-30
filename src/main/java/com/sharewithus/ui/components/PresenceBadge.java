package com.sharewithus.ui.components;

import com.sharewithus.discovery.PresenceService;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;

/**
 * Reusable online/offline presence indicator (8px status dot + optional status label)
 * owned by Member 1 for DiscoveryView room cards, Online Peers list, and Member 2's Member List sidebar.
 */
public class PresenceBadge extends HBox {

    private final Region dot = new Region();
    private final Label statusLabel;
    private final boolean showText;

    private PresenceService boundPresenceService;
    private Runnable boundListener;

    public PresenceBadge(boolean online) {
        this(online, true);
    }

    public PresenceBadge(boolean online, boolean showText) {
        super(6);
        this.showText = showText;
        setAlignment(Pos.CENTER_LEFT);

        if (showText) {
            this.statusLabel = new Label();
            getChildren().addAll(dot, statusLabel);
        } else {
            this.statusLabel = null;
            getChildren().add(dot);
        }
        setOnline(online);

        sceneProperty().addListener((obs, oldScene, newScene) -> {
            if (newScene == null) {
                unbind();
            }
        });
    }

    public static PresenceBadge dotOnly(boolean online) {
        return new PresenceBadge(online, false);
    }

    /**
     * Convenience factory that creates a badge bound live to {@link PresenceService} for a specific peer.
     */
    public static PresenceBadge boundTo(PresenceService presenceService, String userId, boolean showText) {
        boolean initiallyOnline = presenceService != null && presenceService.isPeerOnline(userId);
        PresenceBadge badge = new PresenceBadge(initiallyOnline, showText);
        badge.bind(presenceService, userId);
        return badge;
    }

    /**
     * Binds this badge to live UDP 5002 presence updates for {@code userId}.
     * Automatically unregisters when detached from a JavaFX {@code Scene}.
     */
    public void bind(PresenceService presenceService, String userId) {
        unbind();
        if (presenceService == null || userId == null || userId.isBlank()) {
            return;
        }
        String targetUserId = userId.trim();
        this.boundPresenceService = presenceService;
        this.boundListener = () -> {
            boolean online = presenceService.isPeerOnline(targetUserId);
            if (Platform.isFxApplicationThread()) {
                setOnline(online);
            } else {
                Platform.runLater(() -> setOnline(online));
            }
        };
        presenceService.addPresenceListener(this.boundListener);
        setOnline(presenceService.isPeerOnline(targetUserId));
    }

    public void unbind() {
        if (boundPresenceService != null && boundListener != null) {
            boundPresenceService.removePresenceListener(boundListener);
        }
        boundPresenceService = null;
        boundListener = null;
    }

    public void setOnline(boolean online) {
        dot.getStyleClass().removeAll("status-dot-online", "status-dot-offline");
        dot.getStyleClass().add(online ? "status-dot-online" : "status-dot-offline");

        if (showText && statusLabel != null) {
            statusLabel.setText(online ? "Online" : "Offline");
            statusLabel.getStyleClass().removeAll("presence-label-online", "presence-label-offline");
            statusLabel.getStyleClass().add(online ? "presence-label-online" : "presence-label-offline");
        }
    }
}
