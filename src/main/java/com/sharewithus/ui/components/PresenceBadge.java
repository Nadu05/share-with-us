package com.sharewithus.ui.components;

import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;

/**
 * Reusable online/offline presence indicator (8px status dot + optional status label)
 * owned by Member 1 for DiscoveryView room cards and Member 2's Member List sidebar.
 */
public class PresenceBadge extends HBox {

    private final Region dot = new Region();
    private final Label statusLabel;
    private final boolean showText;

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
    }

    public static PresenceBadge dotOnly(boolean online) {
        return new PresenceBadge(online, false);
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
