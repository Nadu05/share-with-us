package com.sharewithus.ui;

import com.sharewithus.transfer.GroupFileTransport;
import com.sharewithus.transfer.OwnershipService;
import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ProgressIndicator;
import javafx.stage.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.function.Consumer;

/**
 * Controller for TransferOwnershipDialog.fxml.
 * Host-only modal to select an online successor member, migrate the last 7 days of room history,
 * and step down as host before leaving the room.
 */
public class TransferOwnershipController {

    private static final Logger log = LoggerFactory.getLogger(TransferOwnershipController.class);

    public record MemberItem(String userId, String username, boolean online) {
        @Override
        public String toString() {
            return username + (online ? " (Online)" : " (Offline)");
        }
    }

    @FXML private Label roomNameLabel;
    @FXML private ComboBox<MemberItem> successorComboBox;
    @FXML private Label warningLabel;
    @FXML private Label statusLabel;
    @FXML private ProgressIndicator progressIndicator;
    @FXML private Button cancelButton;
    @FXML private Button transferButton;

    private String roomId;
    private String currentHostUserId;
    private OwnershipService ownershipService;
    private GroupFileTransport transport;
    private Runnable onTransferSuccess;
    private Consumer<Runnable> uiDispatcher = Platform::runLater;

    public void setUiDispatcherForTesting(Consumer<Runnable> dispatcher) {
        this.uiDispatcher = dispatcher;
    }

    @FXML
    public void initialize() {
        if (progressIndicator != null) {
            progressIndicator.setVisible(false);
            progressIndicator.setManaged(false);
        }
        if (statusLabel != null) {
            statusLabel.setText("");
        }

        if (successorComboBox != null) {
            successorComboBox.setCellFactory(lv -> new ListCell<>() {
                @Override
                protected void updateItem(MemberItem item, boolean empty) {
                    super.updateItem(item, empty);
                    if (empty || item == null) {
                        setText(null);
                    } else {
                        setText(item.username() + (item.online() ? " • Online" : " • Offline"));
                        setStyle(item.online() ? "-fx-text-fill: -text-primary;" : "-fx-text-fill: -status-offline;");
                    }
                }
            });
        }
    }

    public void configure(
            String roomId,
            String roomName,
            String currentHostUserId,
            List<MemberItem> eligibleSuccessors,
            OwnershipService ownershipService,
            GroupFileTransport transport,
            Runnable onTransferSuccess
    ) {
        this.roomId = roomId;
        this.currentHostUserId = currentHostUserId;
        this.ownershipService = ownershipService;
        this.transport = transport;
        this.onTransferSuccess = onTransferSuccess;

        if (roomNameLabel != null) {
            roomNameLabel.setText(roomName != null ? roomName : roomId);
        }

        if (successorComboBox != null && eligibleSuccessors != null) {
            successorComboBox.getItems().setAll(eligibleSuccessors);
            if (!eligibleSuccessors.isEmpty()) {
                // Auto-select first online successor if available
                eligibleSuccessors.stream()
                        .filter(MemberItem::online)
                        .findFirst()
                        .ifPresent(successorComboBox::setValue);
            }
        }
    }

    @FXML
    public void handleTransfer() {
        MemberItem selected = successorComboBox != null ? successorComboBox.getValue() : null;
        if (selected == null) {
            showError("Please select a successor member.");
            return;
        }

        if (!selected.online()) {
            showError("Selected successor is currently offline. Please choose an online member.");
            return;
        }

        // Prevent repeat submissions while migration is running
        transferButton.setDisable(true);
        cancelButton.setDisable(true);
        successorComboBox.setDisable(true);

        if (progressIndicator != null) {
            progressIndicator.setVisible(true);
            progressIndicator.setManaged(true);
        }
        statusLabel.setStyle("-fx-text-fill: -text-secondary;");
        statusLabel.setText("Migrating 7-day history to " + selected.username() + "...");

        ownershipService.initiateTransfer(roomId, currentHostUserId, selected.userId(), transport)
                .thenRun(() -> uiDispatcher.accept(() -> {
                    // Migration succeeded
                    ownershipService.completeOldHostHandover(roomId, selected.userId());
                    closeWindow();
                    if (onTransferSuccess != null) {
                        onTransferSuccess.run();
                    }
                }))
                .exceptionally(ex -> {
                    // Migration failed: Keep host in room, display error
                    uiDispatcher.accept(() -> {
                        ownershipService.abortOldHostHandover(roomId, ex.getMessage());
                        showError("Migration failed: " + ex.getMessage());
                        transferButton.setDisable(false);
                        cancelButton.setDisable(false);
                        successorComboBox.setDisable(false);
                        if (progressIndicator != null) {
                            progressIndicator.setVisible(false);
                            progressIndicator.setManaged(false);
                        }
                    });
                    return null;
                });
    }

    @FXML
    public void handleCancel() {
        closeWindow();
    }

    private void showError(String message) {
        if (statusLabel != null) {
            statusLabel.setText(message);
            statusLabel.setStyle("-fx-text-fill: -status-danger;");
        }
    }

    private void closeWindow() {
        if (transferButton != null && transferButton.getScene() != null) {
            Stage stage = (Stage) transferButton.getScene().getWindow();
            if (stage != null) {
                stage.close();
            }
        }
    }
}
