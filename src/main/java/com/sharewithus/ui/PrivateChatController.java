package com.sharewithus.ui;

import com.sharewithus.common.SessionProvider;
import com.sharewithus.common.UserSession;
import com.sharewithus.discovery.PresenceService;
import com.sharewithus.discovery.model.PeerStatus;
import com.sharewithus.saved.SaveOutcome;
import com.sharewithus.saved.SavedItemService;
import com.sharewithus.transfer.PrivateChatNetworkLifecycleListener;
import com.sharewithus.transfer.PeerEndpoint;
import com.sharewithus.transfer.PeerLookupGateway;
import com.sharewithus.transfer.PrivateChatService;
import com.sharewithus.transfer.PrivateFrame;
import com.sharewithus.transfer.PrivateFileTransfer;
import com.sharewithus.transfer.PrivateMessageHistory;
import com.sharewithus.transfer.PrivateMessageHistoryService;
import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.fxml.Initializable;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Window;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import javax.net.ssl.SSLSocket;
import java.io.File;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Map;
import java.util.ResourceBundle;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Controller for the Member 4 private chat view ({@code PrivateChatView.fxml}).
 *
 * Attaches the UI to the authenticated lifecycle-owned {@link PrivateChatService}
 * and hands off a file only after the service's verified-completion callback.
 * The controller never initializes or starts the TLS service itself.
 *
 * <b>Security truthfulness:</b> sending requires a current online recipient
 * and a verified certificate pin. On first contact, users must compare the
 * displayed fingerprint through a separate trusted channel before approving
 * it. Local history is plaintext at rest.
 *
 * <p>Prototype-scoped like the other FXML controllers: every load of
 * {@code PrivateChatView.fxml} (e.g. navigating away and back to Direct
 * Chats) gets a fresh controller, so no stale view state or duplicate
 * listener registrations can accumulate. The underlying
 * {@code PrivateChatService} remains a singleton and is created lazily by the
 * authenticated lifecycle's {@link ObjectProvider}.</p>
 */
@Component
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
public class PrivateChatController implements Initializable {

    /** Documented private-transfer limit: 25 MB (26,214,400 bytes). */
    private static final long MAX_FILE_SIZE_BYTES = PrivateFileTransfer.MAX_FILE_SIZE_BYTES;
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm");

    private final ObjectProvider<PrivateChatNetworkLifecycleListener> lifecycleProvider;
    private final ObjectProvider<SessionProvider> sessionProvider;
    private final ObjectProvider<PresenceService> presenceProvider;
    private final ObjectProvider<PeerLookupGateway> lookupProvider;
    private final ObjectProvider<PrivateChatRecipientSelection> recipientSelectionProvider;
    private final ObjectProvider<SavedItemService> savedItemServiceProvider;
    private final ObjectProvider<PrivateMessageHistoryService> messageHistoryProvider;
    private volatile int lookupGeneration;
    private volatile int historyGeneration;
    private volatile PrivateChatService service;
    private volatile PrivateChatService.StatusListener installedListener;
    private volatile boolean listenerRegistered = false;
    private volatile PresenceService presenceService;
    private volatile Runnable installedPresenceListener;
    private final Map<SSLSocket, String> verifiedPeerBySocket = new ConcurrentHashMap<>();
    private volatile String recipientUserId;
    private volatile boolean disposed;
    private volatile boolean transferInProgress;
    private volatile Path selectedFilePath;
    private Runnable backAction;
    /** True while at least one TLS channel is open; guards badge downgrade on failed attempts. */
    volatile boolean tlsChannelOpen;

    @FXML
    private BorderPane privateChatRoot;

    @FXML
    private Button backToMembersButton;

    public PrivateChatController(ObjectProvider<PrivateChatNetworkLifecycleListener> lifecycleProvider,
                                 ObjectProvider<SessionProvider> sessionProvider,
                                 ObjectProvider<PresenceService> presenceProvider,
                                 ObjectProvider<PeerLookupGateway> lookupProvider,
                                 ObjectProvider<PrivateChatRecipientSelection> recipientSelectionProvider,
                                 ObjectProvider<SavedItemService> savedItemServiceProvider,
                                 ObjectProvider<PrivateMessageHistoryService> messageHistoryProvider) {
        this.lifecycleProvider = lifecycleProvider;
        this.sessionProvider = sessionProvider;
        this.presenceProvider = presenceProvider;
        this.lookupProvider = lookupProvider;
        this.recipientSelectionProvider = recipientSelectionProvider;
        this.savedItemServiceProvider = savedItemServiceProvider;
        this.messageHistoryProvider = messageHistoryProvider;
    }

    @FXML
    private Label peerNameLabel;

    @FXML
    private Label peerAvatarLabel;

    @FXML
    private Label presenceLabel;

    @FXML
    private Label composerPresenceBadge;

    @FXML
    private Label peerPresenceDot;

    @FXML private javafx.scene.layout.VBox conversationPane;
    @FXML private javafx.scene.layout.VBox noRecipientPane;
    @FXML private javafx.scene.layout.VBox onlineUsersBox;
    @FXML private javafx.scene.layout.HBox composerBox;
    @FXML private HBox secureConnectionBanner;
    @FXML private Label secureConnectionIcon;
    @FXML private Label secureConnectionTitle;
    @FXML private Label secureConnectionDetail;

    @FXML
    private Label connectionStatusLabel;

    @FXML
    private Label tlsStatusLabel;

    @FXML
    private Label sha256StatusLabel;

    @FXML
    private Label peerEndpointLabel;

    @FXML
    private Label senderLabel;

    @FXML
    private Label securityBadgeLabel;

    @FXML
    private VBox selectedFileCard;

    @FXML
    private Label selectedFileStatusLabel;

    @FXML
    private Label emptyStateLabel;

    @FXML
    private ScrollPane messagesScrollPane;

    @FXML
    private VBox messagesContainer;

    @FXML
    private TextArea messageInput;

    @FXML
    private Button sendP2PButton;

    @FXML
    private Button verifyPeerButton;

    @FXML
    private Button sendFileButton;

    @FXML
    private Button attachFileButton;

    @FXML
    private Label selectedFileLabel;

    @FXML
    private javafx.scene.control.ProgressBar transferProgressBar;

    @FXML
    private Button startListenerButton;

    @FXML
    private Button stopListenerButton;

    @FXML
    private Label listenerStatusLabel;

    @FXML
    private TextField hostField;

    @FXML
    private TextField portField;

    @FXML
    private Button connectButton;

