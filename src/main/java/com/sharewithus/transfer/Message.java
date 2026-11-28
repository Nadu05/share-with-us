package com.sharewithus.transfer;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

/**
 * H2 / JPA Entity for a private one-to-one chat message (Member 4 scope).
 *
 * <p>Only private messages are stored here: {@code recipient_id} is always
 * non-null, distinguishing these rows from any group/room message records.
 * Each device persists its own copy of the conversation locally — the room
 * host never receives private message content.</p>
 *
 * <p><b>Content representation:</b> the payload columns store the AES-256-GCM
 * ciphertext exactly as produced by {@code PrivateTransferSession} —
 * {@code iv} (12 bytes) and {@code encryptedContent} (ciphertext + 128-bit
 * auth tag). No plaintext, session keys, or private keys are persisted.
 * Whether an additional encryption-at-rest layer is required is an
 * unresolved team decision; this entity deliberately stores only the
 * already-encrypted wire payload.</p>
 */
@Entity
@Table(name = "messages")
public class Message {

    @Id
    @Column(name = "id", length = 36, nullable = false)
    private String id;

    @Column(name = "sender_id", nullable = false)
    private String senderId;

    @Column(name = "recipient_id", nullable = false)
    private String recipientId;

    /** 12-byte AES-GCM initialization vector for this payload. */
    @Lob
    @Column(name = "iv", nullable = false)
    private byte[] iv;

    /** AES-256-GCM ciphertext including the 128-bit authentication tag. */
    @Lob
    @Column(name = "encrypted_content", nullable = false)
    private byte[] encryptedContent;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public Message() {
    }

    private Message(String id, String senderId, String recipientId,
                    byte[] iv, byte[] encryptedContent, Instant createdAt) {
        this.id = id != null ? id : UUID.randomUUID().toString();
        this.senderId = Objects.requireNonNull(senderId, "senderId must not be null");
        this.recipientId = Objects.requireNonNull(recipientId,
                "recipientId must not be null for private messages");
        this.iv = Objects.requireNonNull(iv, "iv must not be null").clone();
        this.encryptedContent = Objects.requireNonNull(encryptedContent,
                "encryptedContent must not be null").clone();
        this.createdAt = createdAt != null ? createdAt : Instant.now();
    }

    /**
     * Factory for a private message. {@code iv} and {@code encryptedContent}
     * must come from {@code PrivateTransferSession.EncryptedPayload}.
     */
    public static Message forPrivate(String senderId, String recipientId,
                                     byte[] iv, byte[] encryptedContent) {
        return new Message(null, senderId, recipientId, iv, encryptedContent, null);
    }

    public String getId() { return id; }
    public String getSenderId() { return senderId; }
    public String getRecipientId() { return recipientId; }
    public byte[] getIv() { return iv == null ? null : iv.clone(); }
    public byte[] getEncryptedContent() {
        return encryptedContent == null ? null : encryptedContent.clone();
    }
    public Instant getCreatedAt() { return createdAt; }

    public void setId(String id) { this.id = id; }
    public void setSenderId(String senderId) { this.senderId = senderId; }
    public void setRecipientId(String recipientId) { this.recipientId = recipientId; }
    public void setIv(byte[] iv) { this.iv = iv == null ? null : iv.clone(); }
    public void setEncryptedContent(byte[] encryptedContent) {
        this.encryptedContent = encryptedContent == null ? null : encryptedContent.clone();
    }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof Message other)) return false;
        return Objects.equals(id, other.id);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id);
    }

    @Override
    public String toString() {
        // Never expose message content, keys, or IV material in logs.
        return "Message{id='" + id + "', senderId='" + senderId
                + "', recipientId='" + recipientId + "', createdAt=" + createdAt + "}";
    }
}
