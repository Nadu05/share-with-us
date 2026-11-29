package com.sharewithus.transfer;

import com.sharewithus.config.AppProperties;
import com.sharewithus.discovery.DiscoveryService;
import com.sharewithus.discovery.model.HostedRoomInfo;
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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest
class RetentionCleanupJobTest {

    @Autowired
    private FileRecordRepository fileRecordRepository;

    @Autowired
    private AppProperties appProperties;

    @TempDir
    Path tempStorageDir;

    private FileStorageService fileStorageService;
    private DiscoveryService discoveryService;
    private GroupFileService groupFileService;
    private RetentionCleanupJob retentionCleanupJob;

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
        groupFileService = mock(GroupFileService.class);

        retentionCleanupJob = new RetentionCleanupJob(
                fileRecordRepository,
                fileStorageService,
                appProperties,
                discoveryService,
                groupFileService,
                fixedClock
        );
    }

    @AfterEach
    void tearDown() {
        fileRecordRepository.deleteAll();
    }

    @Test
    void shouldDeleteExpiredGroupFilesAndDiskFilesForHostedRooms() throws IOException {
        String hostedRoomId = "room-hosted-1";
        when(discoveryService.getHostedRooms()).thenReturn(List.of(
                new HostedRoomInfo(hostedRoomId, "Study Group", 3, 20)
        ));

        // Create expired physical file (> 7 days old, e.g. 8 days)
        Path expiredFilePath = tempStorageDir.resolve("expired.dat");
        Files.writeString(expiredFilePath, "expired file content");
        Instant expiredTime = baseTime.minus(8, ChronoUnit.DAYS);

        FileRecord expiredRecord = new FileRecord(
                UUID.randomUUID().toString(),
                hostedRoomId,
                "user-alice",
                null, // group file
                "expired.dat",
                expiredFilePath.toString(),
                Files.size(expiredFilePath),
                "hash-expired",
                "application/octet-stream",
                expiredTime
        );

        // Create recent physical file (< 7 days old, e.g. 2 days)
        Path recentFilePath = tempStorageDir.resolve("recent.dat");
        Files.writeString(recentFilePath, "recent file content");
        Instant recentTime = baseTime.minus(2, ChronoUnit.DAYS);

        FileRecord recentRecord = new FileRecord(
                UUID.randomUUID().toString(),
                hostedRoomId,
                "user-bob",
                null,
                "recent.dat",
                recentFilePath.toString(),
                Files.size(recentFilePath),
                "hash-recent",
                "application/octet-stream",
                recentTime
        );

        fileRecordRepository.saveAll(List.of(expiredRecord, recentRecord));

        // Run cleanup
        RetentionCleanupJob.RetentionCleanupResult result = retentionCleanupJob.runDailyCleanup();

        assertThat(result.hostedRoomsEvaluated()).isEqualTo(1);
        assertThat(result.filesDeleted()).isEqualTo(1);
        assertThat(result.filesSkippedActive()).isEqualTo(0);

        // Expired record deleted from DB and disk
        assertThat(fileRecordRepository.findById(expiredRecord.getId())).isEmpty();
        assertThat(Files.exists(expiredFilePath)).isFalse();

        // Recent record preserved in DB and disk
        assertThat(fileRecordRepository.findById(recentRecord.getId())).isPresent();
        assertThat(Files.exists(recentFilePath)).isTrue();
    }

    @Test
    void shouldPreservePrivateFilesAndOtherRoomsData() throws IOException {
        String hostedRoomId = "room-mine";
        String otherRoomId = "room-other";

        when(discoveryService.getHostedRooms()).thenReturn(List.of(
                new HostedRoomInfo(hostedRoomId, "My Room", 2, 20)
        ));

        Instant tenDaysAgo = baseTime.minus(10, ChronoUnit.DAYS);

        // 1. Private file in hosted room (recipient_id != null)
        Path privatePath = tempStorageDir.resolve("private.dat");
        Files.writeString(privatePath, "secret");
        FileRecord privateRecord = new FileRecord(
                UUID.randomUUID().toString(),
                hostedRoomId,
                "user-alice",
                "user-bob", // private!
                "private.dat",
                privatePath.toString(),
                6L,
                "hash-private",
                "text/plain",
                tenDaysAgo
        );

        // 2. Group file in another unhosted room
        Path otherRoomPath = tempStorageDir.resolve("other_room.dat");
        Files.writeString(otherRoomPath, "other room content");
        FileRecord otherRoomRecord = new FileRecord(
                UUID.randomUUID().toString(),
                otherRoomId, // not hosted on this device!
                "user-charlie",
                null,
                "other_room.dat",
                otherRoomPath.toString(),
                18L,
                "hash-other",
                "text/plain",
                tenDaysAgo
        );

        fileRecordRepository.saveAll(List.of(privateRecord, otherRoomRecord));

        retentionCleanupJob.runDailyCleanup();

        // Both must be preserved!
        assertThat(fileRecordRepository.findById(privateRecord.getId())).isPresent();
        assertThat(Files.exists(privatePath)).isTrue();

        assertThat(fileRecordRepository.findById(otherRoomRecord.getId())).isPresent();
        assertThat(Files.exists(otherRoomPath)).isTrue();
    }

    @Test
    void shouldCoordinateWithActiveOwnershipMigration() throws IOException {
        String migratingRoomId = "room-migrating";
        when(discoveryService.getHostedRooms()).thenReturn(List.of(
                new HostedRoomInfo(migratingRoomId, "Migrating Room", 4, 20)
        ));

        // Mark room as migrating
        retentionCleanupJob.setMigrationActiveChecker(roomId -> migratingRoomId.equals(roomId));

        Path path = tempStorageDir.resolve("migrating_file.dat");
        Files.writeString(path, "in-transit data");
        Instant oldTime = baseTime.minus(15, ChronoUnit.DAYS);

        FileRecord record = new FileRecord(
                UUID.randomUUID().toString(),
                migratingRoomId,
                "user-migrator",
                null,
                "migrating_file.dat",
                path.toString(),
                15L,
                "hash-migrating",
                "text/plain",
                oldTime
        );
        fileRecordRepository.save(record);

        RetentionCleanupJob.RetentionCleanupResult result = retentionCleanupJob.runDailyCleanup();

        // Skipped because migration is active
        assertThat(result.filesDeleted()).isZero();
        assertThat(fileRecordRepository.findById(record.getId())).isPresent();
        assertThat(Files.exists(path)).isTrue();
    }

    @Test
    void shouldHandleMissingFilesAndBeIdempotentOnRepeatedRuns() {
        String hostedRoomId = "room-idempotent";
        retentionCleanupJob.setHostedRoomsProvider(() -> Set.of(hostedRoomId));

        // DB record pointing to non-existent disk file
        FileRecord ghostRecord = new FileRecord(
                UUID.randomUUID().toString(),
                hostedRoomId,
                "user-ghost",
                null,
                "ghost.txt",
                tempStorageDir.resolve("non_existent_file.txt").toString(),
                10L,
                "hash-ghost",
                "text/plain",
                baseTime.minus(12, ChronoUnit.DAYS)
        );
        fileRecordRepository.save(ghostRecord);

        // Run 1: cleans DB record cleanly without throwing
        RetentionCleanupJob.RetentionCleanupResult run1 = retentionCleanupJob.runDailyCleanup();
        assertThat(run1.filesDeleted()).isEqualTo(1);
        assertThat(fileRecordRepository.findById(ghostRecord.getId())).isEmpty();

        // Run 2: idempotent, 0 deleted
        RetentionCleanupJob.RetentionCleanupResult run2 = retentionCleanupJob.runDailyCleanup();
        assertThat(run2.filesDeleted()).isZero();
    }
}
