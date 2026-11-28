package com.sharewithus.common;

import javafx.scene.Node;
import javafx.scene.Parent;

import java.util.function.Supplier;

/**
 * View-mounting contract provided by Member 5's MainWindowController so Members 1, 2, 3, and 4
 * can plug their JavaFX views and optional right-hand panels into the application shell.
 */
public interface ShellHost {

    void registerView(ShellSection section, Supplier<Parent> viewFactory);

    void navigateTo(ShellSection section);

    void setRightPanel(Node node);

    default void clearRightPanel() {
        setRightPanel(null);
    }
}
