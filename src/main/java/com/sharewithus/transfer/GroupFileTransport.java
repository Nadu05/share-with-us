package com.sharewithus.transfer;

import com.sharewithus.common.MessageType;

/**
 * Transport abstraction for sending TCP 5000 frames.
 * Allows GroupFileService to decouple from Member 2's NioControlServer / NioControlClient
 * while adhering to the exact wire codes and framing contracts.
 */
public interface GroupFileTransport {

    /**
     * Sends a frame to a specific connected peer session.
     */
    void sendToSession(String sessionId, MessageType type, byte[] payload);

    /**
     * Broadcasts a frame to all members in a room, optionally excluding a specific session.
     */
    void broadcastToRoom(String roomId, MessageType type, byte[] payload, String excludeSessionId);

    /**
     * Sends a frame over an active client connection to the Room Host.
     */
    void sendToHost(MessageType type, byte[] payload);
}
