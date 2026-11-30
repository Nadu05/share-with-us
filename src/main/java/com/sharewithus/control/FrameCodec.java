package com.sharewithus.control;

import com.sharewithus.common.MessageType;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Length-prefixed binary codec for TCP 5000.
 * Wire layout: [4-byte int32 length][2-byte uint16 MessageType code][payload bytes]
 * where length = 2 + payload.length.
 */
public final class FrameCodec {

    public static final int HEADER_LENGTH_BYTES = 4;
    public static final int TYPE_BYTES = 2;
    public static final int MAX_FRAME_BODY_BYTES = 32 * 1024 * 1024; // 32 MB safety cap

    private FrameCodec() {
    }

    public static ByteBuffer encode(MessageType type, byte[] payload) {
        byte[] safePayload = payload != null ? payload : new byte[0];
        int bodyLength = TYPE_BYTES + safePayload.length;
        if (bodyLength > MAX_FRAME_BODY_BYTES) {
            throw new IllegalArgumentException("Frame body exceeds max size: " + bodyLength);
        }

        ByteBuffer buffer = ByteBuffer.allocate(HEADER_LENGTH_BYTES + bodyLength);
        buffer.putInt(bodyLength);
        buffer.putShort(type.getCode());
        buffer.put(safePayload);
        buffer.flip();
        return buffer;
    }

    /**
     * Decodes all complete frames currently available in {@code readBuffer}.
     * Expects {@code readBuffer} in write-mode (flipped internally, compacted on exit)
     * so partial frames are preserved for subsequent socket reads.
     */
    public static List<Frame> decodeAll(ByteBuffer readBuffer) {
        List<Frame> frames = new ArrayList<>();
        readBuffer.flip();

        try {
            while (readBuffer.remaining() >= HEADER_LENGTH_BYTES) {
                readBuffer.mark();
                int bodyLength = readBuffer.getInt();
                if (bodyLength < TYPE_BYTES || bodyLength > MAX_FRAME_BODY_BYTES) {
                    throw new IllegalStateException("Invalid frame body length: " + bodyLength);
                }

                if (readBuffer.remaining() < bodyLength) {
                    readBuffer.reset();
                    break;
                }

                short typeCode = readBuffer.getShort();
                MessageType type = MessageType.fromCode(typeCode);
                int payloadLength = bodyLength - TYPE_BYTES;
                byte[] payload = new byte[payloadLength];
                readBuffer.get(payload);
                frames.add(new Frame(type, payload));
            }
        } finally {
            readBuffer.compact();
        }

        return frames;
    }
}
