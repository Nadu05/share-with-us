package com.sharewithus.transfer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Transactional
class FileRecordRepositoryTest {

    @Autowired
    private FileRecordRepository repository;

    @BeforeEach
    void setUp() {
        repository.deleteAll();
    }

    @Test
    void shouldSaveAndQueryGroupFilesByRoom() {
        String roomId = "room-" + UUID.randomUUID();

        FileRecord groupFile1 = FileRecord.forGroup(
                roomId, "user-alice", "notes.txt", "./data/files/uuid1.txt",
                1024L, "hash1", "text/plain");

        FileRecord groupFile2 = FileRecord.forGroup(
                roomId, "user-bob", "image.png", "./data/files/uuid2.png",
                2048L, "hash2", "image/png");

        FileRecord privateFile = new FileRecord(
                UUID.randomUUID().toString(), roomId, "user-alice", "user-charlie",
                "secret.pdf", "./data/files/uuid3.pdf", 4096L, "hash3", "application/pdf", Instant.now());

        repository.saveAll(List.of(groupFile1, groupFile2, privateFile));

        List<FileRecord> groupFiles = repository.findByRoomIdAndRecipientIdIsNullOrderByUploadedAtAsc(roomId);
        assertThat(groupFiles).hasSize(2);
        assertThat(groupFiles).extracting(FileRecord::getOriginalName)
                .containsExactly("notes.txt", "image.png");

        List<FileRecord> allRoomFiles = repository.findByRoomIdOrderByUploadedAtAsc(roomId);
        assertThat(allRoomFiles).hasSize(3);

        Optional<FileRecord> foundGroup = repository.findByIdAndRecipientIdIsNull(groupFile1.getId());
        assertThat(foundGroup).isPresent();
        assertThat(foundGroup.get().getOriginalName()).isEqualTo("notes.txt");

        Optional<FileRecord> notFoundGroup = repository.findByIdAndRecipientIdIsNull(privateFile.getId());
        assertThat(notFoundGroup).isEmpty();
    }

    @Test
    void shouldQueryFilesForRetentionCleanupAndSnapshot() {
        String roomId = "room-retention";
        Instant now = Instant.now();
        Instant eightDaysAgo = now.minus(8, ChronoUnit.DAYS);
        Instant twoDaysAgo = now.minus(2, ChronoUnit.DAYS);

        FileRecord oldFile = new FileRecord(
                UUID.randomUUID().toString(), roomId, "user-old", null,
                "old.txt", "./data/files/old.txt", 100L, "hashOld", "text/plain", eightDaysAgo);

        FileRecord recentFile = new FileRecord(
                UUID.randomUUID().toString(), roomId, "user-new", null,
                "recent.txt", "./data/files/recent.txt", 200L, "hashNew", "text/plain", twoDaysAgo);

        repository.saveAll(List.of(oldFile, recentFile));

        Instant sevenDaysAgoCutoff = now.minus(7, ChronoUnit.DAYS);
        List<FileRecord> expired = repository.findByUploadedAtBeforeAndRecipientIdIsNull(sevenDaysAgoCutoff);
        assertThat(expired).hasSize(1);
        assertThat(expired.get(0).getId()).isEqualTo(oldFile.getId());

        List<FileRecord> snapshot = repository.findByUploadedAtAfterAndRoomIdAndRecipientIdIsNull(sevenDaysAgoCutoff, roomId);
        assertThat(snapshot).hasSize(1);
        assertThat(snapshot.get(0).getId()).isEqualTo(recentFile.getId());
    }
}
