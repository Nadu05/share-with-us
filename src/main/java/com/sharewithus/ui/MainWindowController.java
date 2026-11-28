package com.sharewithus.ui;

import com.sharewithus.auth.AuthService;
import com.sharewithus.common.ShellSection;
import com.sharewithus.common.UserSession;
import com.sharewithus.config.AppProperties;
import javafx.fxml.FXML;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Controller for the primary JavaFX application shell (MainWindow.fxml).
 */
@Component
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
public class MainWindowController {

    private final AuthService authService;
    private final AppProperties appProperties;
    private final ShellViewRegistry shellViewRegistry;
    private final NetworkLifecycleManager networkLifecycleManager;
    private final SceneNavigator sceneNavigator;

    @FXML private Button discoveryNavButton;
    @FXML private Button activeRoomsNavButton;
    @FXML private Button directChatsNavButton;
    @FXML private Button savedAreaNavButton;

    @FXML private Label portsSummaryLabel;
    @FXML private Label sidebarAvatarLabel;
    @FXML private Label sidebarDisplayNameLabel;
    @FXML private Label sidebarUsernameLabel;

    @FXML private Label sectionTitleLabel;
    @FXML private Label sectionSubtitleLabel;
    @FXML private Label topAvatarLabel;
    @FXML private Label topDisplayNameLabel;

    @FXML private StackPane centerContentPane;
    @FXML private StackPane rightPanelContainer;

    private final Map<ShellSection, Button> navButtons = new EnumMap<>(ShellSection.class);

    public MainWindowController(
            AuthService authService,
            AppProperties appProperties,
            ShellViewRegistry shellViewRegistry,
            NetworkLifecycleManager networkLifecycleManager,
            SceneNavigator sceneNavigator) {
        this.authService = authService;
        this.appProperties = appProperties;
        this.shellViewRegistry = shellViewRegistry;
        this.networkLifecycleManager = networkLifecycleManager;
        this.sceneNavigator = sceneNavigator;
    }

    @FXML
    public void initialize() {
        navButtons.put(ShellSection.DISCOVERY, discoveryNavButton);
        navButtons.put(ShellSection.ACTIVE_ROOMS, activeRoomsNavButton);
        navButtons.put(ShellSection.DIRECT_CHATS, directChatsNavButton);
        navButtons.put(ShellSection.SAVED_AREA, savedAreaNavButton);

        populateUserAndPorts();

        shellViewRegistry.attachMainWindowHandlers(
                this::renderSection,
                this::applyRightPanel,
                this::onViewRegistered
        );

        renderSection(shellViewRegistry.getActiveSection());
        applyRightPanel(shellViewRegistry.getRightPanelNode());
    }

    @FXML
    private void onNavigateDiscovery() {
        shellViewRegistry.navigateTo(ShellSection.DISCOVERY);
    }

    @FXML
    private void onNavigateActiveRooms() {
        shellViewRegistry.navigateTo(ShellSection.ACTIVE_ROOMS);
    }

    @FXML
    private void onNavigateDirectChats() {
        shellViewRegistry.navigateTo(ShellSection.DIRECT_CHATS);
    }

    @FXML
    private void onNavigateSavedArea() {
        shellViewRegistry.navigateTo(ShellSection.SAVED_AREA);
    }

    @FXML
    private void onSignOut() {
        shellViewRegistry.detachMainWindowHandlers();
        networkLifecycleManager.notifySignOut();
        authService.signOut();
        sceneNavigator.showAuthView();
    }

    private void populateUserAndPorts() {
        AppProperties.Ports ports = appProperties.getPorts();
        portsSummaryLabel.setText(String.format(
                "TCP %d • TLS %d%nUDP %d • HTTP %d",
                ports.getControl(), ports.getTls(), ports.getDiscovery(), ports.getHttp()));

        Optional<UserSession> sessionOpt = authService.getCurrentUser();
        if (sessionOpt.isPresent()) {
            UserSession session = sessionOpt.get();
            String initials = computeInitials(session.displayName());
            sidebarAvatarLabel.setText(initials);
            topAvatarLabel.setText(initials);
            sidebarDisplayNameLabel.setText(session.displayName());
            topDisplayNameLabel.setText(session.displayName());
            sidebarUsernameLabel.setText("@" + session.usernameNormalized());
        }
    }

