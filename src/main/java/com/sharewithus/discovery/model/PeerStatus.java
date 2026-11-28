package com.sharewithus.discovery.model;

/**
 * Live presence snapshot of a LAN peer, consumed by UI badges and Member 4 (TCP 5001 P2P).
 */
public record PeerStatus(
        String userId,
        String username,
        String ip,
        int controlPort,
        int tlsPort,
        int httpPort,
        boolean online,
        long lastSeenMs
) {
    public PeerStatus asOffline() {
        return new PeerStatus(userId, username, ip, controlPort, tlsPort, httpPort, false, lastSeenMs);
    }
}
