package com.sharewithus.ui;

import com.sharewithus.common.SessionProvider;
import com.sharewithus.common.ShellHost;
import com.sharewithus.common.ShellSection;
import com.sharewithus.common.TokenRequester;
import com.sharewithus.common.UserSession;
import com.sharewithus.control.ChatService;
import com.sharewithus.control.ControlPayloads.JoinResponsePayload;
import com.sharewithus.control.GroupMessage;
import com.sharewithus.control.Room;
import com.sharewithus.control.RoomMember;
import com.sharewithus.control.RoomService;
import com.sharewithus.discovery.PresenceService;
import com.sharewithus.gateway.DownloadTokenService;
import com.sharewithus.saved.SavedItemService;
import com.sharewithus.transfer.FileRecord;
import com.sharewithus.transfer.GroupFileService;
import com.sharewithus.transfer.OwnershipService;
import com.sharewithus.transfer.RoomPauseService;
import com.sharewithus.ui.components.FileUploadBar;
import com.sharewithus.ui.components.GroupFileCard;
import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.fxml.FXMLLoader;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Controller for GroupChatView.fxml (Screen 3 – Group Chat & File Sharing, owned by Member 2).
 */
@Component
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
public class GroupChatController {

    private static final Logger log = LoggerFactory.getLogger(GroupChatController.class);
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    private final RoomService roomService;
    private final ChatService chatService;
    private final GroupFileService groupFileService;
    private final OwnershipService ownershipService;
    private final RoomPauseService roomPauseService;
    private final SavedItemService savedItemService;
    private final DownloadTokenService downloadTokenService;
    private final TokenRequester tokenRequester;
    private final PresenceService presenceService;
    private final SessionProvider sessionProvider;
    private final ShellHost shellHost;
    private final ApplicationContext applicationContext;

    @FXML private BorderPane rootPane;
    @FXML private HBox roomTabsContainer;
    @FXML private HBox roomHeaderBar;
    @FXML private Label roomTitleLabel;
    @FXML private Label roleBadgeLabel;
    @FXML private Label inviteCodeBadgeLabel;
    @FXML private Label roomSubtitleLabel;

    @FXML private Button copyInviteButton;
    @FXML private Button transferOwnershipButton;
    @FXML private Button leaveRoomButton;
    @FXML private Button deleteRoomButton;

    @FXML private HBox pausedWarningBanner;
    @FXML private Label feedbackBannerLabel;

    @FXML private ScrollPane feedScrollPane;
    @FXML private VBox feedContainer;
    @FXML private VBox noRoomEmptyState;

    @FXML private VBox composerContainer;
    @FXML private HBox fileUploadSlot;
    @FXML private TextField messageInputField;
    @FXML private Button sendMessageButton;

    private FileUploadBar fileUploadBar;
    private Node rightSidebarNode;

    private final ChatService.ChatListener chatListener = this::handleIncomingGroupMessage;

    private final RoomService.RoomEventListener roomListener = new RoomService.RoomEventListener() {
        @Override
        public void onRoomsChanged() {
            runOnFx(GroupChatController.this::refreshAll);
        }

        @Override
        public void onJoinResponseReceived(JoinResponsePayload response) {
            if (response != null) {
                runOnFx(() -> {
                    showFeedback(response.reason() != null ? response.reason() : "Join status: " + response.status());
                    refreshAll();
                });
            }
        }

        @Override
        public void onMemberListChanged(String roomId) {
            if (Objects.equals(roomId, roomService.getActiveRoomId())) {
                runOnFx(GroupChatController.this::refreshHeaderAndTabs);
            }
        }

        @Override
        public void onRoomRemovedOrLeft(String roomId, String reason) {
            runOnFx(() -> {
                showFeedback(reason);
                refreshAll();
            });
        }

        @Override
        public void onRoomFilesChanged(String roomId) {
            if (Objects.equals(roomId, roomService.getActiveRoomId())) {
                runOnFx(GroupChatController.this::refreshFeed);
            }
        }
    };

    private final RoomPauseService.RoomPauseListener pauseListener = this::handleRoomPauseChanged;

    private void handleIncomingGroupMessage(GroupMessage message) {
        if (message != null && Objects.equals(message.getRoomId(), roomService.getActiveRoomId())) {
            runOnFx(this::refreshFeed);
        }
    }

