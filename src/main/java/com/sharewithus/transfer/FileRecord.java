package com.sharewithus.transfer;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * H2 / JPA Entity representing a file transferred across the network.
 * For group files (Member 3 scope), {@code recipient_id} is null.
 * For private files (Member 4 scope), {@code recipient_id} is non-null.
 */
@Entity
@Table(name = "file_records")
public class FileRecord {

    @Id
    @Column(name = "id", length = 36, nullable = false)
    private String id;

    @Column(name = "room_id")
    private String roomId;

    @Column(name = "sender_id", nullable = false)
    private String senderId;

    @Column(name = "recipient_id")
    private String recipientId;

    @Column(name = "original_name", nullable = false)
    private String originalName;

    @Column(name = "stored_path", nullable = false)
    private String storedPath;

    @Column(name = "size_bytes", nullable = false)
    private long sizeBytes;

    @Column(name = "sha256_hash", nullable = false, length = 64)
    private String sha256Hash;

    @Column(name = "content_type")
    private String contentType;

    @Column(name = "uploaded_at", nullable = false)
    private Instant uploadedAt;

    public FileRecord() {
    }

    public FileRecord(
            String id,
            String roomId,
            String senderId,
            String recipientId,
            String originalName,
            String storedPath,
            long sizeBytes,
            String sha256Hash,
            String contentType,
            Instant uploadedAt
    ) {
        this.id = id != null ? id : UUID.randomUUID().toString();
        this.roomId = roomId;
        this.senderId = Objects.requireNonNull(senderId, "senderId must not be null");
        this.recipientId = recipientId;
        this.originalName = Objects.requireNonNull(originalName, "originalName must not be null");
        this.storedPath = Objects.requireNonNull(storedPath, "storedPath must not be null");
        this.sizeBytes = sizeBytes;
        this.sha256Hash = Objects.requireNonNull(sha256Hash, "sha256Hash must not be null");
        this.contentType = contentType;
        this.uploadedAt = uploadedAt != null ? uploadedAt : Instant.now();
    }

    /**
     * Factory constructor for group files where recipientId is null.
     */
    public static FileRecord forGroup(
            String roomId,
            String senderId,
            String originalName,
            String storedPath,
            long sizeBytes,
            String sha256Hash,
            String contentType
    ) {
        return new FileRecord(
                UUID.randomUUID().toString(),
                roomId,
                senderId,
                null,
                originalName,
                storedPath,
                sizeBytes,
                sha256Hash,
                contentType,
                Instant.now()
        );
    }

    public boolean isGroupFile() {
        return recipientId == null;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getRoomId() {
        return roomId;
    }

    public void setRoomId(String roomId) {
        this.roomId = roomId;
    }

    public String getSenderId() {
        return senderId;
    }

    public void setSenderId(String senderId) {
        this.senderId = senderId;
    }

    public String getRecipientId() {
        return recipientId;
    }

    public void setRecipientId(String recipientId) {
        this.recipientId = recipientId;
    }

    public String getOriginalName() {
        return originalName;
    }

    public void setOriginalName(String originalName) {
        this.originalName = originalName;
    }

    public String getStoredPath() {
        return storedPath;
    }

    public void setStoredPath(String storedPath) {
        this.storedPath = storedPath;
    }

    public long getSizeBytes() {
        return sizeBytes;
    }

    public void setSizeBytes(long sizeBytes) {
        this.sizeBytes = sizeBytes;
    }

    public String getSha256Hash() {
        return sha256Hash;
    }

    public void setSha256Hash(String sha256Hash) {
        this.sha256Hash = sha256Hash;
    }

    public String getContentType() {
        return contentType;
    }

    public void setContentType(String contentType) {
        this.contentType = contentType;
    }

    public Instant getUploadedAt() {
        return uploadedAt;
    }

    public void setUploadedAt(Instant uploadedAt) {
        this.uploadedAt = uploadedAt;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof FileRecord that)) return false;
        return Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id);
    }

    @Override
    public String toString() {
        return "FileRecord{" +
                "id='" + id + '\'' +
                ", roomId='" + roomId + '\'' +
                ", senderId='" + senderId + '\'' +
                ", recipientId='" + recipientId + '\'' +
                ", originalName='" + originalName + '\'' +
                ", storedPath='" + storedPath + '\'' +
                ", sizeBytes=" + sizeBytes +
                ", sha256Hash='" + sha256Hash + '\'' +
                ", uploadedAt=" + uploadedAt +
                '}';
    }
}
