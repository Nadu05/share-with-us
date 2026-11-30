package com.sharewithus.control;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * H2 / JPA Entity representing a join request to a room (Member 2).
 * Anyone—including rejected, removed, or former members—can submit a new join request at any time.
 */
@Entity
@Table(
        name = "join_requests",
        indexes = @Index(name = "idx_join_req_room_status", columnList = "room_id,status")
)
public class JoinRequest {

    public enum Status {
        PENDING,
        ACCEPTED,
        REJECTED
    }

    @Id
    @Column(name = "id", length = 36, nullable = false)
    private String id;

    @Column(name = "room_id", length = 36, nullable = false)
    private String roomId;

    @Column(name = "requester_user_id", length = 64, nullable = false)
    private String requesterUserId;

    @Column(name = "requester_username", length = 80, nullable = false)
    private String requesterUsername;

    @Column(name = "requester_ip", length = 64)
    private String requesterIp;

    @Column(name = "requester_tls_port")
    private int requesterTlsPort = 5001;

    @Column(name = "invite_code_used", length = 32)
    private String inviteCodeUsed;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", length = 16, nullable = false)
    private Status status = Status.PENDING;

    @Column(name = "requested_at", nullable = false)
    private Instant requestedAt;

    @Column(name = "decided_at")
    private Instant decidedAt;

    public JoinRequest() {
    }

    public JoinRequest(
            String id,
            String roomId,
            String requesterUserId,
            String requesterUsername,
            String requesterIp,
            int requesterTlsPort,
            String inviteCodeUsed,
            Status status,
            Instant requestedAt,
            Instant decidedAt
    ) {
        this.id = id != null && !id.isBlank() ? id.trim() : UUID.randomUUID().toString();
        this.roomId = Objects.requireNonNull(roomId, "roomId must not be null").trim();
        this.requesterUserId = Objects.requireNonNull(requesterUserId, "requesterUserId must not be null").trim();
        this.requesterUsername = requesterUsername != null && !requesterUsername.isBlank()
                ? requesterUsername.trim() : this.requesterUserId;
        this.requesterIp = requesterIp != null && !requesterIp.isBlank() ? requesterIp.trim() : "127.0.0.1";
        this.requesterTlsPort = requesterTlsPort > 0 ? requesterTlsPort : 5001;
        this.inviteCodeUsed = inviteCodeUsed != null ? inviteCodeUsed.trim() : null;
        this.status = status != null ? status : Status.PENDING;
        this.requestedAt = requestedAt != null ? requestedAt : Instant.now();
        this.decidedAt = decidedAt;
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getRoomId() { return roomId; }
    public void setRoomId(String roomId) { this.roomId = roomId; }

    public String getRequesterUserId() { return requesterUserId; }
    public void setRequesterUserId(String requesterUserId) { this.requesterUserId = requesterUserId; }

    public String getRequesterUsername() { return requesterUsername; }
    public void setRequesterUsername(String requesterUsername) { this.requesterUsername = requesterUsername; }

    public String getRequesterIp() { return requesterIp; }
    public void setRequesterIp(String requesterIp) { this.requesterIp = requesterIp; }

    public int getRequesterTlsPort() { return requesterTlsPort; }
    public void setRequesterTlsPort(int requesterTlsPort) { this.requesterTlsPort = requesterTlsPort; }

    public String getInviteCodeUsed() { return inviteCodeUsed; }
    public void setInviteCodeUsed(String inviteCodeUsed) { this.inviteCodeUsed = inviteCodeUsed; }

    public Status getStatus() { return status; }
    public void setStatus(Status status) { this.status = status; }

    public Instant getRequestedAt() { return requestedAt; }
    public void setRequestedAt(Instant requestedAt) { this.requestedAt = requestedAt; }

    public Instant getDecidedAt() { return decidedAt; }
    public void setDecidedAt(Instant decidedAt) { this.decidedAt = decidedAt; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof JoinRequest that)) return false;
        return Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id);
    }
}