    private void handleRoomPauseChanged(String roomId, boolean isPaused) {
        if (Objects.equals(roomId, roomService.getActiveRoomId())) {
            runOnFx(this::updatePauseBannerAndComposerState);
        }
    }

    @Autowired
    public GroupChatController(
            RoomService roomService,
            ChatService chatService,
            @Autowired(required = false) GroupFileService groupFileService,
            @Autowired(required = false) OwnershipService ownershipService,
            @Autowired(required = false) RoomPauseService roomPauseService,
            @Autowired(required = false) SavedItemService savedItemService,
            @Autowired(required = false) DownloadTokenService downloadTokenService,
            @Autowired(required = false) TokenRequester tokenRequester,
            @Autowired(required = false) PresenceService presenceService,
            @Autowired(required = false) SessionProvider sessionProvider,
            @Autowired(required = false) ShellHost shellHost,
            ApplicationContext applicationContext
    ) {
        this.roomService = roomService;
        this.chatService = chatService;
        this.groupFileService = groupFileService;
        this.ownershipService = ownershipService;
        this.roomPauseService = roomPauseService;
        this.savedItemService = savedItemService;
        this.downloadTokenService = downloadTokenService;
        this.tokenRequester = tokenRequester;
        this.presenceService = presenceService;
        this.sessionProvider = sessionProvider;
        this.shellHost = shellHost;
        this.applicationContext = applicationContext;
    }

    @FXML
    public void initialize() {
        mountFileUploadBar();
        mountRightSidebar();

        chatService.addListener(chatListener);
        roomService.addListener(roomListener);
        if (roomPauseService != null) {
            roomPauseService.addListener(pauseListener);
        }

        if (rootPane != null) {
            rootPane.sceneProperty().addListener((obs, oldScene, newScene) -> {
                if (newScene == null) {
                    chatService.removeListener(chatListener);
                    roomService.removeListener(roomListener);
                    if (roomPauseService != null) {
                        roomPauseService.removeListener(pauseListener);
                    }
                    if (shellHost != null) {
                        shellHost.clearRightPanel();
                    }
                } else if (shellHost != null && rightSidebarNode != null) {
                    shellHost.setRightPanel(rightSidebarNode);
                }
            });
        }

        refreshAll();
    }

    private void mountFileUploadBar() {
        if (groupFileService != null && fileUploadSlot != null) {
            fileUploadBar = new FileUploadBar(groupFileService);
            fileUploadBar.setOnUploadSuccess(meta -> refreshFeed());
            fileUploadSlot.getChildren().setAll(fileUploadBar);
        }
    }

    private void mountRightSidebar() {
        if (shellHost == null) {
            return;
        }
        try {
            FXMLLoader loader = new FXMLLoader(Objects.requireNonNull(
                    getClass().getResource("/fxml/JoinRequestsPanel.fxml"),
                    "Missing /fxml/JoinRequestsPanel.fxml"));
            loader.setControllerFactory(applicationContext::getBean);
            rightSidebarNode = loader.load();
            shellHost.setRightPanel(rightSidebarNode);
        } catch (Exception ex) {
            log.warn("Could not mount JoinRequestsPanel into right sidebar: {}", ex.getMessage());
        }
    }

    public void refreshAll() {
        refreshHeaderAndTabs();
        refreshFeed();
        updatePauseBannerAndComposerState();
    }

