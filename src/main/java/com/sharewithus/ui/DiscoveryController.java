package com.sharewithus.ui;

import com.sharewithus.common.ShellHost;
import com.sharewithus.common.ShellSection;
import com.sharewithus.config.AppProperties;
import com.sharewithus.discovery.DiscoveryRoomActionHandler;
import com.sharewithus.discovery.DiscoveryService;
import com.sharewithus.discovery.PresenceService;
import com.sharewithus.discovery.model.DiscoveredRoom;
import com.sharewithus.discovery.model.PeerStatus;
import com.sharewithus.transfer.PrivateChatInitiationContext;
import com.sharewithus.ui.components.PresenceBadge;
import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * Controller for Screen 02 (LAN Discovery – DiscoveryView.fxml), owned by Member 1.
 */
@Component
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
public class DiscoveryController {

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    private final PresenceService presenceService;
    private final DiscoveryService discoveryService;
    private final AppProperties appProperties;
    private final ObjectProvider<DiscoveryRoomActionHandler> actionHandlerProvider;
    private final ObjectProvider<PrivateChatRecipientSelection> recipientSelectionProvider;
    private final ObjectProvider<ShellHost> shellHostProvider;

    @FXML private VBox rootPane;
    @FXML private TextField searchField;
    @FXML private Button allRoomsFilterButton;
    @FXML private Button onlineOnlyFilterButton;
    @FXML private Label autoRefreshLabel;

    @FXML private Label roomsFoundCountLabel;
    @FXML private Label peopleOnlineCountLabel;
    @FXML private Label activeRoomsCountLabel;
    @FXML private Label actionFeedbackLabel;

    @FXML private Label networkPortLabel;
    @FXML private Label networkHeartbeatLabel;
    @FXML private Label networkTimeoutLabel;
    @FXML private VBox onlinePeersBox;
    @FXML private Label noPeersLabel;

    @FXML private FlowPane roomsGridPane;
    @FXML private VBox emptyStatePane;
    @FXML private Label emptyStateTitleLabel;
    @FXML private Label emptyStateSubtitleLabel;

    @FXML private Label networkStatusBadge;
    @FXML private Label lastScanLabel;

    private boolean onlineOnly = false;
    private final Runnable presenceListener = () -> Platform.runLater(this::refreshView);

    public DiscoveryController(
            PresenceService presenceService,
            DiscoveryService discoveryService,
            AppProperties appProperties,
            ObjectProvider<DiscoveryRoomActionHandler> actionHandlerProvider,
            ObjectProvider<PrivateChatRecipientSelection> recipientSelectionProvider,
            ObjectProvider<ShellHost> shellHostProvider) {
        this.presenceService = presenceService;
        this.discoveryService = discoveryService;
        this.appProperties = appProperties;
        this.actionHandlerProvider = actionHandlerProvider;
        this.recipientSelectionProvider = recipientSelectionProvider;
        this.shellHostProvider = shellHostProvider;
    }

    @FXML
    public void initialize() {
        populateNetworkDetails();

        searchField.textProperty().addListener((obs, oldVal, newVal) -> refreshView());

        presenceService.addPresenceListener(presenceListener);
        rootPane.sceneProperty().addListener((obs, oldScene, newScene) -> {
            if (newScene == null) {
                presenceService.removePresenceListener(presenceListener);
            }
        });

        refreshView();
    }

    @FXML
    private void onFilterAll() {
        onlineOnly = false;
        updateFilterStyles();
        refreshView();
    }

    @FXML
    private void onFilterOnlineOnly() {
        onlineOnly = true;
        updateFilterStyles();
        refreshView();
    }

    @FXML
    private void onCreateRoom() {
        DiscoveryRoomActionHandler handler = actionHandlerProvider.getIfAvailable();
        if (handler != null) {
            handler.onCreateRoom();
        } else {
            showFeedback("Create Room dialog will be enabled once Member 2's TCP 5000 module is connected.");
        }
    }

    @FXML
    private void onJoinWithCode() {
        DiscoveryRoomActionHandler handler = actionHandlerProvider.getIfAvailable();
        if (handler != null) {
            handler.onJoinByCode();
        } else {
            showFeedback("Join by Invite Code dialog will be enabled once Member 2's TCP 5000 module is connected.");
        }
    }

    private void onRequestJoin(DiscoveredRoom room) {
        DiscoveryRoomActionHandler handler = actionHandlerProvider.getIfAvailable();
        if (handler != null) {
            handler.onRequestJoin(room);
        } else {
            showFeedback("Join request target ready: " + room.roomName()
                    + " (" + room.hostIp() + ":" + room.controlPort()
                    + ") — waiting for Member 2's TCP 5000 handler.");
        }
    }

