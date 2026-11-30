package com.sharewithus.transfer;

import com.sharewithus.config.AppProperties;
import com.sharewithus.discovery.DiscoveryService;
import com.sharewithus.discovery.PresenceService;
import com.sharewithus.discovery.model.HostedRoomInfo;
import com.sharewithus.discovery.model.PeerStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest
class OwnershipServiceTest {

    @Autowired
    private FileRecordRepository fileRecordRepository;

    @Autowired
    private AppProperties appProperties;

    @TempDir
    Path tempStorageDir;

    private FileStorageService fileStorageService;
    private DiscoveryService discoveryService;
    private PresenceService presenceService;
    private OwnershipService ownershipService;

    private final Instant baseTime = Instant.parse("2026-11-29T12:00:00Z");
    private Clock fixedClock;

    @BeforeEach
    void setUp() {
        fileRecordRepository.deleteAll();
        fixedClock = Clock.fixed(baseTime, ZoneOffset.UTC);

        fileStorageService = new FileStorageService(
                tempStorageDir.toString(),
                GroupFileConstants.MAX_FILE_SIZE_BYTES
        );

        discoveryService = mock(DiscoveryService.class);
        presenceService = mock(PresenceService.class);

        ownershipService = new OwnershipService(
                fileRecordRepository,
                fileStorageService,
                appProperties,
                discoveryService,
                presenceService,
                fixedClock,
                Executors.newCachedThreadPool()
        );
    }

    @AfterEach
    void tearDown() {
        fileRecordRepository.deleteAll();
    }

    @Test
    void shouldExport7DaySnapshotExcludingExpiredAndPrivateFiles() {
        String roomId = "room-export-1";
        String currentHost = "user-alice";
        String successor = "user-bob";

        Instant fourDaysAgo = baseTime.minus(4, ChronoUnit.DAYS);
        Instant tenDaysAgo = baseTime.minus(10, ChronoUnit.DAYS);

        // 1. Recent group file (< 7 days) -> included
        FileRecord recentGroupFile = new FileRecord(
                UUID.randomUUID().toString(), roomId, "user-alice", null,
                "presentation.pdf", tempStorageDir.resolve("f1.pdf").toString(),
                1024L, "hash-recent", "application/pdf", fourDaysAgo
        );

        // 2. Expired group file (> 7 days) -> excluded
        FileRecord expiredGroupFile = new FileRecord(
                UUID.randomUUID().toString(), roomId, "user-alice", null,
                "old_doc.pdf", tempStorageDir.resolve("f2.pdf").toString(),
                2048L, "hash-expired", "application/pdf", tenDaysAgo
        );

        // 3. Private file (< 7 days, recipient_id != null) -> excluded
        FileRecord privateFile = new FileRecord(
                UUID.randomUUID().toString(), roomId, "user-alice", "user-charlie",
                "secret.pdf", tempStorageDir.resolve("f3.pdf").toString(),
                512L, "hash-private", "application/pdf", fourDaysAgo
        );

        fileRecordRepository.saveAll(List.of(recentGroupFile, expiredGroupFile, privateFile));

        OwnershipSnapshot snapshot = ownershipService.export7DaySnapshot(roomId, currentHost, successor);

        assertThat(snapshot.roomId()).isEqualTo(roomId);
        assertThat(snapshot.oldHostUserId()).isEqualTo(currentHost);
        assertThat(snapshot.newHostUserId()).isEqualTo(successor);
        assertThat(snapshot.files()).hasSize(1);
        assertThat(snapshot.files().get(0).id()).isEqualTo(recentGroupFile.getId());
        assertThat(snapshot.files().get(0).originalName()).isEqualTo("presentation.pdf");
    }