    private void refreshHeaderAndTabs() {
        String userId = getCurrentUserId();
        List<Room> rooms = roomService.getAllActiveRoomsForUser(userId);
        String activeId = roomService.getActiveRoomId();

        if (roomTabsContainer != null) {
            roomTabsContainer.getChildren().clear();
            for (Room r : rooms) {
                boolean isCurrent = r.getId().equals(activeId);
                Button tabBtn = new Button(r.getName());
                tabBtn.getStyleClass().add(isCurrent ? "btn-primary" : "btn-secondary");
                tabBtn.setStyle("-fx-padding: 4px 12px; -fx-min-height: 28px; -fx-font-size: 12px;");
                tabBtn.setOnAction(e -> roomService.setActiveRoomId(r.getId()));
                roomTabsContainer.getChildren().add(tabBtn);
            }
        }

        Optional<Room> activeRoomOpt = activeId != null ? roomService.getRoom(activeId) : Optional.empty();
        boolean hasActiveRoom = activeRoomOpt.isPresent();

        setNodeVisible(noRoomEmptyState, !hasActiveRoom);
        setNodeVisible(feedScrollPane, hasActiveRoom);
        setNodeVisible(roomHeaderBar, hasActiveRoom);
        setNodeVisible(composerContainer, hasActiveRoom);

        if (!hasActiveRoom) {
            return;
        }

        Room room = activeRoomOpt.get();
        boolean isHost = roomService.isHostOfRoom(room.getId(), userId);

        if (roomTitleLabel != null) {
            roomTitleLabel.setText(room.getName());
        }
        if (roleBadgeLabel != null) {
            roleBadgeLabel.setText(isHost ? "HOST" : "MEMBER");
        }
        if (inviteCodeBadgeLabel != null) {
            inviteCodeBadgeLabel.setText("CODE: " + room.getInviteCode());
        }
        if (roomSubtitleLabel != null) {
            int memberCount = roomService.getMembersForRoom(room.getId()).size();
            roomSubtitleLabel.setText(String.format("Host: %s (%s:%d) • %d / %d members",
                    room.getHostUsername(), room.getHostIp(), room.getControlPort(),
                    memberCount, room.getMaxMembers()));
        }

        setNodeVisible(transferOwnershipButton, isHost);
        setNodeVisible(deleteRoomButton, isHost);
        setNodeVisible(leaveRoomButton, !isHost);

        if (fileUploadBar != null) {
            fileUploadBar.setRoomContext(room.getId(), userId, roomService);
        }
    }

    private void updatePauseBannerAndComposerState() {
        String activeId = roomService.getActiveRoomId();
        boolean paused = activeId != null && roomPauseService != null && roomPauseService.isRoomPaused(activeId);

        setNodeVisible(pausedWarningBanner, paused);
        if (messageInputField != null) {
            messageInputField.setDisable(paused);
        }
        if (sendMessageButton != null) {
            sendMessageButton.setDisable(paused);
        }
        if (fileUploadSlot != null) {
            fileUploadSlot.setDisable(paused);
        }
    }

    private void refreshFeed() {
        if (feedContainer == null) {
            return;
        }
        feedContainer.getChildren().clear();

        String activeId = roomService.getActiveRoomId();
        if (activeId == null) {
            return;
        }
        Optional<Room> roomOpt = roomService.getRoom(activeId);
        if (roomOpt.isEmpty()) {
            return;
        }
        Room room = roomOpt.get();
        String localUserId = getCurrentUserId();

        List<GroupMessage> messages = chatService.getMessagesForRoom(room.getId());
        List<FileRecord> files = roomService.getFilesForRoom(room.getId());

        record FeedEntry(Instant timestamp, Node node) {}
        List<FeedEntry> entries = new ArrayList<>();

        for (GroupMessage msg : messages) {
            entries.add(new FeedEntry(
                    msg.getSentAt() != null ? msg.getSentAt() : Instant.EPOCH,
                    buildMessageBubble(room, msg, localUserId)
            ));
        }

        for (FileRecord file : files) {
            GroupFileCard fileCard = new GroupFileCard(
                    file,
                    resolveSenderDisplayName(room.getId(), file.getSenderId()),
                    room.getHostIp(),
                    savedItemService,
                    sessionProvider,
                    downloadTokenService,
                    tokenRequester != null ? tokenRequester : roomService
            );
            if (groupFileService != null) {
                fileCard.bindToTransferService(groupFileService);
            }
            entries.add(new FeedEntry(
                    file.getUploadedAt() != null ? file.getUploadedAt() : Instant.EPOCH,
                    fileCard
            ));
        }

        entries.sort(Comparator.comparing(FeedEntry::timestamp));
        for (FeedEntry entry : entries) {
            feedContainer.getChildren().add(entry.node());
        }

        if (feedScrollPane != null) {
            Platform.runLater(() -> feedScrollPane.setVvalue(1.0));
        }
    }

