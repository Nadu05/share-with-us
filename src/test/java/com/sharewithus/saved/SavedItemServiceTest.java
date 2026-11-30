package com.sharewithus.saved;

import com.sharewithus.common.DownloadFileDescriptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * M5-07 acceptance: snapshot isolation, per-user dedup, metrics, export, and removal.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:saved_item_service_test;DB_CLOSE_DELAY=-1"
})
class SavedItemServiceTest {

    @Autowired
    private SavedItemService savedItemService;

    @Autowired
    private SavedItemRepository savedItemRepository;

    @Autowired
    private com.sharewithus.config.AppProperties appProperties;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        appProperties.getSaved().setDir(tempDir.resolve("saved").toString());
        savedItemRepository.deleteAll();
    }

    @Test
    void fileSnapshotSurvivesSourceDeletion() throws IOException {
        Path source = tempDir.resolve("notes.txt");
        Files.write(source, "remember this".getBytes(StandardCharsets.UTF_8));

        SaveOutcome outcome = savedItemService.saveFile(
                "user-1", "src-1", source, "notes.txt", "text/plain",
                "hash-1", "Study Group", "Alice", Instant.now());
        assertThat(outcome.alreadySaved()).isFalse();

        // Simulate Member 3's 7-day cleanup deleting the original from ./data/files.
        Files.delete(source);

        Optional<DownloadFileDescriptor> resolved = savedItemService.resolveSavedFile(outcome.item().getId());
        assertThat(resolved).isPresent();
        assertThat(resolved.get().originalName()).isEqualTo("notes.txt");
        assertThat(Files.readString(Path.of(resolved.get().storedPath())))
                .isEqualTo("remember this");
    }

    @Test
    void deduplicatesByUserAndSourceItemId() throws IOException {
        Path source = tempDir.resolve("a.bin");
        Files.write(source, new byte[]{1, 2, 3});

        SaveOutcome first = savedItemService.saveFile(
                "user-1", "dup-1", source, "a.bin", null, null, "ctx", "Bob", Instant.now());
        SaveOutcome second = savedItemService.saveFile(
                "user-1", "dup-1", source, "a.bin", null, null, "ctx", "Bob", Instant.now());

        assertThat(second.alreadySaved()).isTrue();
        assertThat(second.item().getId()).isEqualTo(first.item().getId());
        assertThat(savedItemRepository.count()).isEqualTo(1);

        // Same sourceItemId under a different user is a separate snapshot.
        SaveOutcome otherUser = savedItemService.saveFile(
                "user-2", "dup-1", source, "a.bin", null, null, "ctx", "Bob", Instant.now());
        assertThat(otherUser.alreadySaved()).isFalse();
        assertThat(savedItemRepository.count()).isEqualTo(2);
    }

    @Test
    void privateReceivedEmptyFileSnapshotStoresPrivateMetadata() throws IOException {
        Path source = Files.createFile(tempDir.resolve("empty-private.bin"));
        String emptySha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

        SaveOutcome outcome = savedItemService.saveFile(
                "user-1", "private-transfer-1", source, "empty-private.bin",
                null, emptySha256, "Private Chat", "Unverified peer", Instant.now());

        assertThat(outcome.alreadySaved()).isFalse();
        assertThat(outcome.item().getType()).isEqualTo(SavedItem.SavedItemType.FILE);
        assertThat(outcome.item().getUserId()).isEqualTo("user-1");
        assertThat(outcome.item().getSourceItemId()).isEqualTo("private-transfer-1");
        assertThat(outcome.item().getSourceContext()).isEqualTo("Private Chat");
        assertThat(outcome.item().getSenderName()).isEqualTo("Unverified peer");
        assertThat(outcome.item().getSha256Hash()).isEqualTo(emptySha256);
        assertThat(Files.size(Path.of(outcome.item().getSnapshotFilePath()))).isZero();
    }

    @Test
    void persistenceFailureRemovesCopiedSnapshot() throws IOException {
        Path source = tempDir.resolve("failed-save.bin");
        Files.write(source, new byte[]{1, 2, 3});
        SavedItemRepository failingRepository = mock(SavedItemRepository.class);
        when(failingRepository.findByUserIdAndSourceItemId("user-1", "source-failure"))
                .thenReturn(Optional.empty());
        when(failingRepository.save(any(SavedItem.class)))
                .thenThrow(new IllegalStateException("database unavailable"));
        SavedItemService service = new SavedItemService(failingRepository, appProperties);

        assertThatThrownBy(() -> service.saveFile(
                "user-1", "source-failure", source, "failed-save.bin",
                null, null, "Private Chat", "Unverified peer", Instant.now()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("database unavailable");

        try (java.util.stream.Stream<Path> savedFiles = Files.list(Path.of(appProperties.getSaved().getDir()))) {
            assertThat(savedFiles).isEmpty();
        }
    }

    @Test
    void messageSnapshotsDedupAndStoreContent() {
        SaveOutcome first = savedItemService.saveMessage(
                "user-1", "msg-1", "Hello team", "Full message body here",
                "Study Group", "Alice", Instant.now());
        SaveOutcome second = savedItemService.saveMessage(
                "user-1", "msg-1", null, "Full message body here",
                "Study Group", "Alice", Instant.now());

        assertThat(first.item().getType()).isEqualTo(SavedItem.SavedItemType.MESSAGE);
        assertThat(first.item().getSnapshotContent()).isEqualTo("Full message body here");
        assertThat(second.alreadySaved()).isTrue();
        assertThat(second.item().getId()).isEqualTo(first.item().getId());
    }

    @Test
    void itemsAreIsolatedPerUser() throws IOException {
        Path source = tempDir.resolve("priv.txt");
        Files.write(source, "secret".getBytes(StandardCharsets.UTF_8));
        SaveOutcome mine = savedItemService.saveFile(
                "user-1", "priv-1", source, "priv.txt", null, null, "ctx", "A", Instant.now());

        assertThat(savedItemService.listForUser("user-2", null, null)).isEmpty();
        assertThatThrownBy(() -> savedItemService.removeItem("user-2", mine.item().getId()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(savedItemRepository.findById(mine.item().getId())).isPresent();
    }

    @Test
    void listForUserFiltersByTypeAndSearch() throws IOException {
        Path source = tempDir.resolve("report.pdf");
        Files.write(source, "%PDF".getBytes(StandardCharsets.UTF_8));
        savedItemService.saveFile("user-1", "f-1", source, "quarterly-report.pdf",
                "application/pdf", null, "Finance", "Carol", Instant.now());
        savedItemService.saveMessage("user-1", "m-1", "Lunch plans",
                "Who wants pizza at noon?", "Direct Chat • dave", "Dave", Instant.now());

        assertThat(savedItemService.listForUser("user-1", null, null)).hasSize(2);
        assertThat(savedItemService.listForUser("user-1", SavedItem.SavedItemType.FILE, null))
                .hasSize(1)
                .allSatisfy(i -> assertThat(i.getType()).isEqualTo(SavedItem.SavedItemType.FILE));
        assertThat(savedItemService.listForUser("user-1", null, "pizza"))
                .hasSize(1)
                .allSatisfy(i -> assertThat(i.getTitle()).isEqualTo("Lunch plans"));
        assertThat(savedItemService.listForUser("user-1", SavedItem.SavedItemType.FILE, "pizza"))
                .isEmpty();
    }

    @Test
    void metricsReflectCountsAndStorage() throws IOException {
        Path source = tempDir.resolve("big.bin");
        Files.write(source, new byte[2048]);
        savedItemService.saveFile("user-1", "m-1", source, "big.bin", null, null, "ctx", "A", Instant.now());
        savedItemService.saveMessage("user-1", "m-2", "hi", "hello", "ctx", "A", Instant.now());
        savedItemService.saveMessage("user-1", "m-3", "yo", "hey", "ctx", "A", Instant.now());

        SavedMetrics metrics = savedItemService.getMetrics("user-1");
        assertThat(metrics.messageCount()).isEqualTo(2);
        assertThat(metrics.fileCount()).isEqualTo(1);
        assertThat(metrics.totalStorageBytes()).isEqualTo(2048);
    }

    @Test
    void exportSelectionWritesFilesAndMessageTranscripts() throws IOException {
        Path source = tempDir.resolve("doc.pdf");
        Files.write(source, "%PDF-data".getBytes(StandardCharsets.UTF_8));
        SaveOutcome file = savedItemService.saveFile(
                "user-1", "e-1", source, "doc.pdf", "application/pdf", null, "ctx", "A", Instant.now());
        SaveOutcome msg = savedItemService.saveMessage(
                "user-1", "e-2", "Notes", "transcript body", "ctx", "A", Instant.now());

        Path exportDir = tempDir.resolve("export");
        int exported = savedItemService.exportSelection(
                "user-1", List.of(file.item().getId(), msg.item().getId()), exportDir);

        assertThat(exported).isEqualTo(2);
        assertThat(Files.readString(exportDir.resolve("doc.pdf"))).isEqualTo("%PDF-data");
        assertThat(Files.readString(exportDir.resolve("Notes.txt"))).contains("transcript body");
    }

    @Test
    void removeItemDeletesRowAndSnapshotFile() throws IOException {
        Path source = tempDir.resolve("del.bin");
        Files.write(source, "x".getBytes(StandardCharsets.UTF_8));
        SaveOutcome outcome = savedItemService.saveFile(
                "user-1", "r-1", source, "del.bin", null, null, "ctx", "A", Instant.now());

        String snapshotPath = savedItemService.resolveSavedFile(outcome.item().getId())
                .map(DownloadFileDescriptor::storedPath)
                .orElseThrow();
        assertThat(Files.exists(Path.of(snapshotPath))).isTrue();

        savedItemService.removeItem("user-1", outcome.item().getId());

        assertThat(savedItemRepository.findById(outcome.item().getId())).isEmpty();
        assertThat(Files.exists(Path.of(snapshotPath))).isFalse();
    }
}
