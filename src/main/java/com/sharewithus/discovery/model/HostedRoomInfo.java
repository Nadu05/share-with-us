package com.sharewithus.discovery.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Compact room metadata embedded inside a UDP 5002 {@link BeaconPayload}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record HostedRoomInfo(
        String roomId,
        String roomName,
        int memberCount,
        int maxMembers
) {
}