    private VBox buildMessageBubble(Room room, GroupMessage msg, String localUserId) {
        boolean isOwn = localUserId != null && localUserId.equals(msg.getSenderId());

        VBox bubble = new VBox(4);
        bubble.getStyleClass().add("elevated-card");
        bubble.setPadding(new Insets(10, 14, 10, 14));
        bubble.setMaxWidth(560);
        if (isOwn) {
            bubble.setStyle("-fx-border-color: rgba(59, 130, 246, 0.55);");
        }

        HBox header = new HBox(8);
        header.setAlignment(Pos.CENTER_LEFT);

        String senderText = msg.getSenderUsername() + (isOwn ? " (You)" : "");
        Label senderLabel = new Label(senderText);
        senderLabel.setStyle("-fx-font-weight: bold; -fx-font-size: 12px; -fx-text-fill: #93C5FD;");

        String timeText = msg.getSentAt() != null ? TIME_FMT.format(msg.getSentAt()) : "";
        Label timeLabel = new Label(timeText);
        timeLabel.getStyleClass().add("text-meta");

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        header.getChildren().addAll(senderLabel, timeLabel, spacer);

        if (savedItemService != null) {
            Button saveBtn = new Button("Save");
            saveBtn.getStyleClass().add("btn-secondary");
            saveBtn.setStyle("-fx-padding: 2px 8px; -fx-min-height: 22px; -fx-font-size: 10px;");
            saveBtn.setOnAction(e -> {
                try {
                    savedItemService.saveMessage(
                            localUserId,
                            msg.getId(),
                            null,
                            msg.getContent(),
                            room.getName(),
                            msg.getSenderUsername(),
                            msg.getSentAt()
                    );
                    saveBtn.setText("✓ Saved");
                    saveBtn.setDisable(true);
                } catch (Exception ex) {
                    saveBtn.setText("Failed");
                }
            });
            header.getChildren().add(saveBtn);
        }

        Label contentLabel = new Label(msg.getContent());
        contentLabel.setWrapText(true);
        contentLabel.setStyle("-fx-font-size: 13px; -fx-text-fill: #F8FAFC;");

        bubble.getChildren().addAll(header, contentLabel);
        return bubble;
    }

    private String resolveSenderDisplayName(String roomId, String senderId) {
        if (senderId == null) {
            return "Unknown";
        }
        for (RoomMember rm : roomService.getMembersForRoom(roomId)) {
            if (senderId.equals(rm.getUserId())) {
                return rm.getUsername();
            }
        }
        return senderId;
    }

    @FXML
    public void onSendMessage() {
        String activeId = roomService.getActiveRoomId();
        if (activeId == null || messageInputField == null) {
            return;
        }
        String text = messageInputField.getText();
        if (text == null || text.isBlank()) {
            return;
        }

        Optional<UserSession> userOpt = sessionProvider != null ? sessionProvider.getCurrentUser() : Optional.empty();
        String userId = userOpt.map(UserSession::userId).orElse("local-user");
        String displayName = userOpt.map(UserSession::displayName).orElse("Local User");

        try {
            chatService.sendGroupMessage(activeId, userId, displayName, text);
            messageInputField.clear();
            refreshFeed();
        } catch (Exception ex) {
            showFeedback("Cannot send message: " + ex.getMessage());
        }
    }

    @FXML
    public void onCopyInviteCode() {
        String activeId = roomService.getActiveRoomId();
        if (activeId == null) {
            return;
        }
        roomService.getRoom(activeId).ifPresent(room -> {
            ClipboardContent content = new ClipboardContent();
            content.putString(room.getInviteCode());
            Clipboard.getSystemClipboard().setContent(content);
            showFeedback("Copied invite code " + room.getInviteCode() + " to clipboard.");
        });
    }

    @FXML
    public void onLeaveRoom() {
        String activeId = roomService.getActiveRoomId();
        if (activeId == null) {
            return;
        }
        try {
            roomService.leaveRoom(activeId, getCurrentUserId());
            refreshAll();
        } catch (Exception ex) {
            showFeedback(ex.getMessage());
        }
    }

    @FXML
    public void onDeleteRoom() {
        String activeId = roomService.getActiveRoomId();
        if (activeId == null) {
            return;
        }
        try {
            roomService.deleteRoom(activeId, getCurrentUserId());
            refreshAll();
        } catch (Exception ex) {
            showFeedback(ex.getMessage());
        }
    }

