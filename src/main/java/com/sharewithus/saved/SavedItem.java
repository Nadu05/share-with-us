package com.sharewithus.saved;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * Independent local snapshot of a visible message or file, unaffected by host 7-day cleanup.
 */
@Entity
@Table(name = "saved_items", indexes = {
        @Index(name = "idx_saved_items_user", columnList = "user_id"),
        @Index(name = "idx_saved_items_user_source", columnList = "user_id,source_item_id")
})
public class SavedItem {

    public enum SavedItemType {
        MESSAGE,
        FILE
    }

    @Id
    @Column(length = 36, nullable = false, updatable = false)
    private String id;

    @Column(name = "user_id", nullable = false, length = 36)
    private String userId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private SavedItemType type;

    @Column(name = "source_item_id", length = 128)
    private String sourceItemId;

    @Column(nullable = false, length = 255)
    private String title;

    @Lob
    @Column(name = "snapshot_content")
    private String snapshotContent;

    @Column(name = "snapshot_file_path", length = 512)
    private String snapshotFilePath;

    @Column(name = "original_name", length = 255)
    private String originalName;

    @Column(name = "content_type", length = 128)
    private String contentType;

    @Column(name = "size_bytes", nullable = false)
    private long sizeBytes;

    @Column(name = "sha256_hash", length = 128)
    private String sha256Hash;

    @Column(name = "source_context", nullable = false, length = 128)
    private String sourceContext;

    @Column(name = "sender_name", nullable = false, length = 64)
    private String senderName;

    @Column(name = "original_timestamp", nullable = false)
    private Instant originalTimestamp;

    @Column(name = "saved_at", nullable = false)
    private Instant savedAt;

    protected SavedItem() {
    }

    public static SavedItem messageSnapshot(
            String userId,
            String sourceItemId,
            String title,
            String content,
            long sizeBytes,
            String sourceContext,
            String senderName,
            Instant originalTimestamp) {
        SavedItem item = new SavedItem();
        item.id = UUID.randomUUID().toString();
        item.userId = userId;
        item.type = SavedItemType.MESSAGE;
        item.sourceItemId = sourceItemId;
        item.title = title;
        item.snapshotContent = content;
        item.sizeBytes = sizeBytes;
        item.sourceContext = sourceContext;
        item.senderName = senderName;
        item.originalTimestamp = originalTimestamp;
        item.savedAt = Instant.now();
        return item;
    }

    public static SavedItem fileSnapshot(
            String userId,
            String sourceItemId,
            String originalName,
            String snapshotFilePath,
            String contentType,
            long sizeBytes,
            String sha256Hash,
            String sourceContext,
            String senderName,
            Instant originalTimestamp) {
        SavedItem item = new SavedItem();
        item.id = UUID.randomUUID().toString();
        item.userId = userId;
        item.type = SavedItemType.FILE;
        item.sourceItemId = sourceItemId;
        item.title = originalName;
        item.snapshotFilePath = snapshotFilePath;
        item.originalName = originalName;
        item.contentType = contentType;
        item.sizeBytes = sizeBytes;
        item.sha256Hash = sha256Hash;
        item.sourceContext = sourceContext;
        item.senderName = senderName;
        item.originalTimestamp = originalTimestamp;
        item.savedAt = Instant.now();
        return item;
    }

    public String getId() { return id; }
    public String getUserId() { return userId; }
    public SavedItemType getType() { return type; }
    public String getSourceItemId() { return sourceItemId; }
    public String getTitle() { return title; }
    public String getSnapshotContent() { return snapshotContent; }
    public String getSnapshotFilePath() { return snapshotFilePath; }
    public String getOriginalName() { return originalName; }
    public String getContentType() { return contentType; }
    public long getSizeBytes() { return sizeBytes; }
    public String getSha256Hash() { return sha256Hash; }
    public String getSourceContext() { return sourceContext; }
    public String getSenderName() { return senderName; }
    public Instant getOriginalTimestamp() { return originalTimestamp; }
    public Instant getSavedAt() { return savedAt; }
}