    @Override
    public void initialize(URL location, ResourceBundle resources) {
        if (privateChatRoot != null) {
            privateChatRoot.sceneProperty().addListener((observable, oldScene, newScene) -> {
                if (oldScene != null && newScene == null) {
                    dispose();
                }
            });
        }
        if (securityBadgeLabel != null) {
            securityBadgeLabel.setText("Security Pending • Identity Unverified");
            applySecurityBadgeStyle("private-chat-status-pending");
        }
        if (backToMembersButton != null) {
            backToMembersButton.setVisible(false);
            backToMembersButton.setManaged(false);
        }
        if (peerEndpointLabel != null) {
            peerEndpointLabel.setText("Endpoint: unavailable");
            peerEndpointLabel.setVisible(false);
            peerEndpointLabel.setManaged(false);
        }
        if (composerPresenceBadge != null) {
            composerPresenceBadge.setTooltip(new javafx.scene.control.Tooltip(
                    "Discovery presence does not verify the recipient or establish a TLS connection."));
            updateComposerPresenceBadge("PRESENCE UNAVAILABLE", "private-chat-presence-unavailable");
        }
        hideSecurityBanner();
        // Enter sends; Shift+Enter inserts a newline.
        messageInput.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            if (event.getCode() == KeyCode.ENTER && !event.isShiftDown()) {
                event.consume();
                handleSend();
            }
        });

        sendP2PButton.setDisable(true);
        sendP2PButton.setTooltip(new javafx.scene.control.Tooltip(
                "Send only after the recipient certificate has been pinned."));
        if (verifyPeerButton != null) {
            verifyPeerButton.setTooltip(new javafx.scene.control.Tooltip(
                    "Verify and pin the recipient certificate over TLS. This sends no message or file."));
            verifyPeerButton.setVisible(false);
            verifyPeerButton.setManaged(false);
        }
        if (sendFileButton != null) {
            sendFileButton.setDisable(true);
        }

        // Consume any pending recipient selection staged by the member-list
        // integration before this view was opened.
        PrivateChatRecipientSelection.Selection pending =
                recipientSelectionProvider.getIfAvailable() != null
                        ? recipientSelectionProvider.getIfAvailable().consume()
                        : null;
        if (pending != null && pending.userId() != null) {
            setRecipient(pending.userId(), pending.displayName());
        }
        populateOnlineUsers();

        // The listener is started by the authenticated application lifecycle.
        // Attach only after authentication; do not initialize TLS before login.
        attachToAuthenticatedService();
    }

    /** Lists online peers (Member 1 presence) in the no-recipient empty state; click selects. */
    private void populateOnlineUsers() {
        if (onlineUsersBox == null) {
            return;
        }
        onlineUsersBox.getChildren().clear();
        com.sharewithus.discovery.PresenceService ps = presenceProvider.getIfAvailable();
        if (ps == null) {
            return;
        }
        for (PeerStatus peer : ps.getOnlinePeers()) {
            if (peer == null || peer.userId() == null || peer.userId().isBlank()) {
                continue;
            }
            String name = peer.username() != null && !peer.username().isBlank()
                    ? peer.username() : peer.userId();
            Label row = new Label("●  " + name);
            row.setStyle("-fx-text-fill: #F8FAFC; -fx-font-size: 14px; -fx-cursor: hand;");
            row.setOnMouseClicked(e -> setRecipient(peer.userId(), name));
            onlineUsersBox.getChildren().add(row);
        }
    }

    /**
     * Selects the private-chat recipient. Intended to be called by the
     * Discovery navigation/member-selection integration; safe to call with
     * {@code null} to clear the selection.
     *
     * <p>Presence reflects Member 1 discovery heartbeats only — it does NOT
     * prove a TLS connection, a known endpoint, or verified identity.</p>
     */
    public void setRecipient(String userId, String displayName) {
        String selectedUserId = (userId == null || userId.isBlank()) ? null : userId.trim();
        boolean recipientChanged = !java.util.Objects.equals(recipientUserId, selectedUserId);
        recipientUserId = selectedUserId;
        lookupGeneration++; // invalidate any in-flight lookup for a previous recipient
        boolean hasRecipient = selectedUserId != null;
        runOnFxThread(() -> {
            if (conversationPane != null) {
                conversationPane.setVisible(hasRecipient);
                conversationPane.setManaged(hasRecipient);
            }
            if (noRecipientPane != null) {
                noRecipientPane.setVisible(!hasRecipient);
                noRecipientPane.setManaged(!hasRecipient);
            }
            // The composer stays visible in every state per design; its
            // controls are gated by canSendPrivateTransfer()/updateActionAvailability.
            if (recipientChanged) {
                clearSelectedFile();
                clearConversation();
                setTlsBadgePending();
                updateIdentityBadgeForSelectedRecipient();
            }
            peerNameLabel.setText(displayName != null && !displayName.isBlank()
                    ? displayName : (recipientUserId != null ? recipientUserId : "Private Conversation"));
            if (peerAvatarLabel != null) {
                peerAvatarLabel.setText(initials(displayName != null && !displayName.isBlank()
                        ? displayName : recipientUserId));
            }
            if (connectionStatusLabel != null) {
                connectionStatusLabel.setText(recipientUserId == null
                        ? "Waiting for recipient" : "Recipient selected");
            }
            if (peerEndpointLabel != null) {
                peerEndpointLabel.setText("Endpoint: unavailable");
            }
            refreshPresence();
            loadConversationHistory();
        });
    }

    private void refreshPresence() {
        if (disposed) {
            return;
        }
        if (!Platform.isFxApplicationThread()) {
            runOnFxThread(this::refreshPresence);
            return;
        }

        String userId = recipientUserId;
        clearDiscoveredEndpoint();
        if (userId == null) {
            presenceLabel.setText("Presence: none selected");
            presenceLabel.setStyle("-fx-text-fill: #94A3B8; -fx-font-size: 11px;");
            updateComposerPresenceBadge("NO RECIPIENT", "private-chat-presence-unavailable");
            updatePeerPresenceDot("#94A3B8");
            if (peerEndpointLabel != null) {
                peerEndpointLabel.setText("Endpoint: unavailable");
            }
            updateActionAvailability();
            return;
        }
        PresenceService ps = presenceProvider.getIfAvailable();
        if (ps == null) {
            detachPresenceListener();
            setPresenceUnavailable();
            updateActionAvailability();
            return;
        }
        if (presenceService != ps) {
            // (Re)bind once per service instance; listener identity is kept
            // so dispose() can remove exactly what we registered.
            if (installedPresenceListener != null && presenceService != null) {
                presenceService.removePresenceListener(installedPresenceListener);
            }
            presenceService = ps;
            installedPresenceListener = () -> runOnFxThread(this::refreshPresence);
            ps.addPresenceListener(installedPresenceListener);
        }
        PeerStatus peer = ps.getPeerStatus(userId).orElse(null);
        if (peer == null || !userId.equals(peer.userId())) {
            setPresenceUnavailable();
            updateActionAvailability();
            return;
        }
        if (!peer.online()) {
            presenceLabel.setText("Presence: offline");
            presenceLabel.setStyle("-fx-text-fill: #F87171; -fx-font-size: 11px;");
            updateComposerPresenceBadge("PEER OFFLINE", "private-chat-presence-offline");
            updatePeerPresenceDot("#F87171");
            updateActionAvailability();
            return;
        }

        presenceLabel.setText("Presence: online (discovery) — not a verified connection");
        presenceLabel.setStyle("-fx-text-fill: #34D399; -fx-font-size: 11px;");
        updateComposerPresenceBadge("PEER ONLINE", "private-chat-presence-online");
        updatePeerPresenceDot("#34D399");
        if (hasValidEndpoint(peer)) {
            String ip = peer.ip().trim();
            String endpoint = (ip.contains(":") ? "[" + ip + "]" : ip) + ":" + peer.tlsPort();
            if (peerEndpointLabel != null) {
                peerEndpointLabel.setText("Endpoint: " + endpoint);
                peerEndpointLabel.setVisible(true);
                peerEndpointLabel.setManaged(true);
            }
            // Prefill only from a usable, current online snapshot. Nothing auto-connects.
            if (hostField != null) {
                hostField.setText(ip);
            }
            if (portField != null) {
                portField.setText(String.valueOf(peer.tlsPort()));
            }
        }
        updateActionAvailability();
    }

    private PeerStatus selectedOnlinePeer() {
        String selectedUserId = recipientUserId;
        if (selectedUserId == null) {
            return null;
        }
        PresenceService presence = presenceProvider.getIfAvailable();
        PeerStatus peer = presence == null
                ? null : presence.getPeerStatus(selectedUserId).orElse(null);
        return peer != null && selectedUserId.equals(peer.userId())
                && peer.online() && hasValidEndpoint(peer) ? peer : null;
    }

    private UserSession currentUser() {
        SessionProvider sessions = sessionProvider.getIfAvailable();
        return sessions == null ? null : sessions.getCurrentUser().orElse(null);
    }

    private boolean canSendPrivateTransfer() {
        PrivateChatService currentService = service;
        UserSession user = currentUser();
        PeerStatus peer = selectedOnlinePeer();
        return currentService != null
                && currentService.isRunning()
                && user != null && user.userId() != null && !user.userId().isBlank()
                && peer != null
                && currentService.hasPinnedPeerIdentity(peer.userId())
                && !transferInProgress;
    }

    private void updateActionAvailability() {
        PeerStatus peer = selectedOnlinePeer();
        UserSession user = currentUser();
        PrivateChatService currentService = service;
        boolean serviceReady = currentService != null && currentService.isRunning()
                && user != null && user.userId() != null && !user.userId().isBlank();
        boolean peerReady = serviceReady && peer != null;
        boolean identityPinned = peerReady && currentService.hasPinnedPeerIdentity(peer.userId());

        if (sendP2PButton != null) {
            boolean showSend = !peerReady || identityPinned;
            sendP2PButton.setVisible(showSend);
            sendP2PButton.setManaged(showSend);
            sendP2PButton.setDisable(!identityPinned || transferInProgress);
        }
        if (verifyPeerButton != null) {
            boolean showVerify = peerReady && !identityPinned;
            verifyPeerButton.setVisible(showVerify);
            verifyPeerButton.setManaged(showVerify);
            verifyPeerButton.setDisable(!showVerify || transferInProgress);
        }
        if (sendFileButton != null) {
            sendFileButton.setDisable(!canSendPrivateTransfer() || selectedFilePath == null);
        }
    }

    private void clearConversation() {
        if (messagesContainer == null) {
            return;
        }
        messagesContainer.getChildren().removeIf(node -> node != emptyStateLabel);
        if (emptyStateLabel != null) {
            emptyStateLabel.setText("No messages yet.");
            emptyStateLabel.setVisible(true);
            emptyStateLabel.setManaged(true);
        }
    }

    private void loadConversationHistory() {
        PrivateMessageHistoryService history = messageHistoryProvider.getIfAvailable();
        UserSession user = currentUser();
        String peerId = recipientUserId;
        if (history == null || user == null || user.userId() == null
                || peerId == null || peerId.isBlank()) {
            return;
        }
        int generation = ++historyGeneration;
        CompletableFuture.supplyAsync(
                        () -> history.loadConversation(user.userId(), peerId))
                .whenComplete((records, error) -> runOnFxThread(() -> {
                    if (disposed || generation != historyGeneration
                            || !peerId.equals(recipientUserId)) {
                        return;
                    }
                    if (error != null) {
                        setConnectionStatus("Could not load private message history: "
                                + safeMessage(unwrapLookupError(error)));
                        return;
                    }
                    clearConversation();
                    for (PrivateMessageHistory record : records) {
                        boolean local = user.userId().equals(record.getSenderId());
                        String state = switch (record.getState()) {
                            case PENDING -> "Pending — delivery not confirmed";
                            case SENT -> record.isSenderIdentityVerified()
                                    ? "Peer acknowledged — certificate pinned"
                                    : "Peer acknowledged — identity not verified";
                            case FAILED -> "Failed: " + record.getFailureReason();
                            case RECEIVED -> record.isSenderIdentityVerified()
                                    ? "Received — certificate pinned"
                                    : "Received — sender identity not verified";
                        };
                        addMessageBubble(record.getContent(), local, state);
                    }
                }));
    }

    private void clearDiscoveredEndpoint() {
        if (peerEndpointLabel != null) {
            peerEndpointLabel.setText("Endpoint: unavailable");
            peerEndpointLabel.setVisible(false);
            peerEndpointLabel.setManaged(false);
        }
        if (hostField != null) {
            hostField.clear();
        }
        if (portField != null) {
            portField.clear();
        }
    }

    private void setPresenceUnavailable() {
        presenceLabel.setText("Presence: unavailable");
        presenceLabel.setStyle("-fx-text-fill: #94A3B8; -fx-font-size: 11px;");
        updateComposerPresenceBadge("PRESENCE UNAVAILABLE", "private-chat-presence-unavailable");
        updatePeerPresenceDot("#94A3B8");
    }

    private void updatePeerPresenceDot(String color) {
        if (peerPresenceDot != null) {
            peerPresenceDot.setStyle(
                    "-fx-text-fill: " + color + "; -fx-font-size: 10px;");
        }
    }

    private void updateComposerPresenceBadge(String text, String styleClass) {
        if (composerPresenceBadge == null) {
            return;
        }
        composerPresenceBadge.setText(text);
        composerPresenceBadge.getStyleClass().removeAll(
                "private-chat-presence-online",
                "private-chat-presence-offline",
                "private-chat-presence-unavailable");
        composerPresenceBadge.getStyleClass().add(styleClass);
    }

    private static String initials(String displayName) {
        if (displayName == null || displayName.isBlank()) {
            return "?";
        }
        String[] parts = displayName.trim().split("\\s+");
        if (parts.length == 1) {
            return parts[0].substring(0, 1).toUpperCase(java.util.Locale.ROOT);
        }
        return (parts[0].substring(0, 1) + parts[parts.length - 1].substring(0, 1))
                .toUpperCase(java.util.Locale.ROOT);
    }

    private static boolean hasValidEndpoint(PeerStatus peer) {
        return peer.tlsPort() > 0 && peer.tlsPort() <= 65535 && isValidIpAddress(peer.ip());
    }

    private static boolean hasValidEndpoint(PeerEndpoint endpoint) {
        return endpoint != null
                && endpoint.isPlausible()
                && isValidIpAddress(endpoint.host());
    }

    private static boolean sameIpAddress(String first, String second) {
        try {
            return Arrays.equals(InetAddress.getByName(first).getAddress(),
                    InetAddress.getByName(second).getAddress());
        } catch (UnknownHostException ex) {
            return false;
        }
    }

    private static boolean isValidIpAddress(String address) {
        if (address == null || address.isBlank() || !address.equals(address.trim())) {
            return false;
        }
        String ip = address;
        if (ip.indexOf(':') >= 0) {
            try {
                return InetAddress.getByName(ip) instanceof Inet6Address;
            } catch (UnknownHostException ex) {
                return false;
            }
        }

        String[] octets = ip.split("\\.", -1);
        if (octets.length != 4) {
            return false;
        }
        for (String octet : octets) {
            if (octet.isEmpty() || octet.length() > 3) {
                return false;
            }
            for (int i = 0; i < octet.length(); i++) {
                char digit = octet.charAt(i);
                if (digit < '0' || digit > '9') {
                    return false;
                }
            }
            try {
                if (Integer.parseInt(octet) > 255) {
                    return false;
                }
            } catch (NumberFormatException ex) {
                return false;
            }
        }
        return true;
    }

    private static String formatEndpoint(String host, int port) {
        return (host.contains(":") ? "[" + host + "]" : host) + ":" + port;
    }

    private void detachPresenceListener() {
        PresenceService ps = presenceService;
        Runnable listener = installedPresenceListener;
        if (ps != null && listener != null) {
            ps.removePresenceListener(listener);
        }
        installedPresenceListener = null;
        presenceService = null;
    }

    /** Test hook: re-evaluates presence; must be called on the FX thread. */
    void refreshPresenceForTest() {
        refreshPresence();
    }

    private static String displayName(UserSession user) {
        String name = user.displayName();
        return (name == null || name.isBlank()) ? user.userId() : name;
    }

    // ------------------------------------------------------------------
    // Listener lifecycle (Member 4 transport controls)
    // ------------------------------------------------------------------

    @FXML
    private void handleStartListener() {
        if (!hasAuthenticatedUser()) {
            showAlert("Authentication required",
                    "The private TLS listener starts only after authentication.");
            return;
        }
        PrivateChatNetworkLifecycleListener lifecycle = lifecycleProvider.getIfAvailable();
        PrivateChatService current = lifecycle == null ? null : lifecycle.getRunningService();
        if (current == null) {
            updateListenerStatus("Listener unavailable — authentication lifecycle did not start it");
            return;
        }
        service = current;
        updateListenerStatus("Listening on TCP " + current.getPort());
    }

    @FXML
    private void handleStopListener() {
        updateListenerStatus("Listener stops automatically on sign-out");
    }

    // ------------------------------------------------------------------
    // Direct TLS connection (endpoint resolved through Member 2 PEER_LOOKUP)
    // ------------------------------------------------------------------

    @FXML
    private void handleConnect() {
        // This action displays a validated endpoint; sends perform a fresh
        // lookup in PrivateChatService before opening their TLS connection.
        PeerLookupGateway gateway = lookupProvider.getIfAvailable();
        String recipient = recipientUserId;
        if (gateway != null && recipient != null) {
            lookupRecipientEndpoint(gateway, recipient);
            return;
        }
        showAlert("Private transfer unavailable",
                "The peer lookup service is unavailable, so the recipient endpoint cannot be resolved.");
    }

    @FXML
    private void handleVerifyPeer() {
        PeerStatus peer = selectedOnlinePeer();
        UserSession user = currentUser();
        PrivateChatService currentService = service;
        if (peer == null || user == null || currentService == null
                || !currentService.isRunning()) {
            setConnectionStatus("An online recipient and running private-chat service are required");
            updateActionAvailability();
            return;
        }
        if (currentService.hasPinnedPeerIdentity(peer.userId())) {
            setConnectionStatus("Recipient certificate is already pinned");
            updateActionAvailability();
            return;
        }

        String recipientId = peer.userId();
        transferInProgress = true;
        updateActionAvailability();
        setConnectionStatus("Verifying recipient certificate over TLS; no message will be sent");
        currentService.verifyPeerIdentity(recipientId).whenComplete((ignored, error) ->
                runOnFxThread(() -> {
                    transferInProgress = false;
                    if (disposed || !recipientId.equals(recipientUserId)) {
                        updateActionAvailability();
                        return;
                    }
                    if (error != null) {
                        setConnectionStatus("Peer identity verification failed: "
                                + safeMessage(unwrapLookupError(error)));
                        updateDisconnectedIdentityBadge(recipientId, currentService);
                    } else {
                        setIdentityPinnedDisconnectedBadge();
                        setConnectionStatus(
                                "Peer identity verified and pinned; no TLS channel is open");
                    }
                    updateActionAvailability();
                }));
    }

    /**
     * Resolves the selected recipient through {@link PeerLookupGateway} away
     * from the JavaFX thread and validates the returned address for display.
     * Stale responses are discarded when the selected recipient changes
     * mid-flight. Endpoint discovery does not open a TLS connection.
     */
    private void lookupRecipientEndpoint(PeerLookupGateway gateway, String recipient) {
        int generation = ++lookupGeneration;
        runOnFxThread(() -> {
            if (isCurrentLookup(generation, recipient)) {
                clearDiscoveredEndpoint();
                setConnectionStatus("Looking up " + recipient + " via TCP 5000…");
            }
        });

        Thread lookupThread = new Thread(() -> {
            try {
                CompletableFuture<PeerEndpoint> lookup = gateway.lookup(recipient);
                if (lookup == null) {
                    completePeerLookup(generation, recipient, null,
                            new IllegalStateException("Lookup service returned no result"));
                    return;
                }
                lookup.orTimeout(5, TimeUnit.SECONDS)
                        .whenComplete((endpoint, error) ->
                                completePeerLookup(generation, recipient, endpoint, error));
            } catch (RuntimeException e) {
                completePeerLookup(generation, recipient, null, e);
            }
        }, "PrivateChat-PeerLookup");
        lookupThread.setDaemon(true);
        lookupThread.start();
    }

    private void completePeerLookup(int generation,
                                    String recipient,
                                    PeerEndpoint endpoint,
                                    Throwable error) {
        Throwable cause = unwrapLookupError(error);
        runOnFxThread(() -> {
            if (!isCurrentLookup(generation, recipient)) {
                return;
            }
            if (cause != null) {
                clearDiscoveredEndpoint();
                setConnectionStatus(lookupFailureStatus(cause));
                return;
            }
            if (!hasValidEndpoint(endpoint)) {
                clearDiscoveredEndpoint();
                setConnectionStatus("Peer lookup returned an invalid endpoint");
                return;
            }

            PresenceService currentPresence = presenceProvider.getIfAvailable();
            PeerStatus status = currentPresence == null
                    ? null : currentPresence.getPeerStatus(recipient).orElse(null);
            if (status == null || !recipient.equals(status.userId())) {
                clearDiscoveredEndpoint();
                setConnectionStatus("Current peer presence unavailable; lookup endpoint was not used");
                return;
            }
            if (!status.online()) {
                clearDiscoveredEndpoint();
                setConnectionStatus("Recipient is offline");
                return;
            }
            if (!hasValidEndpoint(status)
                    || status.tlsPort() != endpoint.tlsPort()
                    || !sameIpAddress(status.ip(), endpoint.host())) {
                clearDiscoveredEndpoint();
                setConnectionStatus("Lookup endpoint does not match current peer presence");
                return;
            }

            String host = endpoint.host().trim();
            String formattedEndpoint = formatEndpoint(host, endpoint.tlsPort());
            if (peerEndpointLabel != null) {
                peerEndpointLabel.setText("Endpoint: " + formattedEndpoint);
                peerEndpointLabel.setVisible(true);
                peerEndpointLabel.setManaged(true);
            }
            setConnectionStatus("Endpoint resolved via TCP 5000: " + formattedEndpoint
                    + " — sends perform a fresh lookup before connecting");
        });
    }

    private boolean isCurrentLookup(int generation, String recipient) {
        return !disposed && generation == lookupGeneration && recipient.equals(recipientUserId);
    }

    private static Throwable unwrapLookupError(Throwable error) {
        Throwable cause = error;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    private static String lookupFailureStatus(Throwable error) {
        if (error instanceof TimeoutException) {
            return "Peer lookup timed out";
        }
        if (error instanceof IOException) {
            return "TCP 5000 control server unavailable";
        }
        return "Peer lookup failed: " + safeMessage(error);
    }

    // ------------------------------------------------------------------
    // User actions
    // ------------------------------------------------------------------

    @FXML
    private void handleSend() {
        PeerStatus peer = selectedOnlinePeer();
        UserSession user = currentUser();
        PrivateChatService currentService = service;
        if (!canSendPrivateTransfer() || peer == null || user == null || currentService == null) {
            setConnectionStatus("Choose an online recipient before sending");
            return;
        }
        String text = messageInput.getText();
        if (text == null || text.isBlank()) {
            return;
        }
        String content = text.strip();
        PrivateMessageHistoryService history = messageHistoryProvider.getIfAvailable();
        if (history == null) {
            setConnectionStatus("Private message history is unavailable; message was not sent");
            return;
        }
        Label stateLabel = addMessageBubble(content, true, "Saving locally…");
        messageInput.clear();
        transferInProgress = true;
        updateActionAvailability();
        setConnectionStatus("Resolving recipient via TCP 5000…");

        CompletableFuture.supplyAsync(() ->
                        history.recordPending(user.userId(), peer.userId(), content).getId())
                .whenComplete((historyId, persistError) -> {
                    if (persistError != null) {
                        runOnFxThread(() -> {
                            transferInProgress = false;
                            stateLabel.setText("Not sent — local history failed: "
                                    + safeMessage(unwrapLookupError(persistError)));
                            setConnectionStatus("Private message was not sent because history could not be saved");
                            updateActionAvailability();
                        });
                        return;
                    }
                    currentService.sendPrivateText(user.userId(), peer.userId(), content)
                            .whenComplete((result, sendError) ->
                                    finishTextSend(history, historyId, result, sendError, stateLabel));
                });
    }

    @FXML
    private void handleAttachFile() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle("Attach private file (max 25 MB)");
        Window owner = resolveOwnerWindow();
        File file = (owner != null) ? chooser.showOpenDialog(owner) : chooser.showOpenDialog(null);
        if (file == null) {
            return;
        }

        String error = selectFileForDisplay(file);
        if (error != null) {
            showAlert("File not selected", error);
        }
    }

    String selectFileForDisplay(File file) {
        String error;
        long size = -1;
        if (file == null) {
            error = "Choose a readable file.";
        } else {
            try {
                if (!java.nio.file.Files.isRegularFile(file.toPath())
                        || !java.nio.file.Files.isReadable(file.toPath())) {
                    error = "The selected item is not a readable file.";
                } else {
                    size = java.nio.file.Files.size(file.toPath());
                    if (size > MAX_FILE_SIZE_BYTES) {
                        error = "'" + file.getName() + "' is " + formatSize(size)
                                + ", which exceeds the 25 MiB private-file limit.";
                    } else {
                        error = null;
                    }
                }
            } catch (IOException | SecurityException ex) {
                error = "The selected file could not be read: " + safeMessage(ex);
            }
        }

        if (error != null) {
            clearSelectedFile();
            if (selectedFileStatusLabel != null) {
                selectedFileStatusLabel.setText(error);
            }
            if (selectedFileCard != null) {
                selectedFileCard.setVisible(true);
                selectedFileCard.setManaged(true);
            }
            return error;
        }

        if (selectedFileLabel != null) {
            selectedFileLabel.setText(file.getName());
            selectedFilePath = file.toPath();
        }
        if (selectedFileStatusLabel != null) {
            selectedFileStatusLabel.setText(formatSize(size)
                    + " • Selected only • Press Send File to transfer");
        }
        if (selectedFileCard != null) {
            selectedFileCard.setVisible(true);
            selectedFileCard.setManaged(true);
        }
        return null;
    }

    /**
     * Clears the selected-file UI state only — the user's file on disk is
     * never touched.
     */
    @FXML
    private void handleRemoveSelectedFile() {
        clearSelectedFile();
    }

    private void clearSelectedFile() {
        selectedFilePath = null;
        if (selectedFileLabel != null) {
            selectedFileLabel.setText("");
        }
        if (selectedFileStatusLabel != null) {
            selectedFileStatusLabel.setText("");
        }
        if (selectedFileCard != null) {
            selectedFileCard.setVisible(false);
            selectedFileCard.setManaged(false);
        }
        if (transferProgressBar != null) {
            transferProgressBar.setProgress(0);
            transferProgressBar.setVisible(false);
            transferProgressBar.setManaged(false);
        }
        updateActionAvailability();
    }

    @FXML
    private void handleSendFile() {
        PeerStatus peer = selectedOnlinePeer();
        UserSession user = currentUser();
        PrivateChatService currentService = service;
        Path file = selectedFilePath;
        if (!canSendPrivateTransfer() || peer == null || user == null
                || currentService == null || file == null) {
            setConnectionStatus("Choose a readable file and an online recipient");
            return;
        }

        transferInProgress = true;
        updateActionAvailability();
        if (transferProgressBar != null) {
            transferProgressBar.setProgress(0);
            transferProgressBar.setVisible(true);
            transferProgressBar.setManaged(true);
        }
        selectedFileStatusLabel.setText("Resolving recipient and verifying peer identity…");
        setConnectionStatus("Resolving recipient via TCP 5000…");
        currentService.sendPrivateFile(user.userId(), peer.userId(), file)
                .whenComplete((result, error) -> runOnFxThread(() -> {
                    transferInProgress = false;
                    if (error != null) {
                        selectedFileStatusLabel.setText("Failed: "
                                + safeMessage(unwrapLookupError(error)));
                        setConnectionStatus("Private file transfer failed: "
                                + safeMessage(unwrapLookupError(error)));
                    } else if (result.acknowledged()) {
                        selectedFileStatusLabel.setText(formatSize(result.transferredBytes())
                                + " • Peer acknowledged • certificate pinned");
                        if (transferProgressBar != null) {
                            transferProgressBar.setProgress(1);
                        }
                        setConnectionStatus("Peer acknowledged file transfer");
                    } else {
                        selectedFileStatusLabel.setText("Peer rejected transfer: " + result.message());
                        setConnectionStatus("Peer rejected private file transfer");
                    }
                    updateActionAvailability();
                }));
    }

    private void finishTextSend(
            PrivateMessageHistoryService history,
            String historyId,
            PrivateChatService.TransferResult result,
            Throwable sendError,
            Label stateLabel) {
        Throwable cause = unwrapLookupError(sendError);
        boolean delivered = cause == null && result != null && result.acknowledged();
        String failure = cause != null ? safeMessage(cause)
                : result == null ? "No acknowledgement received" : result.message();
        CompletableFuture.runAsync(() -> {
            if (delivered) {
                history.markSent(historyId);
            } else {
                history.markFailed(historyId, failure);
            }
        }).whenComplete((ignored, historyError) -> runOnFxThread(() -> {
            transferInProgress = false;
            if (delivered) {
                stateLabel.setText("Peer acknowledged — certificate pinned");
                setConnectionStatus("Private message acknowledged by verified peer certificate");
            } else {
                String detail = historyError != null
                        ? failure + "; history update failed"
                        : failure;
                stateLabel.setText("Failed: " + detail);
                setConnectionStatus("Private message failed: " + detail);
            }
            updateActionAvailability();
        }));
    }

    private void updateTransferProgress(PrivateChatService.TransferProgress progress) {
        String transferName = progress.fileName() == null ? "private text" : progress.fileName();
        String detail = transferName + ": " + formatSize(progress.transferredBytes())
                + " / " + formatSize(progress.totalBytes());
        if (progress.direction() == PrivateChatService.TransferDirection.OUTBOUND
                && progress.type() == PrivateFrame.TransferType.FILE) {
            if (selectedFileStatusLabel != null) {
                selectedFileStatusLabel.setText("Sending " + detail);
            }
            if (transferProgressBar != null) {
                double ratio = progress.totalBytes() == 0 ? 0
                        : (double) progress.transferredBytes() / progress.totalBytes();
                transferProgressBar.setProgress(Math.min(1, ratio));
                transferProgressBar.setVisible(true);
                transferProgressBar.setManaged(true);
            }
        } else if (progress.direction() == PrivateChatService.TransferDirection.INBOUND) {
            setConnectionStatus("Receiving " + detail + " — peer certificate pinned");
        }
    }

    private void persistAndDisplayReceivedText(String senderId, String text) {
        UserSession user = currentUser();
        if (senderId == null || senderId.isBlank() || text == null || text.isBlank()
                || user == null || user.userId() == null) {
            runOnFxThread(() -> setConnectionStatus("Received private text with invalid metadata"));
            return;
        }
        PrivateMessageHistoryService history = messageHistoryProvider.getIfAvailable();
        if (history == null) {
            runOnFxThread(() -> {
                if (senderId.equals(recipientUserId)) {
                    addMessageBubble(text, false, "Received — sender certificate pinned");
                }
                setConnectionStatus("Received message from sender " + senderId
                        + "; local history unavailable");
            });
            return;
        }
        CompletableFuture.runAsync(() -> history.recordReceived(senderId, user.userId(), text))
                .whenComplete((ignored, error) -> runOnFxThread(() -> {
                    if (!senderId.equals(recipientUserId)) {
                        setConnectionStatus("Received message from sender " + senderId);
                        return;
                    }
                    addMessageBubble(text, false, error == null
                            ? "Received — sender certificate pinned"
                            : "Received — history save failed");
                    setConnectionStatus(error == null
                            ? "Private text received — sender certificate pinned"
                            : "Private text received but history save failed: "
                                    + safeMessage(unwrapLookupError(error)));
                }));
    }

    // ------------------------------------------------------------------
    // Service listener — persistence stays off FX; UI updates are marshalled.
    // ------------------------------------------------------------------

    private void attachToAuthenticatedService() {
        if (!hasAuthenticatedUser()) {
            return;
        }
        PrivateChatNetworkLifecycleListener lifecycle = lifecycleProvider.getIfAvailable();
        PrivateChatService existing = lifecycle == null ? null : lifecycle.getRunningService();
        if (existing != null) {
            synchronized (this) {
                service = existing;
                if (!listenerRegistered) {
                    installServiceListener(existing);
                    listenerRegistered = true;
                }
            }
            updateIdentityBadgeForSelectedRecipient();
            updateActionAvailability();
        }
    }

    private boolean hasAuthenticatedUser() {
        SessionProvider sessions = sessionProvider.getIfAvailable();
        return sessions != null && sessions.getCurrentUser().isPresent();
    }

    private void installServiceListener(PrivateChatService svc) {
        PrivateChatService.StatusListener listener = new PrivateChatService.StatusListener() {
            @Override public void onConnectionOpened(SSLSocket socket) {
                String endpoint = socket.getInetAddress().getHostAddress() + ":" + socket.getPort();
                runOnFxThread(() -> {
                    tlsChannelOpen = true;
                    setTlsBadgeOpen();
                    setConnectionStatus("TLS connected to " + endpoint + " — verifying peer certificate");
                    updateActionAvailability();
                });
            }

            @Override public CompletableFuture<Boolean> requestPeerTrust(
                    String claimedUserId, String fingerprint, String previousFingerprint) {
                return requestPeerTrustApproval(claimedUserId, fingerprint, previousFingerprint);
            }

            @Override public void onPeerIdentityVerified(
                    SSLSocket socket, String userId, String fingerprint) {
                if (socket != null && userId != null && !userId.isBlank()) {
                    verifiedPeerBySocket.put(socket, userId);
                }
                runOnFxThread(() -> {
                    if (!disposed && userId != null && userId.equals(recipientUserId)) {
                        setTlsBadgeVerified();
                        setConnectionStatus("Peer certificate pinned for " + userId);
                    }
                });
            }

            @Override public void onConnectionClosed(SSLSocket socket) {
                runOnFxThread(() -> {
                    String verifiedPeerId = null;
                    if (socket != null) {
                        verifiedPeerId = verifiedPeerBySocket.remove(socket);
                    }
                    tlsChannelOpen = false;
                    if (verifiedPeerId != null
                            && verifiedPeerId.equals(recipientUserId)
                            && svc.hasPinnedPeerIdentity(verifiedPeerId)) {
                        setIdentityPinnedDisconnectedBadge();
                    } else {
                        setTlsBadgeDisconnected();
                    }
                    updateActionAvailability();
                });
            }

            @Override public void onTransferInit(SSLSocket socket,
                                                 PrivateChatService.TransferSummary summary) {
                String meta = "type=" + summary.type()
                        + ", declaredSize=" + summary.declaredSizeBytes() + " bytes";
                runOnFxThread(() -> setConnectionStatus(
                        "Incoming private transfer (" + meta + ") — peer certificate pinned"));
            }

            @Override public void onTransferAck(SSLSocket socket, PrivateFrame.AckStatus status) {
                runOnFxThread(() -> setConnectionStatus(
                        "Peer ACK received: " + status + " — certificate pinned"));
            }

            @Override public void onTransferComplete(SSLSocket socket,
                                                   PrivateFrame.TransferType type,
                                                   long totalBytes) {
                runOnFxThread(() -> setConnectionStatus(
                        "TLS transfer finished (" + type + ") with pinned peer certificate"));
            }

            @Override public void onTransferProgress(
                    SSLSocket socket, PrivateChatService.TransferProgress progress) {
                runOnFxThread(() -> updateTransferProgress(progress));
            }

            @Override public void onPrivateTextReceived(
                    SSLSocket socket, String senderId, String text) {
                persistAndDisplayReceivedText(senderId, text);
            }

            @Override public void onPrivateFileReceived(
                    SSLSocket socket, PrivateChatService.ReceivedFileSummary summary) {
                String senderId = socket == null ? null : verifiedPeerBySocket.get(socket);
                saveReceivedPrivateFile(summary, senderId);
            }

            @Override public void onProtocolError(SSLSocket socket, String reason) {
                runOnFxThread(() -> {
                    setConnectionStatus("Protocol error");
                    appendStatusNote("Protocol error: " + reason);
                });
            }
        };
        svc.setStatusListener(listener);
        installedListener = listener;
    }

    private CompletableFuture<Boolean> requestPeerTrustApproval(
            String claimedUserId, String fingerprint, String previousFingerprint) {
        CompletableFuture<Boolean> approval = new CompletableFuture<>();
        runOnFxThread(() -> {
            if (disposed || !hasAuthenticatedUser()) {
                approval.complete(false);
                return;
            }

            boolean replacing = previousFingerprint != null;
            String explanation = replacing
                    ? "The pinned certificate for this user has changed. Only replace it after "
                            + "confirming the new fingerprint with that person through a separate trusted channel."
                    : "This is first contact. Compare the fingerprint with this person through a "
                            + "separate trusted channel before trusting it. A Discovery username alone "
                            + "does not verify identity.";
            String details = explanation + "\n\nClaimed user ID: " + claimedUserId
                    + "\nPresented SHA-256 fingerprint:\n"
                    + com.sharewithus.transfer.PeerTrustStore.formatFingerprint(fingerprint);
            if (replacing) {
                details += "\nPreviously pinned fingerprint:\n"
                        + com.sharewithus.transfer.PeerTrustStore.formatFingerprint(previousFingerprint);
            }

            javafx.scene.control.Alert alert = new javafx.scene.control.Alert(
                    javafx.scene.control.Alert.AlertType.CONFIRMATION);
            alert.setTitle("Verify private-chat peer");
            alert.setHeaderText("Certificate pin approval required");
            alert.setContentText(details);
            javafx.scene.control.ButtonType trustButton = new javafx.scene.control.ButtonType(
                    replacing ? "Replace Pin" : "Trust Certificate",
                    javafx.scene.control.ButtonBar.ButtonData.OK_DONE);
            alert.getButtonTypes().setAll(trustButton, javafx.scene.control.ButtonType.CANCEL);
            Window owner = resolveOwnerWindow();
            if (owner != null) {
                alert.initOwner(owner);
            }
            try {
                approval.complete(alert.showAndWait()
                        .map(trustButton::equals)
                        .orElse(false));
            } catch (RuntimeException e) {
                approval.completeExceptionally(e);
            }
        });
        return approval;
    }

    private void saveReceivedPrivateFile(
            PrivateChatService.ReceivedFileSummary summary, String senderId) {
        if (summary == null
                || summary.publishedPath() == null
                || summary.publishedPath().getFileName() == null
                || summary.fileName() == null
                || summary.fileName().isBlank()
                || summary.sha256Hex() == null
                || summary.transferId() == null
                || summary.transferId().isBlank()) {
            runOnFxThread(() -> setConnectionStatus(
                    "Private file was received, but its Saved Area metadata was invalid"));
            return;
        }

        SavedItemService savedItemService = savedItemServiceProvider.getIfAvailable();
        if (savedItemService == null) {
            runOnFxThread(() -> setConnectionStatus(
                    "Private file was received, but the Saved Area service is unavailable"));
            return;
        }

        SessionProvider sessions = sessionProvider.getIfAvailable();
        UserSession currentUser = sessions != null ? sessions.getCurrentUser().orElse(null) : null;
        if (currentUser == null || currentUser.userId() == null || currentUser.userId().isBlank()) {
            runOnFxThread(() -> setConnectionStatus(
                    "Private file was received, but cannot be saved without an authenticated local user"));
            return;
        }

        String fileName = summary.fileName();
        try {
            SaveOutcome outcome = savedItemService.saveFile(
                    currentUser.userId(),
                    summary.transferId(),
                    summary.publishedPath(),
                    fileName,
                    null,
                    summary.sha256Hex(),
                    "Private Chat",
                    "Unverified peer",
                    Instant.now());
            String status = outcome.alreadySaved()
                    ? "Private file is already in the Saved Area: " + fileName
                    : "Private file saved to the Saved Area: " + fileName;
            runOnFxThread(() -> {
                setConnectionStatus(status);
                if (senderId != null && senderId.equals(recipientUserId)) {
                    addReceivedFileCard(summary);
                }
            });
        } catch (RuntimeException e) {
            runOnFxThread(() -> setConnectionStatus(
                    "Private file was received, but Saved Area persistence failed: " + safeMessage(e)));
        }
    }

    /**
     * Detaches this controller's service listener when the view is unloaded.
     * Identity-checked removal means a stale controller can never remove a
     * newer controller's listener, and the shared {@code PrivateChatService}
     * keeps running — listener removal does not stop sockets or the TLS
     * listener. Safe to call multiple times and from any thread.
     */
    public void dispose() {
        disposed = true;
        backAction = null;
        PrivateChatService svc = service;
        PrivateChatService.StatusListener listener = installedListener;
        if (svc != null && listener != null) {
            svc.removeStatusListener(listener);
        }
        installedListener = null;
        verifiedPeerBySocket.clear();
        detachPresenceListener();
    }

    public void setBackAction(Runnable action) {
        runOnFxThread(() -> {
            backAction = action;
            if (backToMembersButton != null) {
                boolean enabled = action != null;
                backToMembersButton.setVisible(enabled);
                backToMembersButton.setManaged(enabled);
            }
        });
    }

    @FXML
    private void handleBackToMembers() {
        Runnable action = backAction;
        if (action != null) {
            action.run();
        }
    }

    // ------------------------------------------------------------------
    // Status helpers (FX thread)
    // ------------------------------------------------------------------

    private void updateListenerStatus(String text) {
        runOnFxThread(() -> {
            if (listenerStatusLabel != null) {
                listenerStatusLabel.setText(text);
            }
            if (startListenerButton != null) {
                startListenerButton.setDisable(service != null && service.isRunning());
            }
            if (stopListenerButton != null) {
                stopListenerButton.setDisable(service == null || !service.isRunning());
            }
        });
    }

    private void appendStatusNote(String text) {
        if (connectionStatusLabel != null) {
            String current = connectionStatusLabel.getText();
            connectionStatusLabel.setText(current + " | " + text);
        }
    }

    private void setConnectionStatus(String status) {
        if (connectionStatusLabel != null) {
            connectionStatusLabel.setText(status);
        }
    }

    /**
     * Updates only the TLS security badge. Called exclusively from genuine
     * TLS lifecycle events — never inferred from arbitrary status text.
     * Wording never claims peer identity verification or encryption-at-rest:
     * session-key exchange is still pending team approval.
     */
    private void setTlsBadgeOpen() {
        if (securityBadgeLabel != null) {
            securityBadgeLabel.setText("TLS Channel Open • Verifying Peer");
            applySecurityBadgeStyle("private-chat-status-connected");
        }
        showSecurityBanner(
                "Direct TLS channel open — verifying recipient",
                "Traffic is encrypted in transit. Confirm the recipient certificate before trusting this identity.",
                "private-chat-security-banner-pending");
        if (secureConnectionIcon != null) {
            secureConnectionIcon.setText("!");
        }
    }

    private void setTlsBadgeVerified() {
        if (securityBadgeLabel != null) {
            securityBadgeLabel.setText("TLS + Peer Certificate Pinned");
            applySecurityBadgeStyle("private-chat-status-connected");
        }
        showSecurityBanner(
                "Verified direct TLS connection",
                "Private traffic is sent directly between peers; the room host is not part of this connection.",
                "private-chat-security-banner-verified");
        if (secureConnectionIcon != null) {
            secureConnectionIcon.setText("✓");
        }
    }

    /**
     * Handles a failed NEW connection attempt. The badge is only dropped to
     * Disconnected when no TLS channel is currently open — a failed attempt
     * must not falsely downgrade an existing open channel. Package-private
     * for focused tests.
     */
    void onConnectAttemptFailed() {
        if (!tlsChannelOpen) {
            setTlsBadgeDisconnected();
        }
        setConnectionStatus("Connection failed");
    }

    private void setTlsBadgeDisconnected() {
        if (securityBadgeLabel != null) {
            securityBadgeLabel.setText("Direct P2P • Disconnected");
            applySecurityBadgeStyle("private-chat-status-disconnected");
        }
        hideSecurityBanner();
    }

    private void setIdentityPinnedDisconnectedBadge() {
        tlsChannelOpen = false;
        if (securityBadgeLabel != null) {
            securityBadgeLabel.setText("Peer Identity Pinned • TLS Disconnected");
            applySecurityBadgeStyle("private-chat-status-identity-pinned");
        }
        hideSecurityBanner();
    }

    private void updateIdentityBadgeForSelectedRecipient() {
        PrivateChatService currentService = service;
        String selectedUserId = recipientUserId;
        if (currentService != null && selectedUserId != null
                && currentService.hasPinnedPeerIdentity(selectedUserId)) {
            setIdentityPinnedDisconnectedBadge();
        }
    }

    private void updateDisconnectedIdentityBadge(
            String userId, PrivateChatService currentService) {
        if (currentService.hasPinnedPeerIdentity(userId)) {
            setIdentityPinnedDisconnectedBadge();
        } else {
            setTlsBadgeDisconnected();
        }
    }

    private void setTlsBadgePending() {
        if (securityBadgeLabel != null) {
            securityBadgeLabel.setText("Security Pending • Identity Unverified");
            applySecurityBadgeStyle("private-chat-status-pending");
        }
        hideSecurityBanner();
    }

    private void showSecurityBanner(String title, String detail, String styleClass) {
        if (secureConnectionBanner == null) {
            return;
        }
        secureConnectionTitle.setText(title);
        secureConnectionDetail.setText(detail);
        secureConnectionBanner.getStyleClass().removeAll(
                "private-chat-security-banner-pending",
                "private-chat-security-banner-verified");
        secureConnectionBanner.getStyleClass().add(styleClass);
        secureConnectionBanner.setVisible(true);
        secureConnectionBanner.setManaged(true);
    }

    private void hideSecurityBanner() {
        if (secureConnectionBanner != null) {
            secureConnectionBanner.setVisible(false);
            secureConnectionBanner.setManaged(false);
        }
    }

    private void applySecurityBadgeStyle(String styleClass) {
        securityBadgeLabel.getStyleClass().removeAll(
                "private-chat-status-pending",
                "private-chat-status-connected",
                "private-chat-status-disconnected");
        securityBadgeLabel.getStyleClass().add(styleClass);
    }

    // ------------------------------------------------------------------
    // Public API for future backend integration (call from any thread)
    // ------------------------------------------------------------------

    public void setPeerName(String name) {
        runOnFxThread(() -> peerNameLabel.setText(name));
    }

    public void setConnectionStatusPublic(String status) {
        runOnFxThread(() -> setConnectionStatus(status));
    }

    /**
     * Public hook for explicit TLS lifecycle states only. Accepts strict
     * values — {@code "open"} → channel open, {@code "closed"}/
     * {@code "failed"}/{@code "disconnected"} → disconnected, anything else
     * → pending. Ambiguous strings containing "open" (e.g. "not open")
     * never produce an open badge.
     */
    public void setTlsStatus(String status) {
        runOnFxThread(() -> {
            String s = status == null ? "" : status.trim().toLowerCase(java.util.Locale.ROOT);
            if (s.equals("open")) {
                setTlsBadgeOpen();
            } else if (s.equals("closed") || s.equals("failed") || s.equals("disconnected")) {
                setTlsBadgeDisconnected();
            } else {
                setTlsBadgePending();
            }
        });
    }

    public void setSha256Status(String status) {
        runOnFxThread(() -> {
            if (selectedFileStatusLabel != null && status != null) {
                selectedFileStatusLabel.setText(selectedFileStatusLabel.getText()
                        + " • SHA-256 " + status);
            }
        });
    }

    /** Displays a message received from the active private transfer service. */
    public void addReceivedMessage(String text) {
        runOnFxThread(() -> addMessageBubble(text, false, "Received — peer certificate pinned"));
    }

    // ------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------

    private void addMessageBubble(String text, boolean isLocal) {
        addMessageBubble(text, isLocal, isLocal ? "Local message" : "Received");
    }

    private Label addMessageBubble(String text, boolean isLocal, String status) {
        String timestamp = LocalTime.now().format(TIME_FORMAT);

        Label bubble = new Label(text);
        bubble.setWrapText(true);
        // A wrapping Label reports pref width = maxWidth, so cap by text
        // length (~9px/char at this font size) to keep bubbles hugging short
        // messages while still wrapping long ones at 480px.
        bubble.setMaxWidth(Math.min(480, Math.max(90, text.length() * 9L)));
        if (isLocal) {
            bubble.setStyle("-fx-padding: 8 14; -fx-background-color: #3B82F6;"
                    + " -fx-text-fill: #F8FAFC; -fx-background-radius: 10;");
        } else {
            bubble.setStyle("-fx-padding: 8 14; -fx-background-color: #1E293B;"
                    + " -fx-text-fill: #F8FAFC; -fx-border-color: #334155;"
                    + " -fx-border-width: 1; -fx-border-radius: 10;");
        }

        Label meta = new Label((isLocal ? "You" : "Peer") + " · " + timestamp
                + " · " + status);
        meta.setStyle("-fx-font-size: 11px; -fx-text-fill: #64748B;");

        VBox bubbleBox = new VBox(2, bubble, meta);
        bubbleBox.setMaxWidth(480);
        bubbleBox.setAlignment(isLocal ? Pos.CENTER_RIGHT : Pos.CENTER_LEFT);
        if (isLocal) {
            meta.setAlignment(Pos.CENTER_RIGHT);
        }

        HBox row = new HBox(bubbleBox);
        row.setAlignment(isLocal ? Pos.CENTER_RIGHT : Pos.CENTER_LEFT);
        HBox.setHgrow(row, Priority.ALWAYS);

        if (emptyStateLabel != null && emptyStateLabel.isVisible()) {
            emptyStateLabel.setVisible(false);
            emptyStateLabel.setManaged(false);
        }
        messagesContainer.getChildren().add(row);
        scrollToBottom();
        return meta;
    }

    private void addReceivedFileCard(PrivateChatService.ReceivedFileSummary summary) {
        String fileNameText = summary.fileName();
        int extensionStart = fileNameText.lastIndexOf('.');
        String fileTypeText = extensionStart > 0
                ? fileNameText.substring(extensionStart + 1).toUpperCase(java.util.Locale.ROOT)
                : "FILE";
        Label fileType = new Label(fileTypeText);
        fileType.setStyle("-fx-background-color: #123B3A; -fx-text-fill: #6EE7B7;"
                + " -fx-background-radius: 6; -fx-padding: 6 8; -fx-font-size: 10px;"
                + " -fx-font-weight: bold;");

        Label fileName = new Label(fileNameText);
        fileName.setWrapText(true);
        fileName.setStyle("-fx-text-fill: #F8FAFC; -fx-font-size: 12px; -fx-font-weight: bold;");

        Label fileSize;
        try {
            fileSize = new Label(formatSize(java.nio.file.Files.size(summary.publishedPath()))
                    + " · Received securely");
        } catch (IOException e) {
            setConnectionStatus("Private file was received, but its size could not be read: "
                    + safeMessage(e));
            fileSize = new Label("Received securely");
        }
        fileSize.setStyle("-fx-text-fill: #94A3B8; -fx-font-size: 10px;");

        Label integrity = new Label("● SHA-256 OK");
        integrity.setStyle("-fx-text-fill: #4ADE80; -fx-font-size: 10px; -fx-font-weight: bold;");

        Label completion = new Label("Transfer complete · File integrity verified");
        completion.setStyle("-fx-text-fill: #4ADE80; -fx-font-size: 10px;");

        VBox details = new VBox(3, fileName, fileSize);
        HBox.setHgrow(details, Priority.ALWAYS);
        HBox heading = new HBox(10, fileType, details, integrity);
        heading.setAlignment(Pos.CENTER_LEFT);
        javafx.scene.control.ProgressBar progress = new javafx.scene.control.ProgressBar(1);
        progress.setMaxWidth(Double.MAX_VALUE);
        progress.setPrefHeight(4);
        progress.setStyle("-fx-accent: #22C55E;");
        VBox card = new VBox(7, heading, progress, completion);
        card.setMaxWidth(420);
        card.setStyle("-fx-background-color: #112A32; -fx-border-color: #166534;"
                + " -fx-border-width: 1; -fx-border-radius: 9; -fx-background-radius: 9;"
                + " -fx-padding: 10;");
        card.getStyleClass().add("private-chat-file-message");

        HBox row = new HBox(card);
        row.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(row, Priority.ALWAYS);
        if (emptyStateLabel != null && emptyStateLabel.isVisible()) {
            emptyStateLabel.setVisible(false);
            emptyStateLabel.setManaged(false);
        }
        messagesContainer.getChildren().add(row);
        scrollToBottom();
    }

    private void scrollToBottom() {
        if (messagesScrollPane != null) {
            messagesScrollPane.setVvalue(1.0);
        }
    }

    private Window resolveOwnerWindow() {
        Scene scene = messageInput.getScene();
        return (scene != null) ? scene.getWindow() : null;
    }

    private void showAlert(String title, String content) {
        Alert alert = new Alert(Alert.AlertType.WARNING);
        alert.setTitle(title);
        alert.setHeaderText(null);
        alert.setContentText(content);
        Window owner = resolveOwnerWindow();
        if (owner != null) {
            alert.initOwner(owner);
        }
        alert.showAndWait();
    }

    private static String safeMessage(Throwable e) {
        String msg = e.getMessage();
        return (msg == null || msg.isBlank()) ? e.getClass().getSimpleName() : msg;
    }

    private static String formatSize(long bytes) {
        if (bytes >= 1_048_576) {
            return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1_048_576.0);
        }
        if (bytes >= 1024) {
            return String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0);
        }
        return bytes + " B";
    }

    private static void runOnFxThread(Runnable action) {
        if (Platform.isFxApplicationThread()) {
            action.run();
        } else {
            Platform.runLater(action);
        }
    }
}
