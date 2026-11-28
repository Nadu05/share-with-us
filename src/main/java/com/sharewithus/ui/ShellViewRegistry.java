package com.sharewithus.ui;

import com.sharewithus.common.ShellHost;
import com.sharewithus.common.ShellSection;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Parent;
import org.springframework.stereotype.Service;

import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Singleton ShellHost registry allowing Members 1, 2, 3, and 4 to register views
 * at any time in the Spring/JavaFX lifecycle before or after MainWindow is displayed.
 */
@Service
public class ShellViewRegistry implements ShellHost {

    private final Map<ShellSection, Supplier<Parent>> viewFactories = new EnumMap<>(ShellSection.class);
    private volatile ShellSection activeSection = ShellSection.DISCOVERY;
    private volatile Node rightPanelNode;

    private volatile Consumer<ShellSection> navigationHandler;
    private volatile Consumer<Node> rightPanelHandler;
    private volatile BiConsumer<ShellSection, Supplier<Parent>> viewRegisteredHandler;

    @Override
    public synchronized void registerView(ShellSection section, Supplier<Parent> viewFactory) {
        if (section == null || viewFactory == null) {
            return;
        }
        viewFactories.put(section, viewFactory);
        BiConsumer<ShellSection, Supplier<Parent>> handler = this.viewRegisteredHandler;
        if (handler != null) {
            runOnFx(() -> handler.accept(section, viewFactory));
        }
    }

    @Override
    public void navigateTo(ShellSection section) {
        if (section == null) {
            return;
        }
        this.activeSection = section;
        Consumer<ShellSection> handler = this.navigationHandler;
        if (handler != null) {
            runOnFx(() -> handler.accept(section));
        }
    }

    @Override
    public void setRightPanel(Node node) {
        this.rightPanelNode = node;
        Consumer<Node> handler = this.rightPanelHandler;
        if (handler != null) {
            runOnFx(() -> handler.accept(node));
        }
    }

    public synchronized Optional<Supplier<Parent>> getViewFactory(ShellSection section) {
        return Optional.ofNullable(viewFactories.get(section));
    }

    public ShellSection getActiveSection() {
        return activeSection;
    }

    public Node getRightPanelNode() {
        return rightPanelNode;
    }

    public void attachMainWindowHandlers(
            Consumer<ShellSection> navigationHandler,
            Consumer<Node> rightPanelHandler,
            BiConsumer<ShellSection, Supplier<Parent>> viewRegisteredHandler) {
        this.navigationHandler = navigationHandler;
        this.rightPanelHandler = rightPanelHandler;
        this.viewRegisteredHandler = viewRegisteredHandler;
    }

    public void detachMainWindowHandlers() {
        this.navigationHandler = null;
        this.rightPanelHandler = null;
        this.viewRegisteredHandler = null;
    }

    private static void runOnFx(Runnable action) {
        if (Platform.isFxApplicationThread()) {
            action.run();
        } else {
            Platform.runLater(action);
        }
    }
}
