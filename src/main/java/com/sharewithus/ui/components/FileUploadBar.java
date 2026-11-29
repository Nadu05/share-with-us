package com.sharewithus.ui.components;

import com.sharewithus.transfer.FileMetadata;
import com.sharewithus.transfer.GroupFileConstants;
import com.sharewithus.transfer.GroupFileService;
import com.sharewithus.transfer.GroupFileTransport;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.stage.FileChooser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * JavaFX composer component for selecting, validating, and streaming group attachments (<= 25 MB).
 * Embeds directly inside the Group Chat bottom composer area.
 */
public class FileUploadBar extends HBox {

    private static final Logger log = LoggerFactory.getLogger(FileUploadBar.class);

    private final GroupFileService groupFileService;
    private final Button attachButton;
    private final Button sendButton;
    private final Button cancelButton;
    private final Label fileNameLabel;
    private final Label statusLabel;
    private final ProgressBar progressBar;

    private String roomId;
    private String senderId;
    private GroupFileTransport transport;
    private File selectedFile;
    private Consumer<FileMetadata> onUploadSuccess;

    public FileUploadBar(GroupFileService groupFileService) {
        this.groupFileService = Objects.requireNonNull(groupFileService, "groupFileService must not be null");

        setAlignment(Pos.CENTER_LEFT);
        setSpacing(10);
        getStyleClass().add("file-upload-bar");

        attachButton = new Button("Attach File (<= 25 MB)");
        attachButton.getStyleClass().add("btn-secondary");
        attachButton.setOnAction(e -> handleBrowseFile());

        fileNameLabel = new Label();
        fileNameLabel.getStyleClass().add("text-primary");
        fileNameLabel.setVisible(false);
        fileNameLabel.setManaged(false);

        progressBar = new ProgressBar(0);
        progressBar.setPrefWidth(120);
        progressBar.setVisible(false);
        progressBar.setManaged(false);

        statusLabel = new Label();
        statusLabel.getStyleClass().add("text-meta");
        HBox.setHgrow(statusLabel, Priority.ALWAYS);

        sendButton = new Button("Send File");
        sendButton.getStyleClass().add("btn-primary");
        sendButton.setVisible(false);
        sendButton.setManaged(false);
        sendButton.setOnAction(e -> handleUpload());

        cancelButton = new Button("Cancel");
        cancelButton.getStyleClass().add("btn-secondary");
        cancelButton.setVisible(false);
        cancelButton.setManaged(false);
        cancelButton.setOnAction(e -> handleCancel());

        getChildren().addAll(attachButton, fileNameLabel, progressBar, statusLabel, sendButton, cancelButton);
    }

    public void setRoomContext(String roomId, String senderId, GroupFileTransport transport) {
        this.roomId = roomId;
        this.senderId = senderId;
        this.transport = transport;
    }

    public void setOnUploadSuccess(Consumer<FileMetadata> callback) {
        this.onUploadSuccess = callback;
    }

    public File getSelectedFile() {
        return selectedFile;
    }

    public void setSelectedFileForTesting(File file) {
        this.selectedFile = file;
        validateAndDisplayFile(file);
    }

    private void handleBrowseFile() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle("Select Group File (Max 25 MB)");
        File file = chooser.showOpenDialog(getScene() != null ? getScene().getWindow() : null);
        if (file != null) {
            this.selectedFile = file;
            validateAndDisplayFile(file);
        }
    }

    private void validateAndDisplayFile(File file) {
        long size = file.length();
        if (size <= 0) {
            showError("File is empty (0 bytes).");
            return;
        }

        // Validate 25 MB limit immediately before opening sockets or initiating transfer
        if (size > GroupFileConstants.MAX_FILE_SIZE_BYTES) {
            showError(String.format("File exceeds 25 MB limit (26,214,400 bytes): %s", formatBytes(size)));
            return;
        }

        // Valid file: display name, size, and Send button
        fileNameLabel.setText(file.getName() + " (" + formatBytes(size) + ")");
        fileNameLabel.setVisible(true);
        fileNameLabel.setManaged(true);

        statusLabel.setText("Ready to upload");
        statusLabel.setStyle("-fx-text-fill: -text-secondary;");

        progressBar.setProgress(0);
        progressBar.setVisible(false);
        progressBar.setManaged(false);

        sendButton.setVisible(true);
        sendButton.setManaged(true);
        cancelButton.setVisible(true);
        cancelButton.setManaged(true);
    }

    private void handleUpload() {
        if (selectedFile == null) {
            return;
        }
        if (roomId == null || senderId == null) {
            showError("Room context not set.");
            return;
        }

        sendButton.setDisable(true);
        attachButton.setDisable(true);
        progressBar.setVisible(true);
        progressBar.setManaged(true);
        statusLabel.setText("Streaming chunks (64 KB)...");

        Path path = selectedFile.toPath();
        groupFileService.sendGroupFile(path, roomId, senderId, transport)
                .thenAccept(meta -> Platform.runLater(() -> {
                    progressBar.setProgress(1.0);
                    statusLabel.setText("Upload complete!");
                    statusLabel.setStyle("-fx-text-fill: -status-online;");
                    if (onUploadSuccess != null) {
                        onUploadSuccess.accept(meta);
                    }
                    resetAfterDelay();
                }))
                .exceptionally(ex -> {
                    Platform.runLater(() -> showError("Upload failed: " + ex.getMessage()));
                    return null;
                });
    }

    private void handleCancel() {
        this.selectedFile = null;
        resetUi();
    }

    private void showError(String message) {
        statusLabel.setText(message);
        statusLabel.setStyle("-fx-text-fill: -status-danger;");
        sendButton.setVisible(false);
        sendButton.setManaged(false);
        sendButton.setDisable(false);
        attachButton.setDisable(false);
    }

    private void resetUi() {
        fileNameLabel.setVisible(false);
        fileNameLabel.setManaged(false);
        progressBar.setVisible(false);
        progressBar.setManaged(false);
        sendButton.setVisible(false);
        sendButton.setManaged(false);
        sendButton.setDisable(false);
        cancelButton.setVisible(false);
        cancelButton.setManaged(false);
        attachButton.setDisable(false);
        statusLabel.setText("");
        statusLabel.setStyle("");
    }

    private void resetAfterDelay() {
        javafx.animation.PauseTransition pause = new javafx.animation.PauseTransition(javafx.util.Duration.seconds(2));
        pause.setOnFinished(e -> resetUi());
        pause.play();
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        return String.format("%.2f MB", bytes / (1024.0 * 1024.0));
    }
}
