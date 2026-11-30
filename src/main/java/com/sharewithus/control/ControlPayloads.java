package com.sharewithus.control;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

/**
 * UTF-8 JSON wire payload models for TCP 5000 control and group chat message types (Member 2).
 */
public final class ControlPayloads {

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    private ControlPayloads() {
    }

    public static byte[] toJsonBytes(Object payload) {
        try {
            return MAPPER.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize TCP 5000 control payload", e);
        }
    }

    public static <T> T fromJsonBytes(byte[] bytes, Class<T> type) {
        try {
            return MAPPER.readValue(bytes, type);
        } catch (IOException e) {
            throw new IllegalArgumentException("Failed to deserialize TCP 5000 control payload: " + type.getSimpleName(), e);
        }
    }

    /** 0x01 JOIN_REQUEST (User -> Host) */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record JoinRequestPayload(
            @JsonProperty("requestId") String requestId,
            @JsonProperty("roomId") String roomId,
            @JsonProperty("inviteCode") String inviteCode,
            @JsonProperty("userId") String userId,
            @JsonProperty("username") String username,
            @JsonProperty("clientIp") String clientIp,
            @JsonProperty("tlsPort") int tlsPort
    ) {}

    /** 0x02 JOIN_RESPONSE (Host -> User) */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record JoinResponsePayload(
            @JsonProperty("requestId") String requestId,
            @JsonProperty("status") String status, // PENDING, ACCEPTED, REJECTED
            @JsonProperty("reason") String reason,
            @JsonProperty("room") RoomDto room,
            @JsonProperty("members") List<MemberDto> members,
            @JsonProperty("messages") List<ChatMessageDto> messages,
            @JsonProperty("files") List<FileSummaryDto> files
    ) {
        public static final String STATUS_PENDING = "PENDING";
        public static final String STATUS_ACCEPTED = "ACCEPTED";
        public static final String STATUS_REJECTED = "REJECTED";
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RoomDto(
            @JsonProperty("roomId") String roomId,
            @JsonProperty("roomName") String roomName,
            @JsonProperty("inviteCode") String inviteCode,
            @JsonProperty("hostUserId") String hostUserId,
            @JsonProperty("hostUsername") String hostUsername,
            @JsonProperty("hostIp") String hostIp,
            @JsonProperty("controlPort") int controlPort,
            @JsonProperty("maxMembers") int maxMembers
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MemberDto(
            @JsonProperty("userId") String userId,
            @JsonProperty("username") String username,
            @JsonProperty("ip") String ip,
            @JsonProperty("tlsPort") int tlsPort,
            @JsonProperty("joinedAt") Instant joinedAt
    ) {}

    /** 0x03 CHAT_MSG (Member <-> Host) */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ChatMessageDto(
            @JsonProperty("messageId") String messageId,
            @JsonProperty("roomId") String roomId,
            @JsonProperty("senderId") String senderId,
            @JsonProperty("senderUsername") String senderUsername,
            @JsonProperty("content") String content,
            @JsonProperty("sentAt") Instant sentAt
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FileSummaryDto(
            @JsonProperty("fileId") String fileId,
            @JsonProperty("roomId") String roomId,
            @JsonProperty("senderId") String senderId,
            @JsonProperty("originalName") String originalName,
            @JsonProperty("sizeBytes") long sizeBytes,
            @JsonProperty("sha256Hash") String sha256Hash,
            @JsonProperty("contentType") String contentType,
            @JsonProperty("uploadedAt") Instant uploadedAt
    ) {}

    /** 0x06 PEER_LOOKUP (Member <-> Host) */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PeerLookupPayload(
            @JsonProperty("correlationId") String correlationId,
            @JsonProperty("roomId") String roomId,
            @JsonProperty("requesterUserId") String requesterUserId,
            @JsonProperty("targetUserId") String targetUserId,
            @JsonProperty("found") boolean found,
            @JsonProperty("targetIp") String targetIp,
            @JsonProperty("targetTlsPort") int targetTlsPort,
            @JsonProperty("error") String error
    ) {
        public static PeerLookupPayload request(String correlationId, String roomId, String requesterUserId, String targetUserId) {
            return new PeerLookupPayload(correlationId, roomId, requesterUserId, targetUserId, false, null, 0, null);
        }

        public static PeerLookupPayload responseFound(String correlationId, String roomId, String targetUserId, String ip, int tlsPort) {
            return new PeerLookupPayload(correlationId, roomId, null, targetUserId, true, ip, tlsPort, null);
        }

        public static PeerLookupPayload responseNotFound(String correlationId, String roomId, String targetUserId, String error) {
            return new PeerLookupPayload(correlationId, roomId, null, targetUserId, false, null, 0, error);
        }
    }

    /** 0x07 MEMBER_CONTROL (Member <-> Host) */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MemberControlPayload(
            @JsonProperty("action") String action,
            @JsonProperty("roomId") String roomId,
            @JsonProperty("actorUserId") String actorUserId,
            @JsonProperty("targetUserId") String targetUserId,
            @JsonProperty("targetUsername") String targetUsername,
            @JsonProperty("newHostIp") String newHostIp,
            @JsonProperty("newControlPort") int newControlPort,
            @JsonProperty("members") List<MemberDto> members,
            @JsonProperty("reason") String reason
    ) {
        public static final String ACTION_MEMBER_JOINED = "MEMBER_JOINED";
        public static final String ACTION_MEMBER_LEFT = "MEMBER_LEFT";
        public static final String ACTION_MEMBER_KICKED = "MEMBER_KICKED";
        public static final String ACTION_ROOM_DELETED = "ROOM_DELETED";
        public static final String ACTION_HOST_CHANGED = "HOST_CHANGED";
    }

    /** 0x09 TOKEN_REQUEST (Member <-> Host) */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TokenRequestPayload(
            @JsonProperty("correlationId") String correlationId,
            @JsonProperty("roomId") String roomId,
            @JsonProperty("requesterUserId") String requesterUserId,
            @JsonProperty("fileId") String fileId,
            @JsonProperty("downloadUrl") String downloadUrl,
            @JsonProperty("error") String error
    ) {
        public static TokenRequestPayload request(String correlationId, String roomId, String requesterUserId, String fileId) {
            return new TokenRequestPayload(correlationId, roomId, requesterUserId, fileId, null, null);
        }

        public static TokenRequestPayload responseSuccess(String correlationId, String roomId, String fileId, String downloadUrl) {
            return new TokenRequestPayload(correlationId, roomId, null, fileId, downloadUrl, null);
        }

        public static TokenRequestPayload responseError(String correlationId, String roomId, String fileId, String error) {
            return new TokenRequestPayload(correlationId, roomId, null, fileId, null, error);
        }
    }
}
