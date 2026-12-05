package com.sharewithus.ui;

import com.sharewithus.common.SessionProvider;
import com.sharewithus.common.ShellHost;
import com.sharewithus.common.ShellSection;
import com.sharewithus.common.UserSession;
import com.sharewithus.control.JoinRequest;
import com.sharewithus.control.Room;
import com.sharewithus.control.RoomMember;
import com.sharewithus.control.RoomService;
import com.sharewithus.discovery.PresenceService;
import com.sharewithus.transfer.PrivateChatInitiationContext;
import com.sharewithus.ui.components.PresenceBadge;
import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * Controller for JoinRequestsPanel.fxml (Member 2).
 * Mounted into MainWindow's right sidebar via {@link ShellHost#setRightPanel} when ACTIVE_ROOMS is displayed.
 * Shows:
 * 1. Pending Join Requests (Accept / Reject) when local user is the Room Host.
 * 2. Room Member List (`x / 20`) with Member 1's {@link PresenceBadge}, Kick button (Host only),
 *    and Private DM button (navigates to Member 4's `PrivateChatView`).
 */
@Component
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
public class JoinRequestsController {

    private final RoomService roomService;
    private final PresenceService presenceService;
    private final SessionProvider sessionProvider;
    private final PrivateChatRecipientSelection recipientSelection;
    private final ShellHost shellHost;

    @FXML private VBox rootPanel;
    @FXML private VBox pendingRequestsSection;
    @FXML private Label pendingCountBadge;
    @FXML private VBox requestsListContainer;
    @FXML private Label emptyRequestsLabel;

    @FXML private VBox membersSection;
    @FXML private Label memberCountBadge;
    @FXML private VBox membersListContainer;

    private String currentRoomId;

    private final RoomService.RoomEventListener roomListener = new RoomService.RoomEventListener() {
        @Override
        public void onRoomsChanged() {
            runOnFx(() -> setRoomId(roomService.getActiveRoomId()));
        }

        @Override
        public void onJoinRequestsChanged(String roomId) {
            if (roomId != null && roomId.equals(currentRoomId)) {
                runOnFx(JoinRequestsController.this::refreshPanel);
            }
        }

        @Override
        public void onMemberListChanged(String roomId) {
            if (roomId != null && roomId.equals(currentRoomId)) {
                runOnFx(JoinRequestsController.this::refreshPanel);
            }
        }
    };

    @Autowired
    public JoinRequestsController(
            RoomService roomService,
            @Autowired(required = false) PresenceService presenceService,
            @Autowired(required = false) SessionProvider sessionProvider,
            @Autowired(required = false) PrivateChatRecipientSelection recipientSelection,
            @Autowired(required = false) ShellHost shellHost
    ) {
        this.roomService = roomService;
        this.presenceService = presenceService;
        this.sessionProvider = sessionProvider;
        this.recipientSelection = recipientSelection;
        this.shellHost = shellHost;
    }

    @FXML
    public void initialize() {
        roomService.addListener(roomListener);
        if (rootPanel != null) {
            rootPanel.sceneProperty().addListener((obs, oldScene, newScene) -> {
                if (newScene == null) {
                    roomService.removeListener(roomListener);
                }
            });
        }
        setRoomId(roomService.getActiveRoomId());
    }

    public void setRoomId(String roomId) {
        this.currentRoomId = roomId;
        refreshPanel();
    }

    public void refreshPanel() {
        if (currentRoomId == null || currentRoomId.isBlank()) {
            if (pendingRequestsSection != null) {
                pendingRequestsSection.setVisible(false);
                pendingRequestsSection.setManaged(false);
            }
            if (memberCountBadge != null) {
                memberCountBadge.setText("0 / 20");
            }
            if (membersListContainer != null) {
                membersListContainer.getChildren().clear();
            }
            return;
        }

        Optional<Room> roomOpt = roomService.getRoom(currentRoomId);
        if (roomOpt.isEmpty()) {
            return;
        }
        Room room = roomOpt.get();
        String localUserId = getCurrentUserId();
        boolean isHost = roomService.isHostOfRoom(room.getId(), localUserId);

        // 1. Pending Join Requests (Host only)
        if (pendingRequestsSection != null) {
            pendingRequestsSection.setVisible(isHost);
            pendingRequestsSection.setManaged(isHost);
        }
        if (isHost && requestsListContainer != null) {
            List<JoinRequest> pending = roomService.getPendingJoinRequests(room.getId());
            if (pendingCountBadge != null) {
                pendingCountBadge.setText(String.valueOf(pending.size()));
            }
            requestsListContainer.getChildren().clear();
            boolean isEmpty = pending.isEmpty();
            if (emptyRequestsLabel != null) {
                emptyRequestsLabel.setVisible(isEmpty);
                emptyRequestsLabel.setManaged(isEmpty);
            }
            for (JoinRequest req : pending) {
                requestsListContainer.getChildren().add(buildJoinRequestRow(req));
            }
        }

        // 2. Room Member List
        List<RoomMember> members = roomService.getMembersForRoom(room.getId());
        if (memberCountBadge != null) {
            memberCountBadge.setText(members.size() + " / " + room.getMaxMembers());
        }
        if (membersListContainer != null) {
            membersListContainer.getChildren().clear();
            for (RoomMember member : members) {
                membersListContainer.getChildren().add(buildMemberRow(room, member, localUserId, isHost));
            }
        }
    }

    private VBox buildJoinRequestRow(JoinRequest req) {
        VBox card = new VBox(6);
        card.getStyleClass().add("elevated-card");
        card.setPadding(new Insets(8, 10, 8, 10));

        Label nameLabel = new Label(req.getRequesterUsername());
        nameLabel.setStyle("-fx-font-weight: bold; -fx-text-fill: #F8FAFC; -fx-font-size: 12px;");

        Label ipLabel = new Label(req.getRequesterIp() + ":" + req.getRequesterTlsPort());
        ipLabel.getStyleClass().addAll("text-meta", "mono-text");

        HBox actions = new HBox(6);
        actions.setAlignment(Pos.CENTER_RIGHT);

        Button acceptBtn = new Button("Accept");
        acceptBtn.getStyleClass().add("btn-primary");
        acceptBtn.setStyle("-fx-padding: 4px 10px; -fx-min-height: 26px; -fx-font-size: 11px;");
        acceptBtn.setOnAction(e -> {
            try {
                roomService.acceptJoinRequest(req.getId());
                refreshPanel();
            } catch (Exception ignored) {
            }
        });

        Button rejectBtn = new Button("Reject");
        rejectBtn.getStyleClass().add("btn-danger-outline");
        rejectBtn.setStyle("-fx-padding: 4px 10px; -fx-min-height: 26px; -fx-font-size: 11px;");
        rejectBtn.setOnAction(e -> {
            try {
                roomService.rejectJoinRequest(req.getId(), "Declined by host");
                refreshPanel();
            } catch (Exception ignored) {
            }
        });

        actions.getChildren().addAll(rejectBtn, acceptBtn);
        card.getChildren().addAll(nameLabel, ipLabel, actions);
        return card;
    }

    private VBox buildMemberRow(Room room, RoomMember member, String localUserId, boolean localUserIsHost) {
        VBox row = new VBox(4);
        row.getStyleClass().add("elevated-card");
        row.setPadding(new Insets(8, 10, 8, 10));

        HBox topLine = new HBox(6);
        topLine.setAlignment(Pos.CENTER_LEFT);

        boolean isSelf = member.getUserId().equals(localUserId);
        PresenceBadge presenceBadge = isSelf
                ? PresenceBadge.dotOnly(true)
                : PresenceBadge.boundTo(presenceService, member.getUserId(), false);

        String display = member.getUsername() + (isSelf ? " (You)" : "");
        Label nameLabel = new Label(display);
        nameLabel.setStyle("-fx-font-weight: bold; -fx-text-fill: #F8FAFC; -fx-font-size: 12px;");

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        topLine.getChildren().addAll(presenceBadge, nameLabel, spacer);

        if (member.getUserId().equals(room.getHostUserId())) {
            Label hostTag = new Label("HOST");
            hostTag.getStyleClass().add("pill-online");
            hostTag.setStyle("-fx-padding: 1px 6px; -fx-font-size: 9px;");
            topLine.getChildren().add(hostTag);
        }

        row.getChildren().add(topLine);

        if (!isSelf) {
            HBox buttonLine = new HBox(6);
            buttonLine.setAlignment(Pos.CENTER_RIGHT);

            Button dmBtn = new Button("Private DM");
            dmBtn.getStyleClass().add("btn-secondary");
            dmBtn.setStyle("-fx-padding: 3px 8px; -fx-min-height: 24px; -fx-font-size: 10px;");
            dmBtn.setOnAction(e -> openPrivateDm(member));
            buttonLine.getChildren().add(dmBtn);

            if (localUserIsHost) {
                Button kickBtn = new Button("Kick");
                kickBtn.getStyleClass().add("btn-danger-outline");
                kickBtn.setStyle("-fx-padding: 3px 8px; -fx-min-height: 24px; -fx-font-size: 10px;");
                kickBtn.setOnAction(e -> {
                    try {
                        roomService.kickMember(room.getId(), localUserId, member.getUserId());
                        refreshPanel();
                    } catch (Exception ignored) {
                    }
                });
                buttonLine.getChildren().add(kickBtn);
            }

            row.getChildren().add(buttonLine);
        }

        return row;
    }

    private void openPrivateDm(RoomMember member) {
        if (recipientSelection != null && shellHost != null) {
            recipientSelection.set(member.getUserId(), member.getUsername(), ShellSection.ACTIVE_ROOMS,
                    PrivateChatInitiationContext.ROOM_PRIVATE_DM);
            shellHost.navigateTo(ShellSection.DIRECT_CHATS);
        }
    }

    private String getCurrentUserId() {
        if (sessionProvider != null) {
            return sessionProvider.getCurrentUser().map(UserSession::userId).orElse("local-user");
        }
        return "local-user";
    }

    private static void runOnFx(Runnable r) {
        if (Platform.isFxApplicationThread()) {
            r.run();
        } else {
            Platform.runLater(r);
        }
    }
}
