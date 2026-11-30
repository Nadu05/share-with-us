package com.sharewithus.control;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * H2 / JPA Entity representing a hosted or joined chat room on TCP 5000 (Member 2).
 */
@Entity
@Table(name = "rooms")
public class Room {

    @Id
    @Column(name = "id", length = 36, nullable = false)
    private String id;

    @Column(name = "name", length = 120, nullable = false)
    private String name;

    @Column(name = "invite_code", length = 32, nullable = false, unique = true)
    private String inviteCode;

    @Column(name = "host_user_id", length = 64, nullable = false)
    private String hostUserId;

    @Column(name = "host_username", length = 80, nullable = false)
    private String hostUsername;

    @Column(name = "host_ip", length = 64, nullable = false)
    private String hostIp;

    @Column(name = "control_port", nullable = false)
    private int controlPort = 5000;

    @Column(name = "max_members", nullable = false)
    private int maxMembers = 20;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public Room() {
    }

    public Room(
            String id,
            String name,
            String inviteCode,
            String hostUserId,
            String hostUsername,
            String hostIp,
            int controlPort,
            int maxMembers,
            Instant createdAt
    ) {
        this.id = id != null && !id.isBlank() ? id.trim() : UUID.randomUUID().toString();
        this.name = Objects.requireNonNull(name, "name must not be null").trim();
        this.inviteCode = Objects.requireNonNull(inviteCode, "inviteCode must not be null").trim().toUpperCase();
        this.hostUserId = Objects.requireNonNull(hostUserId, "hostUserId must not be null").trim();
        this.hostUsername = hostUsername != null && !hostUsername.isBlank() ? hostUsername.trim() : this.hostUserId;
        this.hostIp = hostIp != null && !hostIp.isBlank() ? hostIp.trim() : "127.0.0.1";
        this.controlPort = controlPort > 0 ? controlPort : 5000;
        this.maxMembers = maxMembers > 0 ? maxMembers : 20;
        this.createdAt = createdAt != null ? createdAt : Instant.now();
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getInviteCode() { return inviteCode; }
    public void setInviteCode(String inviteCode) { this.inviteCode = inviteCode; }

    public String getHostUserId() { return hostUserId; }
    public void setHostUserId(String hostUserId) { this.hostUserId = hostUserId; }

    public String getHostUsername() { return hostUsername; }
    public void setHostUsername(String hostUsername) { this.hostUsername = hostUsername; }

    public String getHostIp() { return hostIp; }
    public void setHostIp(String hostIp) { this.hostIp = hostIp; }

    public int getControlPort() { return controlPort; }
    public void setControlPort(int controlPort) { this.controlPort = controlPort; }

    public int getMaxMembers() { return maxMembers; }
    public void setMaxMembers(int maxMembers) { this.maxMembers = maxMembers; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof Room room)) return false;
        return Objects.equals(id, room.id);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id);
    }
}
