package com.sharewithus.transfer;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Spring Data JPA repository for FileRecord entities in H2.
 */
@Repository
public interface FileRecordRepository extends JpaRepository<FileRecord, String> {

    /**
     * Find all group file records for a room (recipient_id is null).
     */
    List<FileRecord> findByRoomIdAndRecipientIdIsNullOrderByUploadedAtAsc(String roomId);

    /**
     * Find all files in a room (both group and private).
     */
    List<FileRecord> findByRoomIdOrderByUploadedAtAsc(String roomId);

    /**
     * Find a specific group file by ID.
     */
    Optional<FileRecord> findByIdAndRecipientIdIsNull(String id);

    /**
     * Find group files uploaded before the cutoff timestamp (used by 7-day retention cleanup).
     */
    List<FileRecord> findByUploadedAtBeforeAndRecipientIdIsNull(Instant cutoff);

    /**
     * Find group files for a specific room uploaded before the cutoff timestamp.
     */
    List<FileRecord> findByRoomIdAndUploadedAtBeforeAndRecipientIdIsNull(String roomId, Instant cutoff);

    /**
     * Find group files uploaded within the last 7 days for a room (used by ownership migration snapshot).
     */
    List<FileRecord> findByUploadedAtAfterAndRoomIdAndRecipientIdIsNull(Instant since, String roomId);
}
