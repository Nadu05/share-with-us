package com.sharewithus.transfer;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Metadata header payload for MessageType.FILE_META (0x04) on TCP 5000.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record FileMetadata(
        @JsonProperty("transferId") String transferId,
        @JsonProperty("roomId") String roomId,
        @JsonProperty("senderId") String senderId,
        @JsonProperty("fileName") String fileName,
        @JsonProperty("sizeBytes") long sizeBytes,
        @JsonProperty("sha256Hash") String sha256Hash,
        @JsonProperty("contentType") String contentType,
        @JsonProperty("chunkSize") int chunkSize,
        @JsonProperty("totalChunks") int totalChunks
) {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public FileMetadata {
        Objects.requireNonNull(transferId, "transferId must not be null");
        Objects.requireNonNull(fileName, "fileName must not be null");
        Objects.requireNonNull(sha256Hash, "sha256Hash must not be null");
        if (chunkSize <= 0) {
            chunkSize = GroupFileConstants.CHUNK_SIZE_BYTES;
        }
        if (totalChunks <= 0 && sizeBytes >= 0) {
            totalChunks = (int) Math.ceil((double) sizeBytes / chunkSize);
        }
    }

    public static FileMetadata create(
            String transferId,
            String roomId,
            String senderId,
            String fileName,
            long sizeBytes,
            String sha256Hash,
            String contentType
    ) {
        int chunkSize = GroupFileConstants.CHUNK_SIZE_BYTES;
        int totalChunks = sizeBytes == 0 ? 1 : (int) Math.ceil((double) sizeBytes / chunkSize);
        return new FileMetadata(
                transferId,
                roomId,
                senderId,
                fileName,
                sizeBytes,
                sha256Hash,
                contentType != null ? contentType : "application/octet-stream",
                chunkSize,
                totalChunks
        );
    }

    public byte[] toBytes() {
        try {
            return MAPPER.writeValueAsString(this).getBytes(StandardCharsets.UTF_8);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize FileMetadata", e);
        }
    }

    public static FileMetadata fromBytes(byte[] bytes) {
        try {
            return MAPPER.readValue(bytes, FileMetadata.class);
        } catch (IOException e) {
            throw new IllegalArgumentException("Failed to parse FileMetadata from bytes", e);
        }
    }

    public static FileMetadata fromJson(String json) {
        try {
            return MAPPER.readValue(json, FileMetadata.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Failed to parse FileMetadata from JSON", e);
        }
    }
}