    /**
     * Pure filtering helper tested independently of the JavaFX toolkit.
     */
    public static List<DiscoveredRoom> filterRooms(
            List<DiscoveredRoom> allRooms,
            String searchQuery,
            boolean onlineOnlyFilter) {
        if (allRooms == null || allRooms.isEmpty()) {
            return List.of();
        }
        String normalizedQuery = searchQuery == null ? "" : searchQuery.trim().toLowerCase(Locale.ROOT);
        return allRooms.stream()
                .filter(room -> !onlineOnlyFilter || room.online())
                .filter(room -> matchesQuery(room, normalizedQuery))
                .toList();
    }

    private static boolean matchesQuery(DiscoveredRoom room, String normalizedQuery) {
        if (normalizedQuery.isEmpty()) {
            return true;
        }
        return containsIgnoreCase(room.roomName(), normalizedQuery)
                || containsIgnoreCase(room.hostUsername(), normalizedQuery)
                || containsIgnoreCase(room.hostIp(), normalizedQuery);
    }

    private static boolean containsIgnoreCase(String value, String normalizedQuery) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(normalizedQuery);
    }

    private void populateNetworkDetails() {
        int udpPort = appProperties.getPorts().getDiscovery();
        long intervalSec = Math.max(1L, appProperties.getDiscovery().getIntervalMs() / 1000L);
        long timeoutSec = Math.max(1L, appProperties.getDiscovery().getTimeoutMs() / 1000L);

        autoRefreshLabel.setText("Auto-refresh · " + intervalSec + "s");
        networkPortLabel.setText("Discovery · UDP " + udpPort);
        networkHeartbeatLabel.setText("Heartbeat · Every " + intervalSec + " seconds");
        networkTimeoutLabel.setText("Offline timeout · " + timeoutSec + " seconds");
    }

    private void updateFilterStyles() {
        allRoomsFilterButton.getStyleClass().removeAll("filter-pill", "filter-pill-active");
        onlineOnlyFilterButton.getStyleClass().removeAll("filter-pill", "filter-pill-active");
        allRoomsFilterButton.getStyleClass().add(onlineOnly ? "filter-pill" : "filter-pill-active");
        onlineOnlyFilterButton.getStyleClass().add(onlineOnly ? "filter-pill-active" : "filter-pill");
    }

    private void refreshView() {
        List<DiscoveredRoom> allRooms = presenceService.getDiscoveredRooms();
        List<DiscoveredRoom> filtered = filterRooms(allRooms, searchField.getText(), onlineOnly);

        allRoomsFilterButton.setText("All rooms · " + allRooms.size());
        roomsFoundCountLabel.setText(String.format("%02d", allRooms.size()));
        peopleOnlineCountLabel.setText(String.format("%02d", presenceService.getOnlinePeerCount()));
        activeRoomsCountLabel.setText(String.format("%02d", discoveryService.getHostedRoomCount()));

        roomsGridPane.getChildren().clear();
        if (filtered.isEmpty()) {
            boolean hasQuery = searchField.getText() != null && !searchField.getText().isBlank();
            emptyStateTitleLabel.setText(hasQuery || onlineOnly
                    ? "No matching rooms found"
                    : "Scanning Wi-Fi / LAN for rooms...");
            emptyStateSubtitleLabel.setText(hasQuery || onlineOnly
                    ? "Try clearing your search or switching back to All rooms."
                    : "Rooms broadcast every "
                    + Math.max(1L, appProperties.getDiscovery().getIntervalMs() / 1000L)
                    + " seconds on UDP " + appProperties.getPorts().getDiscovery() + ".");
            emptyStatePane.setVisible(true);
            emptyStatePane.setManaged(true);
            roomsGridPane.setVisible(false);
            roomsGridPane.setManaged(false);
        } else {
            emptyStatePane.setVisible(false);
            emptyStatePane.setManaged(false);
            roomsGridPane.setVisible(true);
            roomsGridPane.setManaged(true);
            for (DiscoveredRoom room : filtered) {
                roomsGridPane.getChildren().add(buildRoomCard(room));
            }
        }

        boolean active = discoveryService.isRunning();
        networkStatusBadge.setText(active ? "● NETWORK ACTIVE" : "● DISCOVERY IDLE");
        networkStatusBadge.getStyleClass().removeAll("pill-online", "pill-offline");
        networkStatusBadge.getStyleClass().add(active ? "pill-online" : "pill-offline");

        long lastScanMs = presenceService.getLastScanTimeMs();
        if (lastScanMs > 0L) {
            lastScanLabel.setText("Rooms refresh automatically · Last scan at "
                    + TIME_FMT.format(Instant.ofEpochMilli(lastScanMs)));
        } else {
            lastScanLabel.setText("Rooms refresh automatically · Listening for UDP beacons");
        }

        refreshOnlinePeers();
    }

    private void refreshOnlinePeers() {
        if (onlinePeersBox == null || noPeersLabel == null) {
            return;
        }
        List<PeerStatus> onlinePeers = presenceService.getOnlinePeers();
        onlinePeersBox.getChildren().clear();

        boolean empty = onlinePeers.isEmpty();
        noPeersLabel.setVisible(empty);
        noPeersLabel.setManaged(empty);

        for (PeerStatus peer : onlinePeers) {
            onlinePeersBox.getChildren().add(buildPeerRow(peer));
        }
    }

    private HBox buildPeerRow(PeerStatus peer) {
        HBox row = new HBox(8);
        row.setAlignment(Pos.CENTER_LEFT);
        row.getStyleClass().add("peer-row");

        PresenceBadge dot = PresenceBadge.dotOnly(peer.online());

        VBox info = new VBox(1);
        Label nameLabel = new Label(peer.username());
        nameLabel.setStyle("-fx-text-fill: #F8FAFC; -fx-font-size: 12px; -fx-font-weight: bold;");
        Label endpointLabel = new Label(peer.ip() + ":" + peer.tlsPort());
        endpointLabel.getStyleClass().addAll("text-meta", "mono-text");
        info.getChildren().addAll(nameLabel, endpointLabel);

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        Button dmButton = new Button("DM");
        dmButton.getStyleClass().add("peer-dm-btn");
        dmButton.setOnAction(event -> openDirectChat(peer));

        row.getChildren().addAll(dot, info, spacer, dmButton);
        return row;
    }

    private void openDirectChat(PeerStatus peer) {
        PrivateChatRecipientSelection selection = recipientSelectionProvider.getIfAvailable();
        ShellHost shellHost = shellHostProvider.getIfAvailable();
        if (selection != null && shellHost != null) {
            selection.set(peer.userId(), peer.username(), ShellSection.DISCOVERY,
                    PrivateChatInitiationContext.ROOMLESS_DIRECT_CHAT);
            shellHost.navigateTo(ShellSection.DIRECT_CHATS);
        } else {
            showFeedback("Direct chat target ready: " + peer.username() + " (" + peer.ip() + ":" + peer.tlsPort() + ")");
        }
    }

    private VBox buildRoomCard(DiscoveredRoom room) {
        VBox card = new VBox(10);
        card.getStyleClass().add("room-card");
        card.setPrefWidth(286);
        card.setMinWidth(260);

        // Header: presence dot + room name + ONLINE/OFFLINE pill
        HBox header = new HBox(8);
        header.setAlignment(Pos.CENTER_LEFT);
        PresenceBadge dotBadge = PresenceBadge.dotOnly(room.online());

        Label nameLabel = new Label(room.roomName());
        nameLabel.getStyleClass().add("heading-md");

        Region headerSpacer = new Region();
        HBox.setHgrow(headerSpacer, Priority.ALWAYS);

        Label statusPill = new Label(room.online() ? "ONLINE" : "OFFLINE");
        statusPill.getStyleClass().add(room.online() ? "pill-online-sm" : "pill-offline");

        header.getChildren().addAll(dotBadge, nameLabel, headerSpacer, statusPill);

        // Host metadata
        Label hostLabel = new Label("Hosted by " + room.hostUsername()
                + " · " + room.hostIp() + ":" + room.controlPort());
        hostLabel.getStyleClass().addAll("text-muted", "mono-text");

        // Member count + cap badge
        HBox metaRow = new HBox(8);
        metaRow.setAlignment(Pos.CENTER_LEFT);
        Label membersLabel = new Label(room.memberCount() + " / " + room.maxMembers() + " members");
        membersLabel.getStyleClass().add("text-meta");

        Region metaSpacer = new Region();
        HBox.setHgrow(metaSpacer, Priority.ALWAYS);

        Label tagLabel = new Label(room.isFull() ? "Room Full" : "LAN Room");
        tagLabel.getStyleClass().add(room.isFull() ? "room-tag-full" : "room-tag-public");
        metaRow.getChildren().addAll(membersLabel, metaSpacer, tagLabel);

        // Primary action button
        Button joinButton = new Button();
        joinButton.getStyleClass().add("btn-primary");
        joinButton.setMaxWidth(Double.MAX_VALUE);
        if (!room.online()) {
            joinButton.setText("Host Offline");
            joinButton.setDisable(true);
        } else if (room.isFull()) {
            joinButton.setText("Room Full (" + room.memberCount() + "/" + room.maxMembers() + ")");
            joinButton.setDisable(true);
        } else {
            joinButton.setText("Request to join");
            joinButton.setOnAction(event -> onRequestJoin(room));
        }

        card.getChildren().addAll(header, hostLabel, metaRow, joinButton);
        return card;
    }

    private void showFeedback(String message) {
        actionFeedbackLabel.setText(message);
        actionFeedbackLabel.setVisible(true);
        actionFeedbackLabel.setManaged(true);
    }
}
