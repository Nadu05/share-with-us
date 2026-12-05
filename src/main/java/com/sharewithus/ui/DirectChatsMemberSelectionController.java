package com.sharewithus.ui;

import com.sharewithus.common.SessionProvider;
import com.sharewithus.common.ShellHost;
import com.sharewithus.common.ShellSection;
import com.sharewithus.transfer.PrivateChatInitiationContext;
import com.sharewithus.common.UserSession;
import com.sharewithus.discovery.PresenceService;
import com.sharewithus.discovery.DiscoveryService;
import com.sharewithus.discovery.model.PeerStatus;
import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.fxml.Initializable;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Circle;
import javafx.scene.shape.SVGPath;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.net.URL;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;

@Component
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
public class DirectChatsMemberSelectionController implements Initializable {

    private final ObjectProvider<PresenceService> presenceProvider;
    private final ObjectProvider<DiscoveryService> discoveryProvider;
    private final ObjectProvider<SessionProvider> sessionProvider;
    private final ObjectProvider<PrivateChatRecipientSelection> recipientSelectionProvider;
    private final ObjectProvider<ShellHost> shellHostProvider;

    private PresenceService presenceService;
    private Runnable presenceListener;
    private List<PeerStatus> onlinePeers = List.of();
    private boolean presenceUnavailable;
    private volatile boolean disposed;

    @FXML
    private BorderPane directChatsSelectionRoot;

    @FXML
    private TextField memberSearchField;

    @FXML
    private Label onlineCountLabel;

    @FXML
    private FlowPane memberCardsRow;

    @FXML
    private ScrollPane membersScrollPane;

    @FXML
    private VBox emptyStatePane;

    @FXML
    private Label emptyStateTitleLabel;

    @FXML
    private Label emptyStateSubtitleLabel;

    public DirectChatsMemberSelectionController(
            ObjectProvider<PresenceService> presenceProvider,
            ObjectProvider<DiscoveryService> discoveryProvider,
            ObjectProvider<SessionProvider> sessionProvider,
            ObjectProvider<PrivateChatRecipientSelection> recipientSelectionProvider,
            ObjectProvider<ShellHost> shellHostProvider) {
        this.presenceProvider = presenceProvider;
        this.discoveryProvider = discoveryProvider;
        this.sessionProvider = sessionProvider;
        this.recipientSelectionProvider = recipientSelectionProvider;
        this.shellHostProvider = shellHostProvider;
    }

    @Override
    public void initialize(URL location, ResourceBundle resources) {
        directChatsSelectionRoot.sceneProperty().addListener((observable, oldScene, newScene) -> {
            if (oldScene != null && newScene == null) {
                dispose();
            }
        });
        memberSearchField.textProperty().addListener((observable, oldText, newText) -> renderMembers());
        refreshMembers();
    }

    private void refreshMembers() {
        if (disposed) {
            return;
        }
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(this::refreshMembers);
            return;
        }

        PresenceService current = presenceProvider.getIfAvailable();
        if (current == null) {
            detachPresenceListener();
            onlinePeers = List.of();
            presenceUnavailable = true;
            renderMembers();
            return;
        }
        if (presenceService != current) {
            detachPresenceListener();
            presenceService = current;
            presenceListener = () -> Platform.runLater(this::refreshMembers);
            current.addPresenceListener(presenceListener);
        }