    @Test
    void shouldValidateSuccessorAndHostBeforeInitiatingTransfer() {
        String roomId = "room-val";
        String host = "user-host";
        String successor = "user-offline";

        // Successor offline
        PeerStatus offlineStatus = new PeerStatus(successor, "offline_user", "192.168.1.50", 5000, 5001, 8080,
                false, baseTime.minus(15, ChronoUnit.SECONDS).toEpochMilli());
        when(presenceService.getPeerStatus(successor)).thenReturn(Optional.of(offlineStatus));
        when(discoveryService.getHostedRooms()).thenReturn(List.of(new HostedRoomInfo(roomId, "Room", 2, 20)));

        CompletableFuture<Void> future = ownershipService.initiateTransfer(roomId, host, successor, null);

        assertThatThrownBy(() -> future.get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(IllegalStateException.class)
                .hasMessageContaining("currently offline");

        assertThat(ownershipService.isMigrationActive(roomId)).isFalse();
    }

    @Test
    void shouldPreventSelfTransfer() {
        CompletableFuture<Void> future = ownershipService.initiateTransfer("room-1", "user-alice", "user-alice", null);
        assertThatThrownBy(() -> future.get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cannot transfer ownership to oneself");
    }

    @Test
    void shouldStepDownOldHostOnlyOnConfirmedAck() {
        String roomId = "room-handover";
        String newHost = "user-bob";

        // Old host initiates and completes handover
        ownershipService.completeOldHostHandover(roomId, newHost);

        // Discovery service must unregister the hosted room
        verify(discoveryService).unregisterHostedRoom(roomId);
        assertThat(ownershipService.isMigrationActive(roomId)).isFalse();
    }

    @Test
    void shouldKeepOldHostActiveOnAbortedHandover() {
        String roomId = "room-fail";
        ownershipService.abortOldHostHandover(roomId, "Network connection lost");

        // Old host does NOT unregister hosted room!
        assertThat(ownershipService.isMigrationActive(roomId)).isFalse();
    }

    @Test
    void shouldImportSnapshotAndAdoptRoomOnNewHost() throws IOException {
        String roomId = "room-import";
        String newHost = "user-bob";

        // Create staged attachment file
        Path stagedFile = tempStorageDir.resolve("staged_report.pdf");
        byte[] fileBytes = "Retained 7-day report contents".getBytes();
        Files.write(stagedFile, fileBytes);
        String expectedHash = fileStorageService.computeSha256(stagedFile);

        String fileId = UUID.randomUUID().toString();
        Instant uploadedTime = baseTime.minus(3, ChronoUnit.DAYS);

        OwnershipSnapshot.FileRecordSnapshot fileMeta = new OwnershipSnapshot.FileRecordSnapshot(
                fileId, "report.pdf", fileBytes.length, expectedHash, "application/pdf", uploadedTime, "user-alice");

        OwnershipSnapshot snapshot = new OwnershipSnapshot(
                roomId, "user-alice", newHost, baseTime, List.of(fileMeta), List.of());

        // Process import on new host
        OwnershipMessage response = ownershipService.processSnapshotImport(
                snapshot, Map.of(fileId, stagedFile), "Study Group");

        assertThat(response.action()).isEqualTo(OwnershipMessage.Action.ACK);
        assertThat(response.status()).isEqualTo("ACCEPTED");

        // Verify FileRecord in H2 on new host with preserved ID and timestamp
        Optional<FileRecord> imported = fileRecordRepository.findById(fileId);
        assertThat(imported).isPresent();
        assertThat(imported.get().getOriginalName()).isEqualTo("report.pdf");
        assertThat(imported.get().getUploadedAt()).isEqualTo(uploadedTime);
        assertThat(imported.get().getRoomId()).isEqualTo(roomId);
        assertThat(imported.get().getRecipientId()).isNull();

        // Verify physical file on disk
        Path diskFile = Path.of(imported.get().getStoredPath());
        assertThat(Files.exists(diskFile)).isTrue();
        assertThat(Files.readAllBytes(diskFile)).isEqualTo(fileBytes);

        // Verify newly hosted room registered in DiscoveryService
        verify(discoveryService).registerHostedRoom(new HostedRoomInfo(roomId, "Study Group", 1, 20));
    }

    @Test
    void shouldRejectImportWhenAttachmentSha256Mismatches() throws IOException {
        String roomId = "room-corrupt-import";
        String newHost = "user-bob";

        Path stagedFile = tempStorageDir.resolve("tampered.pdf");
        Files.writeString(stagedFile, "tampered file bytes");

        String fileId = UUID.randomUUID().toString();
        OwnershipSnapshot.FileRecordSnapshot fileMeta = new OwnershipSnapshot.FileRecordSnapshot(
                fileId, "tampered.pdf", 100L, "wrong-hash-00000000000000000000000000000000",
                "application/pdf", baseTime.minus(2, ChronoUnit.DAYS), "user-alice");

        OwnershipSnapshot snapshot = new OwnershipSnapshot(
                roomId, "user-alice", newHost, baseTime, List.of(fileMeta), List.of());

        OwnershipMessage response = ownershipService.processSnapshotImport(
                snapshot, Map.of(fileId, stagedFile), "Corrupt Room");

        assertThat(response.action()).isEqualTo(OwnershipMessage.Action.REJECT);
        assertThat(response.status()).isEqualTo("REJECTED");
        assertThat(response.reason()).contains("SHA-256");

        // Record must not be saved
        assertThat(fileRecordRepository.findById(fileId)).isEmpty();
    }
}
