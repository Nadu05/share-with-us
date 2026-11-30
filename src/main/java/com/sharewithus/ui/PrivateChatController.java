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
import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.ResourceBundle;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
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
 * <b>Security truthfulness:</b> the Send button is disabled — no
 * TRANSFER_INIT / DATA_CHUNK frames are sent and no session-key exchange
 * exists yet. Local echoes are display-only and are NOT delivered or
 * encrypted. TLS status text must never imply verified peer identity: the
 * self-signed peer trust policy is an unresolved team-leader decision.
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
    private volatile int lookupGeneration;
    private volatile PrivateChatService service;
    private volatile PrivateChatService.StatusListener installedListener;
    private volatile boolean listenerRegistered = false;
    private volatile PresenceService presenceService;
    private volatile Runnable installedPresenceListener;
    private volatile String recipientUserId;
    private volatile boolean disposed;
    /** True while at least one TLS channel is open; guards badge downgrade on failed attempts. */
    volatile boolean tlsChannelOpen;

    @FXML
    private BorderPane privateChatRoot;

    public PrivateChatController(ObjectProvider<PrivateChatNetworkLifecycleListener> lifecycleProvider,
                                 ObjectProvider<SessionProvider> sessionProvider,
                                 ObjectProvider<PresenceService> presenceProvider,
                                 ObjectProvider<PeerLookupGateway> lookupProvider,
                                 ObjectProvider<PrivateChatRecipientSelection> recipientSelectionProvider,
                                 ObjectProvider<SavedItemService> savedItemServiceProvider) {
        this.lifecycleProvider = lifecycleProvider;
        this.sessionProvider = sessionProvider;
        this.presenceProvider = presenceProvider;
        this.lookupProvider = lookupProvider;
        this.recipientSelectionProvider = recipientSelectionProvider;
        this.savedItemServiceProvider = savedItemServiceProvider;
    }

    @FXML
    private Label peerNameLabel;

    @FXML
    private Label presenceLabel;

    @FXML
    private Label peerPresenceDot;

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
    private Button attachFileButton;

    @FXML
    private Label selectedFileLabel;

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
        if (peerEndpointLabel != null) {
            peerEndpointLabel.setText("Endpoint: unavailable");
        }
        // Enter sends; Shift+Enter inserts a newline.
        messageInput.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            if (event.getCode() == KeyCode.ENTER && !event.isShiftDown()) {
                event.consume();
                handleSend();
            }
        });

        // Sending is unavailable until the team defines the session-key
        // exchange and private message protocol. handleSend remains for
        // local echo only and is not reachable while the button is disabled.
        sendP2PButton.setDisable(true);
        sendP2PButton.setTooltip(new javafx.scene.control.Tooltip(
                "Sending is disabled: the session-key exchange and private "
                        + "message protocol are pending team-leader approval."));

        // Consume any pending recipient selection staged by the member-list
        // integration before this view was opened.
        PrivateChatRecipientSelection.Selection pending =
                recipientSelectionProvider.getIfAvailable() != null
                        ? recipientSelectionProvider.getIfAvailable().consume()
                        : null;
        if (pending != null && pending.userId() != null) {
            setRecipient(pending.userId(), pending.displayName());
        }

        // The listener is started by the authenticated application lifecycle.
        // Attach only after authentication; do not initialize TLS before login.
        attachToAuthenticatedService();
    }

    /**
     * Selects the private-chat recipient. Intended to be called by the
     * Member 5 navigation/member-selection integration once that contract
     * exists; safe to call with {@code null} to clear the selection.
     *
     * <p>Presence reflects Member 1 discovery heartbeats only — it does NOT
     * prove a TLS connection, a known endpoint, or verified identity.</p>
     */
    public void setRecipient(String userId, String displayName) {
        String selectedUserId = (userId == null || userId.isBlank()) ? null : userId.trim();
        boolean recipientChanged = !java.util.Objects.equals(recipientUserId, selectedUserId);
        recipientUserId = selectedUserId;
        lookupGeneration++; // invalidate any in-flight lookup for a previous recipient
        runOnFxThread(() -> {
            if (recipientChanged) {
                clearSelectedFile();
            }
            peerNameLabel.setText(displayName != null && !displayName.isBlank()
                    ? displayName : (recipientUserId != null ? recipientUserId : "Private Conversation"));
            if (connectionStatusLabel != null) {
                connectionStatusLabel.setText(recipientUserId == null
                        ? "Waiting for recipient" : "Recipient selected");
            }
            if (peerEndpointLabel != null) {
                peerEndpointLabel.setText("Endpoint: unavailable");
            }
            refreshPresence();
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
            if (peerPresenceDot != null) {
                peerPresenceDot.setStyle("-fx-text-fill: #94A3B8; -fx-font-size: 10px;");
            }
            if (peerEndpointLabel != null) {
                peerEndpointLabel.setText("Endpoint: unavailable");
            }
            return;
        }
        PresenceService ps = presenceProvider.getIfAvailable();
        if (ps == null) {
            detachPresenceListener();
            setPresenceUnavailable();
            if (peerPresenceDot != null) {
                peerPresenceDot.setStyle("-fx-text-fill: #94A3B8; -fx-font-size: 10px;");
            }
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
            if (peerPresenceDot != null) {
                peerPresenceDot.setStyle("-fx-text-fill: #94A3B8; -fx-font-size: 10px;");
            }
            return;
        }
        if (!peer.online()) {
            presenceLabel.setText("Presence: offline");
            presenceLabel.setStyle("-fx-text-fill: #F87171; -fx-font-size: 11px;");
            if (peerPresenceDot != null) {
                peerPresenceDot.setStyle("-fx-text-fill: #F87171; -fx-font-size: 10px;");
            }
            return;
        }

        presenceLabel.setText("Presence: online (discovery) — not a verified connection");
        presenceLabel.setStyle("-fx-text-fill: #34D399; -fx-font-size: 11px;");
        if (peerPresenceDot != null) {
            peerPresenceDot.setStyle("-fx-text-fill: #34D399; -fx-font-size: 10px;");
        }
        if (hasValidEndpoint(peer)) {
            String ip = peer.ip().trim();
            String endpoint = (ip.contains(":") ? "[" + ip + "]" : ip) + ":" + peer.tlsPort();
            if (peerEndpointLabel != null) {
                peerEndpointLabel.setText("Endpoint: " + endpoint);
            }
            // Prefill only from a usable, current online snapshot. Nothing auto-connects.
            if (hostField != null) {
                hostField.setText(ip);
            }
            if (portField != null) {
                portField.setText(String.valueOf(peer.tlsPort()));
            }
        }
    }

    private void clearDiscoveredEndpoint() {
        if (peerEndpointLabel != null) {
            peerEndpointLabel.setText("Endpoint: unavailable");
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
        // Endpoint discovery is useful for display only. TLS peer identity and
        // session-key exchange are not approved, so this view never opens a
        // connection or transmits a private payload.
        PeerLookupGateway gateway = lookupProvider.getIfAvailable();
        String recipient = recipientUserId;
        if (gateway != null && recipient != null) {
            lookupRecipientEndpoint(gateway, recipient);
            return;
        }
        showAlert("Private transfer unavailable",
                "Peer identity verification and session-key exchange must be approved "
                        + "before a direct connection can be used.");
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
            }
            setConnectionStatus("Endpoint resolved via TCP 5000: " + formattedEndpoint
                    + " — connection blocked pending peer identity and session-key contracts");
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
        // The Enter-key filter can invoke this even while the Send button is
        // disabled; never echo locally while sending is unavailable.
        if (sendP2PButton.isDisabled()) {
            return;
        }
        String text = messageInput.getText();
        if (text == null || text.isBlank()) {
            return;
        }
        // Local echo only: this does NOT transmit or encrypt the message.
        addMessageBubble(text.strip(), true);
        messageInput.clear();
        messageInput.requestFocus();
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
        }
        if (selectedFileStatusLabel != null) {
            selectedFileStatusLabel.setText(formatSize(size)
                    + " • Selected only • Sending is disabled pending protocol approval");
        }
        if (selectedFileCard != null) {
            selectedFileCard.setVisible(true);
            selectedFileCard.setManaged(true);
        }
        return null;
    }

    /**
     * Clears the selected-file UI state only — the user's file on disk is
     * never touched. Selection was display-only (no upload state exists yet).
     */
    @FXML
    private void handleRemoveSelectedFile() {
        clearSelectedFile();
    }

    private void clearSelectedFile() {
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
                    setConnectionStatus(
                            "TLS channel open with " + endpoint
                                    + " — peer identity NOT verified; this is not a private-chat session");
                });
            }

            @Override public void onConnectionClosed(SSLSocket socket) {
                runOnFxThread(() -> {
                    tlsChannelOpen = false;
                    setTlsBadgeDisconnected();
                    setConnectionStatus("Connection closed");
                });
            }

            @Override public void onTransferInit(SSLSocket socket,
                                                 PrivateChatService.TransferSummary summary) {
                String meta = "type=" + summary.type()
                        + ", declaredSize=" + summary.declaredSizeBytes() + " bytes";
                runOnFxThread(() -> setConnectionStatus(
                        "Inbound transfer metadata received (" + meta
                                + "); payload processing awaits verified identity and session key"));
            }

            @Override public void onDataChunk(SSLSocket socket, int sequenceNumber) {
                runOnFxThread(() -> appendStatusNote(
                        "Encrypted chunk observed but not decrypted (seq "
                                + sequenceNumber + ")"));
            }

            @Override public void onTransferAck(SSLSocket socket, PrivateFrame.AckStatus status) {
                runOnFxThread(() -> setConnectionStatus(
                        "Transfer ACK received: " + status));
            }

            @Override public void onTransferComplete(SSLSocket socket,
                                                   PrivateFrame.TransferType type,
                                                   long totalBytes) {
                runOnFxThread(() -> setConnectionStatus(
                        "Transport " + type + " concluded — " + totalBytes
                                + " encrypted payload bytes observed (not plaintext or identity proof)"));
            }

            @Override public void onPrivateFileReceived(
                    SSLSocket socket, PrivateChatService.ReceivedFileSummary summary) {
                saveReceivedPrivateFile(summary);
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

    private void saveReceivedPrivateFile(PrivateChatService.ReceivedFileSummary summary) {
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
            runOnFxThread(() -> setConnectionStatus(status));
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
        PrivateChatService svc = service;
        PrivateChatService.StatusListener listener = installedListener;
        if (svc != null && listener != null) {
            svc.removeStatusListener(listener);
        }
        installedListener = null;
        detachPresenceListener();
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
            securityBadgeLabel.setText("TLS Channel Open • Identity Unverified");
            applySecurityBadgeStyle("private-chat-status-connected");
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
    }

    private void setTlsBadgePending() {
        if (securityBadgeLabel != null) {
            securityBadgeLabel.setText("Security Pending • Identity Unverified");
            applySecurityBadgeStyle("private-chat-status-pending");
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

    /** Displays a message received from the remote peer (future backend hook). */
    public void addReceivedMessage(String text) {
        runOnFxThread(() -> addMessageBubble(text, false));
    }

    // ------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------

    private void addMessageBubble(String text, boolean isLocal) {
        String timestamp = LocalTime.now().format(TIME_FORMAT);

        Label bubble = new Label(text);
        bubble.setWrapText(true);
        bubble.setMaxWidth(480);
        if (isLocal) {
            bubble.setStyle("-fx-padding: 8 14; -fx-background-color: #3B82F6;"
                    + " -fx-text-fill: #F8FAFC; -fx-background-radius: 10;");
        } else {
            bubble.setStyle("-fx-padding: 8 14; -fx-background-color: #1E293B;"
                    + " -fx-text-fill: #F8FAFC; -fx-border-color: #334155;"
                    + " -fx-border-width: 1; -fx-border-radius: 10;");
        }

        Label meta = new Label((isLocal ? "You" : "Peer") + " · " + timestamp);
        meta.setStyle("-fx-font-size: 11px; -fx-text-fill: #64748B;");

        VBox bubbleBox = new VBox(2, bubble, meta);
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
