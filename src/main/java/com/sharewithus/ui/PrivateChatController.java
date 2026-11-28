package com.sharewithus.ui;

import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.fxml.Initializable;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.stage.FileChooser;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextArea;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Window;
import org.springframework.stereotype.Component;

import java.io.File;
import java.net.URL;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ResourceBundle;

/**
 * Controller for the Member 4 private chat view ({@code PrivateChatView.fxml}).
 *
 * UI layer only: displays locally composed messages and file selections, and
 * exposes status/message methods for the future {@code PrivateChatService}
 * backend. No networking, TLS, encryption, key exchange, PEER_LOOKUP, or file
 * transmission is performed here — messages shown locally are NOT delivered
 * or encrypted and must not be presented as such.
 */
@Component
public class PrivateChatController implements Initializable {

    /** Documented private-transfer limit: 25 MB (26,214,400 bytes). */
    private static final long MAX_FILE_SIZE_BYTES = 26_214_400L;
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm");

    @FXML
    private Label peerNameLabel;

    @FXML
    private Label connectionStatusLabel;

    @FXML
    private Label tlsStatusLabel;

    @FXML
    private Label sha256StatusLabel;

    @FXML
    private ScrollPane messagesScrollPane;

    @FXML
    private VBox messagesContainer;

    @FXML
    private TextArea messageInput;

    @FXML
    private Button sendButton;

    @FXML
    private Button attachFileButton;

    @FXML
    private Label selectedFileLabel;

    @Override
    public void initialize(URL location, ResourceBundle resources) {
        // Enter sends; Shift+Enter inserts a newline.
        messageInput.addEventFilter(KeyEvent.KEY_PRESSED, event -> {
            if (event.getCode() == KeyCode.ENTER && !event.isShiftDown()) {
                event.consume();
                handleSend();
            }
        });
    }

    // ------------------------------------------------------------------
    // User actions
    // ------------------------------------------------------------------

    @FXML
    private void handleSend() {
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

        long size = file.length();
        if (size > MAX_FILE_SIZE_BYTES) {
            selectedFileLabel.setText("");
            showAlert("File too large",
                    "'" + file.getName() + "' is " + formatSize(size)
                            + ", which exceeds the 25 MB private transfer limit.");
            return;
        }

        // Selection only — no upload or transmission happens here.
        selectedFileLabel.setText(file.getName() + " (" + formatSize(size) + ") — ready to send");
    }

    // ------------------------------------------------------------------
    // Public API for future backend integration (call from any thread)
    // ------------------------------------------------------------------

    public void setPeerName(String name) {
        runOnFxThread(() -> peerNameLabel.setText(name));
    }

    public void setConnectionStatus(String status) {
        runOnFxThread(() -> connectionStatusLabel.setText(status));
    }

    public void setTlsStatus(String status) {
        runOnFxThread(() -> tlsStatusLabel.setText("TLS: " + status));
    }

    public void setSha256Status(String status) {
        runOnFxThread(() -> sha256StatusLabel.setText("SHA-256: " + status));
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
            bubble.setStyle("-fx-padding: 8 14; -fx-background-color: #673ab7;"
                    + " -fx-text-fill: white; -fx-background-radius: 12;");
        } else {
            bubble.setStyle("-fx-padding: 8 14; -fx-background-color: #ffffff;"
                    + " -fx-text-fill: #212121; -fx-border-color: #e0d7f0;"
                    + " -fx-border-width: 1; -fx-border-radius: 12;");
        }

        Label meta = new Label((isLocal ? "You" : "Peer") + " · " + timestamp);
        meta.setStyle("-fx-font-size: 10px; -fx-text-fill: #9e9e9e;");

        VBox bubbleBox = new VBox(2, bubble, meta);
        bubbleBox.setAlignment(isLocal ? Pos.CENTER_RIGHT : Pos.CENTER_LEFT);
        if (isLocal) {
            meta.setAlignment(Pos.CENTER_RIGHT);
        }

        HBox row = new HBox(bubbleBox);
        row.setAlignment(isLocal ? Pos.CENTER_RIGHT : Pos.CENTER_LEFT);
        row.getStyleClass().add("message-row");
        HBox.setHgrow(row, Priority.ALWAYS);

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