        String currentUserId = currentUserId();
        onlinePeers = current.getOnlinePeers().stream()
                .filter(peer -> peer.userId() != null && !peer.userId().isBlank())
                .filter(peer -> currentUserId == null || !currentUserId.equals(peer.userId()))
                .toList();
        presenceUnavailable = false;
        renderMembers();
    }

    private String currentUserId() {
        SessionProvider sessions = sessionProvider.getIfAvailable();
        UserSession current = sessions == null ? null : sessions.getCurrentUser().orElse(null);
        return current == null ? null : current.userId();
    }

    private void renderMembers() {
        if (disposed || !Platform.isFxApplicationThread()) {
            if (!disposed) {
                Platform.runLater(this::renderMembers);
            }
            return;
        }

        String query = memberSearchField.getText() == null
                ? "" : memberSearchField.getText().trim().toLowerCase(Locale.ROOT);
        List<PeerStatus> visiblePeers = onlinePeers.stream()
                .filter(peer -> displayName(peer).toLowerCase(Locale.ROOT).contains(query)
                        || peer.userId().toLowerCase(Locale.ROOT).contains(query))
                .toList();

        memberCardsRow.getChildren().clear();
        for (PeerStatus peer : visiblePeers) {
            memberCardsRow.getChildren().add(buildMemberCard(peer));
        }

        if (onlineCountLabel != null) {
            onlineCountLabel.setText(onlinePeers.size() + " online");
        }
        boolean hasVisiblePeers = !visiblePeers.isEmpty();
        membersScrollPane.setVisible(hasVisiblePeers);
        membersScrollPane.setManaged(hasVisiblePeers);
        emptyStatePane.setVisible(!hasVisiblePeers);
        emptyStatePane.setManaged(!hasVisiblePeers);

        if (presenceUnavailable) {
            emptyStateTitleLabel.setText("Presence is unavailable");
            emptyStateSubtitleLabel.setText("Online users cannot be listed until LAN presence is available.");
        } else if (onlinePeers.isEmpty()) {
            DiscoveryService discovery = discoveryProvider.getIfAvailable();
            if (discovery != null && !discovery.isRunning()) {
                emptyStateTitleLabel.setText("LAN discovery is not running");
                emptyStateSubtitleLabel.setText(
                        "No peer beacons can be received. Check the application log for a UDP port bind error, then sign in again.");
            } else {
                emptyStateTitleLabel.setText("No users are online right now");
                emptyStateSubtitleLabel.setText(discovery == null
                        ? "This list contains currently online users discovered on your LAN."
                        : "No peer beacons have arrived. Both PCs must use the same UDP discovery port (default 5002) and be on a LAN that allows device-to-device broadcast.");
            }
        } else {
            emptyStateTitleLabel.setText("No online users match your search");
            emptyStateSubtitleLabel.setText("Try another username or clear the search field.");
        }
    }

    private VBox buildMemberCard(PeerStatus peer) {
        String name = displayName(peer);

        Circle avatarBg = new Circle(25, Color.web("#312E81"));
        SVGPath userIcon = new SVGPath();
        userIcon.setContent("M12 12c2.21 0 4-1.79 4-4s-1.79-4-4-4-4 1.79-4 4 1.79 4 4 4zm0 2c-2.67 0-8 1.34-8 4v2h16v-2c0-2.66-5.33-4-8-4z");
        userIcon.setFill(Color.web("#C7D2FE"));
        Circle onlineDot = new Circle(5, Color.web("#22C55E"));
        onlineDot.setStroke(Color.web("#0F172A"));
        onlineDot.setStrokeWidth(1.5);
        StackPane avatar = new StackPane(avatarBg, userIcon, onlineDot);
        avatar.setMinSize(56, 56);
        avatar.setPrefSize(56, 56);
        avatar.setMaxSize(56, 56);
        StackPane.setAlignment(onlineDot, Pos.BOTTOM_RIGHT);

        Label username = new Label(name);
        username.getStyleClass().add("direct-chat-member-name");
        username.setWrapText(true);
        username.setMaxWidth(120);
        username.setAlignment(Pos.CENTER);

        Button directChatButton = new Button("Start Chat");
        directChatButton.setAccessibleText("Start a private chat with " + name);
        directChatButton.getStyleClass().add("direct-chat-action-button");
        directChatButton.setOnAction(event -> selectMember(peer));
        directChatButton.setMaxWidth(Double.MAX_VALUE);

        VBox content = new VBox(8, avatar, username, directChatButton);
        content.setAlignment(Pos.CENTER);
        content.setMinWidth(128);
        content.setPrefWidth(128);
        return content;
    }

    private void selectMember(PeerStatus peer) {
        PrivateChatRecipientSelection selection = recipientSelectionProvider.getIfAvailable();
        ShellHost shellHost = shellHostProvider.getIfAvailable();
        if (selection == null || shellHost == null) {
            membersScrollPane.setVisible(false);
            membersScrollPane.setManaged(false);
            emptyStatePane.setVisible(true);
            emptyStatePane.setManaged(true);
            emptyStateTitleLabel.setText("Private Chat navigation is unavailable");
            emptyStateSubtitleLabel.setText("The application could not open the selected conversation.");
            return;
        }
        selection.set(peer.userId(), displayName(peer), ShellSection.DIRECT_CHATS,
                PrivateChatInitiationContext.ROOMLESS_DIRECT_CHAT);
        shellHost.navigateTo(ShellSection.DIRECT_CHATS);
    }

    private static String displayName(PeerStatus peer) {
        return peer.username() == null || peer.username().isBlank()
                ? peer.userId() : peer.username();
    }

    private void detachPresenceListener() {
        if (presenceService != null && presenceListener != null) {
            presenceService.removePresenceListener(presenceListener);
        }
        presenceListener = null;
        presenceService = null;
    }

    public void dispose() {
        disposed = true;
        detachPresenceListener();
    }
}
