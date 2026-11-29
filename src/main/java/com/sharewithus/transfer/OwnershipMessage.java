package com.sharewithus.transfer;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Control message envelope for MessageType.OWNERSHIP_TRANSFER (0x08) protocol frames.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OwnershipMessage(
        @JsonProperty("action") Action action,
        @JsonProperty("roomId") String roomId,
        @JsonProperty("senderUserId") String senderUserId,
        @JsonProperty("targetUserId") String targetUserId,
        @JsonProperty("snapshot") OwnershipSnapshot snapshot,
        @JsonProperty("fileId") String fileId,
        @JsonProperty("chunkIndex") int chunkIndex,
        @JsonProperty("totalChunks") int totalChunks,
        @JsonProperty("chunkData") byte[] chunkData,
        @JsonProperty("status") String status,
        @JsonProperty("reason") String reason
) {
    public enum Action {
        OFFER,          // Old Host -> New Host: snapshot metadata
        FILE_CHUNK,     // Old Host -> New Host: streaming retained attachment
        ACK,            // New Host -> Old Host: import confirmed, ready to host
        REJECT          // New Host -> Old Host: rejected or failed import
    }

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    public byte[] toBytes() {
        try {
            return MAPPER.writeValueAsString(this).getBytes(StandardCharsets.UTF_8);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize OwnershipMessage", e);
        }
    }

    public static OwnershipMessage fromBytes(byte[] bytes) {
        try {
            return MAPPER.readValue(bytes, OwnershipMessage.class);
        } catch (IOException e) {
            throw new IllegalArgumentException("Failed to deserialize OwnershipMessage", e);
        }
    }

    public static OwnershipMessage offer(String roomId, String oldHostId, String newHostId, OwnershipSnapshot snapshot) {
        return new OwnershipMessage(Action.OFFER, roomId, oldHostId, newHostId, snapshot, null, 0, 0, null, "PENDING", null);
    }

    public static OwnershipMessage ack(String roomId, String newHostId, int filesImported) {
        return new OwnershipMessage(Action.ACK, roomId, newHostId, null, null, null, 0, 0, null, "ACCEPTED", filesImported + " files imported");
    }

    public static OwnershipMessage reject(String roomId, String newHostId, String reason) {
        return new OwnershipMessage(Action.REJECT, roomId, newHostId, null, null, null, 0, 0, null, "REJECTED", reason);
    }
}