    @FXML
    public void onOpenCreateRoomDialog() {
        openModalDialog("/fxml/CreateRoomDialog.fxml", "Create New Room", (CreateRoomDialogController ctrl) ->
                ctrl.setOnRoomCreated(room -> {
                    showFeedback("Room '" + room.getName() + "' created! Invite code: " + room.getInviteCode());
                    refreshAll();
                }));
    }

    @FXML
    public void onOpenJoinByCodeDialog() {
        openModalDialog("/fxml/JoinByCodeDialog.fxml", "Join by Invite Code", (JoinByCodeDialogController ctrl) ->
                ctrl.setOnJoinCompleted(resp -> {
                    showFeedback(resp.reason());
                    refreshAll();
                }));
    }

    @FXML
    public void onOpenTransferOwnershipDialog() {
        String activeId = roomService.getActiveRoomId();
        if (activeId == null || ownershipService == null) {
            return;
        }
        Optional<Room> roomOpt = roomService.getRoom(activeId);
        if (roomOpt.isEmpty()) {
            return;
        }
        Room room = roomOpt.get();
        String hostId = getCurrentUserId();

        List<TransferOwnershipController.MemberItem> eligible = roomService.getMembersForRoom(room.getId()).stream()
                .filter(m -> !m.getUserId().equals(hostId))
                .map(m -> new TransferOwnershipController.MemberItem(
                        m.getUserId(),
                        m.getUsername(),
                        presenceService == null || presenceService.isPeerOnline(m.getUserId())
                ))
                .toList();

        openModalDialog("/fxml/TransferOwnershipDialog.fxml", "Transfer Room Ownership",
                (TransferOwnershipController ctrl) -> ctrl.configure(
                        room.getId(),
                        room.getName(),
                        hostId,
                        eligible,
                        ownershipService,
                        roomService,
                        () -> {
                            roomService.deleteRoom(room.getId(), hostId);
                            refreshAll();
                        }
                ));
    }

    private <T> void openModalDialog(String fxmlPath, String title, java.util.function.Consumer<T> customizer) {
        try {
            FXMLLoader loader = new FXMLLoader(Objects.requireNonNull(
                    getClass().getResource(fxmlPath),
                    "Missing FXML resource: " + fxmlPath));
            loader.setControllerFactory(clazz -> {
                try {
                    return applicationContext.getBean(clazz);
                } catch (Exception e) {
                    try {
                        return clazz.getDeclaredConstructor().newInstance();
                    } catch (Exception ex) {
                        throw new IllegalStateException(ex);
                    }
                }
            });
            Parent root = loader.load();
            T controller = loader.getController();
            if (customizer != null && controller != null) {
                customizer.accept(controller);
            }
            Stage dialog = new Stage();
            dialog.initModality(Modality.APPLICATION_MODAL);
            if (rootPane != null && rootPane.getScene() != null) {
                dialog.initOwner(rootPane.getScene().getWindow());
            }
            dialog.setTitle(title);
            dialog.setScene(new Scene(root));
            dialog.showAndWait();
        } catch (Exception ex) {
            log.error("Failed to open dialog {}: {}", fxmlPath, ex.getMessage(), ex);
            showFeedback("Failed to open dialog: " + ex.getMessage());
        }
    }

    private void showFeedback(String message) {
        if (feedbackBannerLabel != null && message != null && !message.isBlank()) {
            feedbackBannerLabel.setText(message);
            feedbackBannerLabel.setVisible(true);
            feedbackBannerLabel.setManaged(true);
        }
    }

    private String getCurrentUserId() {
        if (sessionProvider != null) {
            return sessionProvider.getCurrentUser().map(UserSession::userId).orElse("local-user");
        }
        return "local-user";
    }

    private static void setNodeVisible(Node node, boolean visible) {
        if (node != null) {
            node.setVisible(visible);
            node.setManaged(visible);
        }
    }

    private static void runOnFx(Runnable r) {
        if (Platform.isFxApplicationThread()) {
            r.run();
        } else {
            Platform.runLater(r);
        }
    }
}
