package com.sharewithus.control;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * H2 / JPA Entity representing an approved member of a room (Member 2).
 */
@Entity
@Table(
        name = "room_members",
        uniqueConstraints = @UniqueConstraint(columnNames = {"room_id", "user_id"}),
        indexes = @Index(name = "idx_room_member_room", columnList = "room_id")
)
public class RoomMember {

    @Id
    @Column(name = "id", length = 36, nullable = false)
    private String id;

    @Column(name = "room_id", length = 36, nullable = false)
    private String roomId;

    @Column(name = "user_id", length = 64, nullable = false)
    private String userId;

    @Column(name = "username", length = 80, nullable = false)
    private String username;

    @Column(name = "last_known_ip", length = 64, nullable = false)
    private String lastKnownIp;

    @Column(name = "tls_port", nullable = false)
    private int tlsPort = 5001;

    @Column(name = "joined_at", nullable = false)
    private Instant joinedAt;

    public RoomMember() {
    }

    public RoomMember(
            String id,
            String roomId,
            String userId,
            String username,
            String lastKnownIp,
            int tlsPort,
            Instant joinedAt
    ) {
        this.id = id != null && !id.isBlank() ? id.trim() : UUID.randomUUID().toString();
        this.roomId = Objects.requireNonNull(roomId, "roomId must not be null").trim();
        this.userId = Objects.requireNonNull(userId, "userId must not be null").trim();
        this.username = username != null && !username.isBlank() ? username.trim() : this.userId;
        this.lastKnownIp = lastKnownIp != null && !lastKnownIp.isBlank() ? lastKnownIp.trim() : "127.0.0.1";
        this.tlsPort = tlsPort > 0 ? tlsPort : 5001;
        this.joinedAt = joinedAt != null ? joinedAt : Instant.now();
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getRoomId() { return roomId; }
    public void setRoomId(String roomId) { this.roomId = roomId; }

    public String getUserId() { return userId; }
    public void setUserId(String userId) { this.userId = userId; }

    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }

    public String getLastKnownIp() { return lastKnownIp; }
    public void setLastKnownIp(String lastKnownIp) { this.lastKnownIp = lastKnownIp; }

    public int getTlsPort() { return tlsPort; }
    public void setTlsPort(int tlsPort) { this.tlsPort = tlsPort; }

    public Instant getJoinedAt() { return joinedAt; }
    public void setJoinedAt(Instant joinedAt) { this.joinedAt = joinedAt; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof RoomMember that)) return false;
        return Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id);
    }
}
