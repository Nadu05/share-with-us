package com.sharewithus.ui.components;

import com.sharewithus.common.SessionProvider;
import com.sharewithus.common.TokenRequester;
import com.sharewithus.common.UserSession;
import com.sharewithus.gateway.DownloadTokenService;
import com.sharewithus.saved.SavedItemService;
import com.sharewithus.transfer.FileRecord;
import com.sharewithus.transfer.GroupFileService;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.Optional;

/**
 * JavaFX attachment card representing a group file in the Group Chat feed.
 * Displays file name, size, uploader, verification badge, and integrates with
 * Member 5's Saved Area and HTTP 8080 copy-link controls.
 */
public class GroupFileCard extends VBox {

    private static final Logger log = LoggerFactory.getLogger(GroupFileCard.class);

    private final String fileId;
    private final String originalName;
    private final long sizeBytes;
    private final String senderName;
    private final String sha256Hash;
    private final String storedPath;
    private final String roomHostIp;

    private final Label nameLabel;
    private final Label metaLabel;
    private final Label verifiedBadge;
    private final ProgressBar progressBar;
    private final Label statusLabel;
    private final Button saveButton;
    private final CopyHttpLinkButton copyLinkButton;

    private final SavedItemService savedItemService;
    private final SessionProvider sessionProvider;
    private GroupFileService.TransferListener transferListener;
    private GroupFileService groupFileService;

    public GroupFileCard(
            FileRecord record,
            String senderDisplayName,
            String roomHostIp,
            SavedItemService savedItemService,
            SessionProvider sessionProvider,
            DownloadTokenService downloadTokenService,
            TokenRequester tokenRequester
    ) {
        this.fileId = record.getId();
        this.originalName = record.getOriginalName();
        this.sizeBytes = record.getSizeBytes();
        this.senderName = senderDisplayName != null ? senderDisplayName : record.getSenderId();
        this.sha256Hash = record.getSha256Hash();
        this.storedPath = record.getStoredPath();
        this.roomHostIp = roomHostIp;
        this.savedItemService = savedItemService;
        this.sessionProvider = sessionProvider;

        getStyleClass().add("elevated-card");
        setPadding(new Insets(12));
        setSpacing(8);
        setMaxWidth(420);

        // Header Row: Icon + Filename + Size
        HBox headerRow = new HBox(8);
        headerRow.setAlignment(Pos.CENTER_LEFT);

        Label iconLabel = new Label("📄");
        iconLabel.setStyle("-fx-font-size: 18px;");

        nameLabel = new Label(originalName);
        nameLabel.getStyleClass().add("heading-md");
        HBox.setHgrow(nameLabel, Priority.ALWAYS);

        Label sizeLabel = new Label(formatBytes(sizeBytes));
        sizeLabel.getStyleClass().add("text-meta");

        headerRow.getChildren().addAll(iconLabel, nameLabel, sizeLabel);

        // Metadata Row: Sender + Verified Badge
        HBox metaRow = new HBox(8);
        metaRow.setAlignment(Pos.CENTER_LEFT);

        metaLabel = new Label("Shared by " + senderName);
        metaLabel.getStyleClass().add("text-meta");
        HBox.setHgrow(metaLabel, Priority.ALWAYS);

        verifiedBadge = new Label("✓ Verified");
        verifiedBadge.getStyleClass().add("pill-online");

        progressBar = new ProgressBar(0);
        progressBar.setPrefWidth(100);
        progressBar.setVisible(false);
        progressBar.setManaged(false);

        statusLabel = new Label();
        statusLabel.getStyleClass().add("text-meta");
        statusLabel.setVisible(false);
        statusLabel.setManaged(false);

        metaRow.getChildren().addAll(metaLabel, progressBar, statusLabel, verifiedBadge);

        // Action Buttons Row: Save + Copy Link
        HBox actionRow = new HBox(8);
        actionRow.setAlignment(Pos.CENTER_RIGHT);

        saveButton = new Button("Save to Local");
        saveButton.getStyleClass().add("btn-secondary");
        saveButton.setOnAction(e -> handleSaveToLocal());

        if (downloadTokenService != null) {
            copyLinkButton = new CopyHttpLinkButton(downloadTokenService, tokenRequester, sessionProvider);
            copyLinkButton.setFileRecordTarget(fileId, roomHostIp);
        } else {
            copyLinkButton = null;
        }

        actionRow.getChildren().add(saveButton);
        if (copyLinkButton != null) {
            actionRow.getChildren().add(copyLinkButton);
        }

        getChildren().addAll(headerRow, metaRow, actionRow);
    }

    public void bindToTransferService(GroupFileService service) {
        this.groupFileService = service;
        this.transferListener = new GroupFileService.TransferListener() {
            @Override
            public void onChunkProcessed(String tid, int chunkIndex, long bytesReceived, long total) {
                if (fileId.equals(tid)) {
                    Platform.runLater(() -> {
                        progressBar.setVisible(true);
                        progressBar.setManaged(true);
                        verifiedBadge.setVisible(false);
                        verifiedBadge.setManaged(false);
                        if (total > 0) {
                            progressBar.setProgress((double) bytesReceived / total);
                        }
                    });
                }
            }

            @Override
            public void onTransferCompleted(FileRecord record) {
                if (fileId.equals(record.getId())) {
                    Platform.runLater(() -> {
                        progressBar.setVisible(false);
                        progressBar.setManaged(false);
                        verifiedBadge.setVisible(true);
                        verifiedBadge.setManaged(true);
                    });
                }
            }

            @Override
            public void onTransferFailed(String tid, String reason, Throwable cause) {
                if (fileId.equals(tid)) {
                    Platform.runLater(() -> {
                        progressBar.setVisible(false);
                        progressBar.setManaged(false);
                        verifiedBadge.setVisible(false);
                        verifiedBadge.setManaged(false);
                        statusLabel.setText("Failed: " + reason);
                        statusLabel.setStyle("-fx-text-fill: -status-danger;");
                        statusLabel.setVisible(true);
                        statusLabel.setManaged(true);
                    });
                }
            }
        };
        service.addListener(transferListener);
    }

    public void detach() {
        if (groupFileService != null && transferListener != null) {
            groupFileService.removeListener(transferListener);
        }
    }

    private void handleSaveToLocal() {
        if (savedItemService == null || storedPath == null) {
            return;
        }
        Optional<UserSession> sessionOpt = sessionProvider != null ? sessionProvider.getCurrentUser() : Optional.empty();
        String userId = sessionOpt.map(UserSession::userId).orElse("local-user");

        try {
            Path filePath = Path.of(storedPath);
            savedItemService.saveFile(
                    userId,
                    fileId,
                    filePath,
                    originalName,
                    null,
                    sha256Hash,
                    "Group Room",
                    senderName,
                    null
            );
            saveButton.setText("✓ Saved");
            saveButton.setDisable(true);
        } catch (Exception ex) {
            log.error("Failed to save file to local Saved Area: {}", ex.getMessage());
            saveButton.setText("Save Failed");
        }
    }

    public String getFileId() {
        return fileId;
    }

    public String getOriginalName() {
        return originalName;
    }

    public long getSizeBytes() {
        return sizeBytes;
    }

    public boolean isVerified() {
        return verifiedBadge.isVisible();
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        return String.format("%.2f MB", bytes / (1024.0 * 1024.0));
    }
}
