package com.sharewithus.transfer;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 7-day room history snapshot transferred during host ownership migration (OWNERSHIP_TRANSFER 0x08).
 * Contains group file records and metadata within the 7-day retention window.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OwnershipSnapshot(
        @JsonProperty("roomId") String roomId,
        @JsonProperty("oldHostUserId") String oldHostUserId,
        @JsonProperty("newHostUserId") String newHostUserId,
        @JsonProperty("snapshotTime") Instant snapshotTime,
        @JsonProperty("files") List<FileRecordSnapshot> files,
        @JsonProperty("messages") List<MessageSnapshot> messages
) {
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    public OwnershipSnapshot {
        files = files != null ? List.copyOf(files) : List.of();
        messages = messages != null ? List.copyOf(messages) : List.of();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FileRecordSnapshot(
            @JsonProperty("id") String id,
            @JsonProperty("originalName") String originalName,
            @JsonProperty("sizeBytes") long sizeBytes,
            @JsonProperty("sha256Hash") String sha256Hash,
            @JsonProperty("contentType") String contentType,
            @JsonProperty("uploadedAt") Instant uploadedAt,
            @JsonProperty("senderId") String senderId
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MessageSnapshot(
            @JsonProperty("id") String id,
            @JsonProperty("senderId") String senderId,
            @JsonProperty("content") String content,
            @JsonProperty("sentAt") Instant sentAt
    ) {}

    public byte[] toBytes() {
        try {
            return MAPPER.writeValueAsString(this).getBytes(StandardCharsets.UTF_8);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize OwnershipSnapshot", e);
        }
    }

    public static OwnershipSnapshot fromBytes(byte[] bytes) {
        try {
            return MAPPER.readValue(bytes, OwnershipSnapshot.class);
        } catch (IOException e) {
            throw new IllegalArgumentException("Failed to deserialize OwnershipSnapshot", e);
        }
    }
}
