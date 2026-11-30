package com.sharewithus.control;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * H2 / JPA Entity representing a group text message sent over TCP 5000 (Member 2).
 * Stored in {@code group_messages} (`recipient_id` is always null for group messages)
 * to keep it cleanly isolated from Member 4's encrypted 1-to-1 {@code messages} table.
 */
@Entity
@Table(
        name = "group_messages",
        indexes = @Index(name = "idx_group_msg_room_sent", columnList = "room_id,sent_at")
)
public class GroupMessage {

    @Id
    @Column(name = "id", length = 36, nullable = false)
    private String id;

    @Column(name = "room_id", length = 36, nullable = false)
    private String roomId;

    @Column(name = "sender_id", length = 64, nullable = false)
    private String senderId;

    @Column(name = "sender_username", length = 80, nullable = false)
    private String senderUsername;

    @Column(name = "recipient_id", length = 64)
    private String recipientId;

    @Column(name = "content", length = 4000, nullable = false)
    private String content;

    @Column(name = "sent_at", nullable = false)
    private Instant sentAt;

    public GroupMessage() {
    }

    public GroupMessage(
            String id,
            String roomId,
            String senderId,
            String senderUsername,
            String content,
            Instant sentAt
    ) {
        this.id = id != null && !id.isBlank() ? id.trim() : UUID.randomUUID().toString();
        this.roomId = Objects.requireNonNull(roomId, "roomId must not be null").trim();
        this.senderId = Objects.requireNonNull(senderId, "senderId must not be null").trim();
        this.senderUsername = senderUsername != null && !senderUsername.isBlank()
                ? senderUsername.trim() : this.senderId;
        this.recipientId = null; // Always null for group messages per design doc
        this.content = Objects.requireNonNull(content, "content must not be null");
        this.sentAt = sentAt != null ? sentAt : Instant.now();
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getRoomId() { return roomId; }
    public void setRoomId(String roomId) { this.roomId = roomId; }

    public String getSenderId() { return senderId; }
    public void setSenderId(String senderId) { this.senderId = senderId; }

    public String getSenderUsername() { return senderUsername; }
    public void setSenderUsername(String senderUsername) { this.senderUsername = senderUsername; }

    public String getRecipientId() { return recipientId; }
    public void setRecipientId(String recipientId) { this.recipientId = recipientId; }

    public String getContent() { return content; }
    public void setContent(String content) { this.content = content; }

    public Instant getSentAt() { return sentAt; }
    public void setSentAt(Instant sentAt) { this.sentAt = sentAt; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof GroupMessage that)) return false;
        return Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id);
    }
}
