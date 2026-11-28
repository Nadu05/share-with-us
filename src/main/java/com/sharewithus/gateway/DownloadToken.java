package com.sharewithus.gateway;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * Short-lived, multi-use HTTP 8080 download token persisted in H2.
 */
@Entity
@Table(name = "download_tokens")
public class DownloadToken {

    public enum TargetType {
        FILE_RECORD,
        SAVED_ITEM
    }

    @Id
    @Column(length = 36, nullable = false, updatable = false)
    private String token;

    @Enumerated(EnumType.STRING)
    @Column(name = "target_type", nullable = false, length = 24)
    private TargetType targetType;

    @Column(name = "target_id", nullable = false, length = 64)
    private String targetId;

    @Column(name = "created_by_user_id", nullable = false, length = 36)
    private String createdByUserId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    protected DownloadToken() {
    }

    public DownloadToken(TargetType targetType, String targetId, String createdByUserId, Instant expiresAt) {
        this.token = UUID.randomUUID().toString();
        this.targetType = targetType;
        this.targetId = targetId;
        this.createdByUserId = createdByUserId;
        this.createdAt = Instant.now();
        this.expiresAt = expiresAt;
    }

    public String getToken() { return token; }
    public TargetType getTargetType() { return targetType; }
    public String getTargetId() { return targetId; }
    public String getCreatedByUserId() { return createdByUserId; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getExpiresAt() { return expiresAt; }

    public boolean isExpired(Instant now) {
        return expiresAt.isBefore(now);
    }
}
