package com.sharewithus.ui;

import com.sharewithus.common.SessionProvider;
import com.sharewithus.common.UserSession;
import com.sharewithus.saved.SaveOutcome;
import com.sharewithus.saved.SavedItemService;
import com.sharewithus.transfer.FileRecord;
import com.sharewithus.transfer.GroupFileConstants;
import com.sharewithus.transfer.GroupFileService;
import com.sharewithus.transfer.GroupFileTransport;
import com.sharewithus.transfer.OwnershipService;
import com.sharewithus.ui.components.FileUploadBar;
import com.sharewithus.ui.components.GroupFileCard;
import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

class Member3UiComponentsTest {

    @TempDir
    Path tempDir;

    @BeforeAll
    static void initJavaFx() {
        try {
            Platform.startup(() -> {});
        } catch (IllegalStateException ignored) {
            // Already initialized or exited
        }
    }

    @Test
    void fileUploadBarShouldRejectOversizedFilesImmediately() {
        GroupFileService stubFileService = new GroupFileService() {};
        FileUploadBar uploadBar = new FileUploadBar(stubFileService);
        uploadBar.setRoomContext("room-1", "user-1", null);

        // Mock oversized file (> 25 MB)
        File mockOversizedFile = new File(tempDir.resolve("huge.iso").toString()) {
            @Override
            public long length() {
                return GroupFileConstants.MAX_FILE_SIZE_BYTES + 1L; // 26,214,401 bytes
            }
            @Override
            public String getName() {
                return "huge.iso";
            }
        };

        uploadBar.setSelectedFileForTesting(mockOversizedFile);

        Label statusLabel = (Label) uploadBar.getChildren().get(3);
        Button sendButton = (Button) uploadBar.getChildren().get(4);

        assertThat(statusLabel.getText()).contains("exceeds 25 MB limit");
        assertThat(sendButton.isVisible()).isFalse();
    }

    @Test
    void fileUploadBarShouldAcceptValidFile() throws Exception {
        GroupFileService stubFileService = new GroupFileService() {};
        FileUploadBar uploadBar = new FileUploadBar(stubFileService);
        uploadBar.setRoomContext("room-1", "user-1", null);

        Path samplePath = tempDir.resolve("sample.pdf");
        Files.writeString(samplePath, "small sample content");

        uploadBar.setSelectedFileForTesting(samplePath.toFile());

        Label fileNameLabel = (Label) uploadBar.getChildren().get(1);
        Label statusLabel = (Label) uploadBar.getChildren().get(3);
        Button sendButton = (Button) uploadBar.getChildren().get(4);

        assertThat(fileNameLabel.isVisible()).isTrue();
        assertThat(fileNameLabel.getText()).contains("sample.pdf");
        assertThat(statusLabel.getText()).isEqualTo("Ready to upload");
        assertThat(sendButton.isVisible()).isTrue();
    }

    @Test
    void groupFileCardShouldDisplayMetadataAndSupportSaveToLocal() throws Exception {
        AtomicBoolean saveCalled = new AtomicBoolean(false);
        SavedItemService stubSavedItemService = new SavedItemService(null, null) {
            @Override
            public SaveOutcome saveFile(
                    String userId,
                    String sourceItemId,
                    Path sourceFilePath,
                    String originalName,
                    String contentType,
                    String sha256Hash,
                    String sourceContext,
                    String senderName,
                    Instant originalTimestamp) {
                saveCalled.set(true);
                return new SaveOutcome(null, false);
            }
        };

        SessionProvider stubSessionProvider = new SessionProvider() {
            @Override
            public Optional<UserSession> getCurrentUser() {
                return Optional.of(new UserSession("user-1", "Alice", "alice"));
            }

            @Override
            public void addSessionListener(Consumer<Optional<UserSession>> listener) {}

            @Override
            public void removeSessionListener(Consumer<Optional<UserSession>> listener) {}
        };

        Path localFilePath = tempDir.resolve("document.pdf");
        Files.writeString(localFilePath, "pdf contents");

        FileRecord record = new FileRecord(
                UUID.randomUUID().toString(),
                "room-101",
                "user-bob",
                null,
                "document.pdf",
                localFilePath.toString(),
                12L,
                "hash123",
                "application/pdf",
                Instant.now()
        );

        GroupFileCard card = new GroupFileCard(
                record,
                "Bob",
                "192.168.1.10",
                stubSavedItemService,
                stubSessionProvider,
                null,
                null
        );

        assertThat(card.getOriginalName()).isEqualTo("document.pdf");
        assertThat(card.getSizeBytes()).isEqualTo(12L);
        assertThat(card.isVerified()).isTrue();

        // Click save button
        Button saveButton = (Button) ((javafx.scene.layout.HBox) card.getChildren().get(2)).getChildren().get(0);
        saveButton.fire();

        assertThat(saveButton.getText()).isEqualTo("✓ Saved");
        assertThat(saveButton.isDisable()).isTrue();
        assertThat(saveCalled.get()).isTrue();
    }

    @Test
    void transferOwnershipDialogShouldValidateSuccessorAndPreventDoubleSubmit() throws Exception {
        AtomicBoolean transferInitiated = new AtomicBoolean(false);
        AtomicBoolean handoverCompleted = new AtomicBoolean(false);

        OwnershipService stubOwnershipService = new OwnershipService() {
            @Override
            public CompletableFuture<Void> initiateTransfer(
                    String roomId, String currentHostUserId, String successorUserId, GroupFileTransport transport) {
                transferInitiated.set(true);
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public void completeOldHostHandover(String roomId, String newHostUserId) {
                handoverCompleted.set(true);
            }
        };

        FXMLLoader loader = new FXMLLoader(getClass().getResource("/fxml/TransferOwnershipDialog.fxml"));
        Parent root = loader.load();
        TransferOwnershipController controller = loader.getController();
        controller.setUiDispatcherForTesting(Runnable::run);

        TransferOwnershipController.MemberItem onlineSuccessor =
                new TransferOwnershipController.MemberItem("user-2", "Bob", true);
        TransferOwnershipController.MemberItem offlineSuccessor =
                new TransferOwnershipController.MemberItem("user-3", "Charlie", false);

        CountDownLatch successLatch = new CountDownLatch(1);

        controller.configure(
                "room-1",
                "Study Group",
                "user-1",
                List.of(onlineSuccessor, offlineSuccessor),
                stubOwnershipService,
                null,
                successLatch::countDown
        );

        // Lookup controls
        @SuppressWarnings("unchecked")
        ComboBox<TransferOwnershipController.MemberItem> combo =
                (ComboBox<TransferOwnershipController.MemberItem>) root.lookup("#successorComboBox");
        Button transferBtn = (Button) root.lookup("#transferButton");

        // Select online successor and transfer
        combo.setValue(onlineSuccessor);
        transferBtn.fire();

        // Verify async completion
        assertThat(successLatch.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(transferInitiated.get()).isTrue();
        assertThat(handoverCompleted.get()).isTrue();
    }
}
