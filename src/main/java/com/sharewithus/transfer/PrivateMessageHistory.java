package com.sharewithus.transfer;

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
 * Local private-chat history. Rows stay in this user's H2 database and are
 * never sent to the room host. Message content is plaintext at rest.
 */
@Entity
@Table(name = "private_message_history", indexes = {
        @Index(name = "idx_private_history_conversation",
                columnList = "sender_id,recipient_id,created_at")
})
public class PrivateMessageHistory {

    public enum State { PENDING, SENT, FAILED, RECEIVED }

    @Id
    @Column(length = 36, nullable = false, updatable = false)
    private String id;

    @Column(name = "sender_id", nullable = false, length = 128)
    private String senderId;

    @Column(name = "recipient_id", nullable = false, length = 128)
    private String recipientId;

    @Lob
    @Column(nullable = false)
    private String content;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private State state;

    @Column(name = "sender_identity_verified", nullable = false)
    private boolean senderIdentityVerified;

    @Column(name = "failure_reason", length = 512)
    private String failureReason;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected PrivateMessageHistory() { }

    static PrivateMessageHistory pending(String senderId, String recipientId, String content) {
        return create(senderId, recipientId, content, State.PENDING);
    }

    static PrivateMessageHistory received(String senderId, String recipientId, String content) {
        return create(senderId, recipientId, content, State.RECEIVED);
    }

    private static PrivateMessageHistory create(
            String senderId, String recipientId, String content, State state) {
        PrivateMessageHistory message = new PrivateMessageHistory();
        message.id = UUID.randomUUID().toString();
        message.senderId = requireId(senderId, "senderId");
        message.recipientId = requireId(recipientId, "recipientId");
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("Message content must not be blank");
        }
        message.content = content;
        message.state = state;
        message.senderIdentityVerified = true;
        message.createdAt = Instant.now();
        message.updatedAt = message.createdAt;
        return message;
    }

    void markSent() {
        requirePending();
        state = State.SENT;
        failureReason = null;
        updatedAt = Instant.now();
    }

    void markFailed(String reason) {
        requirePending();
        state = State.FAILED;
        failureReason = (reason == null || reason.isBlank())
                ? "Delivery failed" : reason.substring(0, Math.min(512, reason.length()));
        updatedAt = Instant.now();
    }

    private void requirePending() {
        if (state != State.PENDING) {
            throw new IllegalStateException("Only a pending private message can change delivery state");
        }
    }

    private static String requireId(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value.trim();
    }

    public String getId() { return id; }
    public String getSenderId() { return senderId; }
    public String getRecipientId() { return recipientId; }
    public String getContent() { return content; }
    public State getState() { return state; }
    public boolean isSenderIdentityVerified() { return senderIdentityVerified; }
    public String getFailureReason() { return failureReason; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }

    @Override
    public String toString() {
        return "PrivateMessageHistory{id='" + id + "', senderId='" + senderId
                + "', recipientId='" + recipientId + "', state=" + state
                + ", senderIdentityVerified=" + senderIdentityVerified + "}";
    }
}
