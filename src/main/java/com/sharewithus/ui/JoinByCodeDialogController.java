package com.sharewithus.ui;

import com.sharewithus.common.SessionProvider;
import com.sharewithus.common.UserSession;
import com.sharewithus.control.ControlPayloads.JoinResponsePayload;
import com.sharewithus.control.RoomService;
import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.stage.Stage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.function.Consumer;

/**
 * Controller for JoinByCodeDialog.fxml (Member 2).
 */
@Component
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
public class JoinByCodeDialogController {

    private final RoomService roomService;
    private final SessionProvider sessionProvider;

    @FXML private TextField inviteCodeField;
    @FXML private TextField hostEndpointField;
    @FXML private Label statusLabel;
    @FXML private Button cancelButton;
    @FXML private Button joinButton;

    private Consumer<JoinResponsePayload> onJoinCompleted;

    @Autowired
    public JoinByCodeDialogController(
            RoomService roomService,
            @Autowired(required = false) SessionProvider sessionProvider
    ) {
        this.roomService = roomService;
        this.sessionProvider = sessionProvider;
    }

    public void setOnJoinCompleted(Consumer<JoinResponsePayload> onJoinCompleted) {
        this.onJoinCompleted = onJoinCompleted;
    }

    @FXML
    public void handleJoin() {
        String code = inviteCodeField != null ? inviteCodeField.getText() : null;
        if (code == null || code.isBlank()) {
            showStatus("Please enter an invite code.", true);
            return;
        }
        String endpoint = hostEndpointField != null ? hostEndpointField.getText() : null;

        Optional<UserSession> userOpt = sessionProvider != null ? sessionProvider.getCurrentUser() : Optional.empty();
        String userId = userOpt.map(UserSession::userId).orElse("local-user");
        String displayName = userOpt.map(UserSession::displayName).orElse("Local User");

        if (joinButton != null) {
            joinButton.setDisable(true);
        }
        showStatus("Sending JOIN_REQUEST over TCP 5000... Waiting for host approval.", false);

        try {
            roomService.requestJoinByInviteCode(code.trim(), endpoint, userId, displayName)
                    .whenComplete((resp, ex) -> Platform.runLater(() -> {
                        if (joinButton != null) {
                            joinButton.setDisable(false);
                        }
                        if (ex != null) {
                            showStatus("Connection failed: " + ex.getMessage(), true);
                            return;
                        }
                        if (resp != null && JoinResponsePayload.STATUS_ACCEPTED.equalsIgnoreCase(resp.status())) {
                            if (onJoinCompleted != null) {
                                onJoinCompleted.accept(resp);
                            }
                            closeDialog();
                        } else if (resp != null) {
                            showStatus(resp.reason() != null ? resp.reason() : "Join request was declined.", true);
                        }
                    }));
        } catch (Exception ex) {
            if (joinButton != null) {
                joinButton.setDisable(false);
            }
            showStatus(ex.getMessage(), true);
        }
    }

    @FXML
    public void handleCancel() {
        closeDialog();
    }

    private void showStatus(String msg, boolean isError) {
        if (statusLabel != null) {
            statusLabel.setText(msg);
            statusLabel.setStyle(isError ? "-fx-text-fill: -status-danger;" : "-fx-text-fill: -text-secondary;");
            statusLabel.setVisible(true);
            statusLabel.setManaged(true);
        }
    }

    private void closeDialog() {
        if (joinButton != null && joinButton.getScene() != null) {
            Stage stage = (Stage) joinButton.getScene().getWindow();
            if (stage != null) {
                stage.close();
            }
        }
    }
}
