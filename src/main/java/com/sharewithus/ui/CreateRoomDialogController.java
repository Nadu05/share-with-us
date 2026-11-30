package com.sharewithus.ui;

import com.sharewithus.common.SessionProvider;
import com.sharewithus.common.UserSession;
import com.sharewithus.control.Room;
import com.sharewithus.control.RoomService;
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
 * Controller for CreateRoomDialog.fxml (Member 2).
 */
@Component
@Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
public class CreateRoomDialogController {

    private final RoomService roomService;
    private final SessionProvider sessionProvider;

    @FXML private TextField roomNameField;
    @FXML private Label statusLabel;
    @FXML private Button cancelButton;
    @FXML private Button createButton;

    private Consumer<Room> onRoomCreated;

    @Autowired
    public CreateRoomDialogController(
            RoomService roomService,
            @Autowired(required = false) SessionProvider sessionProvider
    ) {
        this.roomService = roomService;
        this.sessionProvider = sessionProvider;
    }

    public void setOnRoomCreated(Consumer<Room> onRoomCreated) {
        this.onRoomCreated = onRoomCreated;
    }

    @FXML
    public void handleCreate() {
        String name = roomNameField != null ? roomNameField.getText() : null;
        if (name == null || name.isBlank()) {
            showError("Please enter a room name.");
            return;
        }

        Optional<UserSession> userOpt = sessionProvider != null ? sessionProvider.getCurrentUser() : Optional.empty();
        String userId = userOpt.map(UserSession::userId).orElse("local-user");
        String displayName = userOpt.map(UserSession::displayName).orElse("Local User");

        try {
            Room created = roomService.createRoom(name.trim(), userId, displayName);
            if (onRoomCreated != null) {
                onRoomCreated.accept(created);
            }
            closeDialog();
        } catch (Exception ex) {
            showError(ex.getMessage() != null ? ex.getMessage() : "Failed to create room.");
        }
    }

    @FXML
    public void handleCancel() {
        closeDialog();
    }

    private void showError(String msg) {
        if (statusLabel != null) {
            statusLabel.setText(msg);
            statusLabel.setVisible(true);
            statusLabel.setManaged(true);
        }
    }

    private void closeDialog() {
        if (createButton != null && createButton.getScene() != null) {
            Stage stage = (Stage) createButton.getScene().getWindow();
            if (stage != null) {
                stage.close();
            }
        }
    }
}
