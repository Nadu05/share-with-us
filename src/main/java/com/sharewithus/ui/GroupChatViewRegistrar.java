package com.sharewithus.ui;

import com.sharewithus.common.SessionProvider;
import com.sharewithus.common.ShellHost;
import com.sharewithus.common.ShellSection;
import com.sharewithus.common.UserSession;
import com.sharewithus.control.ControlPayloads.JoinResponsePayload;
import com.sharewithus.control.RoomService;
import com.sharewithus.discovery.DiscoveryRoomActionHandler;
import com.sharewithus.discovery.model.DiscoveredRoom;
import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.stage.Modality;
import javafx.stage.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Objects;
import java.util.Optional;

/**
 * Registers Member 2's Group Chat view (`GroupChatView.fxml`) into `MainWindow` (`ShellSection.ACTIVE_ROOMS`)
 * and implements Member 1's {@link DiscoveryRoomActionHandler} so clicking "+ Create room",
 * "Join with code", or "Request to join" in `DiscoveryView` triggers the TCP 5000 workflows.
 */
@Component
public class GroupChatViewRegistrar implements DiscoveryRoomActionHandler {

    private static final Logger log = LoggerFactory.getLogger(GroupChatViewRegistrar.class);
    private static final String GROUP_CHAT_FXML = "/fxml/GroupChatView.fxml";
    private static final String CREATE_ROOM_FXML = "/fxml/CreateRoomDialog.fxml";
    private static final String JOIN_BY_CODE_FXML = "/fxml/JoinByCodeDialog.fxml";

    private final ShellHost shellHost;
    private final RoomService roomService;
    private final SessionProvider sessionProvider;
    private final ApplicationContext applicationContext;

    public GroupChatViewRegistrar(
            ShellHost shellHost,
            RoomService roomService,
            SessionProvider sessionProvider,
            ApplicationContext applicationContext
    ) {
        this.shellHost = shellHost;
        this.roomService = roomService;
        this.sessionProvider = sessionProvider;
        this.applicationContext = applicationContext;
        shellHost.registerView(ShellSection.ACTIVE_ROOMS, () -> loadGroupChatView(applicationContext));
    }

    private static Parent loadGroupChatView(ApplicationContext applicationContext) {
        try {
            FXMLLoader loader = new FXMLLoader(Objects.requireNonNull(
                    GroupChatViewRegistrar.class.getResource(GROUP_CHAT_FXML),
                    "Missing FXML resource: " + GROUP_CHAT_FXML));
            loader.setControllerFactory(applicationContext::getBean);
            return loader.load();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to load GroupChatView: " + GROUP_CHAT_FXML, ex);
        }
    }

    @Override
    public void onRequestJoin(DiscoveredRoom room) {
        if (room == null) {
            return;
        }
        Optional<UserSession> userOpt = sessionProvider.getCurrentUser();
        String userId = userOpt.map(UserSession::userId).orElse("local-user");
        String displayName = userOpt.map(UserSession::displayName).orElse("Local User");

        roomService.requestJoinRoom(
                room.hostIp(),
                room.controlPort(),
                room.roomId(),
                null,
                userId,
                displayName
        ).whenComplete((resp, ex) -> {
            if (ex != null) {
                log.warn("Failed to request join for room {}: {}", room.roomName(), ex.getMessage());
                return;
            }
            if (resp != null && JoinResponsePayload.STATUS_ACCEPTED.equalsIgnoreCase(resp.status())) {
                Platform.runLater(() -> shellHost.navigateTo(ShellSection.ACTIVE_ROOMS));
            }
        });
    }

    @Override
    public void onCreateRoom() {
        try {
            FXMLLoader loader = new FXMLLoader(Objects.requireNonNull(
                    getClass().getResource(CREATE_ROOM_FXML),
                    "Missing FXML resource: " + CREATE_ROOM_FXML));
            loader.setControllerFactory(applicationContext::getBean);
            Parent root = loader.load();
            CreateRoomDialogController ctrl = loader.getController();
            ctrl.setOnRoomCreated(room -> shellHost.navigateTo(ShellSection.ACTIVE_ROOMS));

            Stage stage = new Stage();
            stage.initModality(Modality.APPLICATION_MODAL);
            stage.setTitle("Create New Room");
            stage.setScene(new Scene(root));
            stage.showAndWait();
        } catch (Exception ex) {
            log.error("Failed to open CreateRoomDialog: {}", ex.getMessage(), ex);
        }
    }

    @Override
    public void onJoinByCode() {
        try {
            FXMLLoader loader = new FXMLLoader(Objects.requireNonNull(
                    getClass().getResource(JOIN_BY_CODE_FXML),
                    "Missing FXML resource: " + JOIN_BY_CODE_FXML));
            loader.setControllerFactory(applicationContext::getBean);
            Parent root = loader.load();
            JoinByCodeDialogController ctrl = loader.getController();
            ctrl.setOnJoinCompleted(resp -> shellHost.navigateTo(ShellSection.ACTIVE_ROOMS));

            Stage stage = new Stage();
            stage.initModality(Modality.APPLICATION_MODAL);
            stage.setTitle("Join Room by Invite Code");
            stage.setScene(new Scene(root));
            stage.showAndWait();
        } catch (Exception ex) {
            log.error("Failed to open JoinByCodeDialog: {}", ex.getMessage(), ex);
        }
    }
}