    private void onViewRegistered(ShellSection section, Supplier<Parent> factory) {
        if (section == shellViewRegistry.getActiveSection()) {
            renderSection(section);
        }
    }

    private void renderSection(ShellSection section) {
        sectionTitleLabel.setText(section.getTitle());
        sectionSubtitleLabel.setText(section.getSubtitle());

        for (Map.Entry<ShellSection, Button> entry : navButtons.entrySet()) {
            Button btn = entry.getValue();
            btn.getStyleClass().remove("nav-tab-active");
            if (entry.getKey() == section) {
                btn.getStyleClass().add("nav-tab-active");
            }
        }

        Parent content;
        try {
            content = shellViewRegistry.getViewFactory(section)
                    .map(Supplier::get)
                    .orElseGet(() -> buildPlaceholderView(section));
        } catch (RuntimeException ex) {
            content = buildErrorView(section, ex);
        }

        centerContentPane.getChildren().setAll(content);
    }

    private void applyRightPanel(Node node) {
        if (node == null) {
            rightPanelContainer.getChildren().clear();
            rightPanelContainer.setVisible(false);
            rightPanelContainer.setManaged(false);
        } else {
            rightPanelContainer.getChildren().setAll(node);
            rightPanelContainer.setVisible(true);
            rightPanelContainer.setManaged(true);
        }
    }

    private Parent buildErrorView(ShellSection section, RuntimeException cause) {
        VBox card = new VBox(10);
        card.setAlignment(Pos.CENTER);
        card.setMaxWidth(460);
        card.setMaxHeight(220);
        card.getStyleClass().add("surface-panel");
        card.setStyle("-fx-padding: 28;");

        Label badge = new Label("VIEW LOAD ERROR");
        badge.getStyleClass().addAll("pill-badge", "error-label");

        Label title = new Label(section.getTitle());
        title.getStyleClass().add("heading-lg");

        Label detail = new Label("Failed to load this view: "
                + (cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName()));
        detail.getStyleClass().add("text-muted");
        detail.setWrapText(true);
        detail.setAlignment(Pos.CENTER);

        card.getChildren().addAll(badge, title, detail);
        return card;
    }

    private Parent buildPlaceholderView(ShellSection section) {
        VBox card = new VBox(10);
        card.setAlignment(Pos.CENTER);
        card.setMaxWidth(460);
        card.setMaxHeight(220);
        card.getStyleClass().add("surface-panel");
        card.setStyle("-fx-padding: 28;");

        Label badge = new Label("MODULE SLOT");
        badge.getStyleClass().add("pill-badge");

        Label title = new Label(section.getTitle());
        title.getStyleClass().add("heading-lg");

        String ownerHint = switch (section) {
            case DISCOVERY -> "Member 1 mounts DiscoveryView.fxml here via ShellHost.registerView(DISCOVERY, ...).";
            case ACTIVE_ROOMS -> "Members 2 & 3 mount GroupChatView.fxml here via ShellHost.registerView(ACTIVE_ROOMS, ...).";
            case DIRECT_CHATS -> "Member 4 mounts PrivateChatView.fxml here via ShellHost.registerView(DIRECT_CHATS, ...).";
            case SAVED_AREA -> "SavedAreaView failed to register. Check the application log.";
        };

        Label detail = new Label(ownerHint);
        detail.getStyleClass().add("text-muted");
        detail.setWrapText(true);
        detail.setAlignment(Pos.CENTER);

        card.getChildren().addAll(badge, title, detail);
        return card;
    }

    private static String computeInitials(String displayName) {
        if (displayName == null || displayName.isBlank()) {
            return "U";
        }
        String[] parts = displayName.trim().split("\\s+");
        if (parts.length == 1) {
            return parts[0].substring(0, 1).toUpperCase(Locale.ROOT);
        }
        return (parts[0].substring(0, 1) + parts[1].substring(0, 1)).toUpperCase(Locale.ROOT);
    }
}
