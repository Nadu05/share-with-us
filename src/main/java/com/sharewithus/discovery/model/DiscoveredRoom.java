package com.sharewithus.discovery.model;

/**
 * Live room discovered over UDP 5002, provided to Member 2 for TCP 5000 JOIN_REQUESTs.
 */
public record DiscoveredRoom(
        String roomId,
        String roomName,
        String hostUserId,
        String hostUsername,
        String hostIp,
        int controlPort,
        int memberCount,
        int maxMembers,
        boolean online,
        long lastSeenMs
) {
    public boolean isFull() {
        return maxMembers > 0 && memberCount >= maxMembers;
    }

    public DiscoveredRoom asOffline() {
        return new DiscoveredRoom(
                roomId, roomName, hostUserId, hostUsername, hostIp,
                controlPort, memberCount, maxMembers, false, lastSeenMs
        );
    }
}
