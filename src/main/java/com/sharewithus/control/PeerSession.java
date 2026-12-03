package com.sharewithus.control;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Represents a connected TCP 5000 peer channel managed by the NIO Selector.
 */
public class PeerSession {

    private static final int DEFAULT_READ_BUFFER_SIZE = 128 * 1024;

    private final String sessionId = UUID.randomUUID().toString();
    private final SocketChannel channel;
    private final ByteBuffer readBuffer = ByteBuffer.allocate(DEFAULT_READ_BUFFER_SIZE);
    private final Queue<ByteBuffer> writeQueue = new ConcurrentLinkedQueue<>();

    private volatile String userId;
    private volatile String roomId;

    public PeerSession(SocketChannel channel) {
        this.channel = channel;
    }

    public String getSessionId() {
        return sessionId;
    }

    public SocketChannel getChannel() {
        return channel;
    }

    public ByteBuffer getReadBuffer() {
        return readBuffer;
    }

    public Queue<ByteBuffer> getWriteQueue() {
        return writeQueue;
    }

    public void enqueue(ByteBuffer buffer) {
        writeQueue.offer(buffer);
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public String getRoomId() {
        return roomId;
    }

    public void setRoomId(String roomId) {
        this.roomId = roomId;
    }

    public SocketAddress getRemoteAddress() {
        try {
            return channel.getRemoteAddress();
        } catch (IOException e) {
            return null;
        }
    }
}
