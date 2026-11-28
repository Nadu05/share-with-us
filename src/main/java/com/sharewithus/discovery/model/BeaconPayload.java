package com.sharewithus.discovery.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

/**
 * UTF-8 JSON beacon broadcast every 2000 ms on UDP 5002 (max 1024 bytes).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record BeaconPayload(
        String type,
        String userId,
        String username,
        int controlPort,
        int tlsPort,
        int httpPort,
        List<HostedRoomInfo> hostedRooms,
        long timestamp
) {
    public static final String TYPE_BEACON = "BEACON";
}
