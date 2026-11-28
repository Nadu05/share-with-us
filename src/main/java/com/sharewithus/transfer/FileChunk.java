package com.sharewithus.transfer;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * Binary chunk payload representation for MessageType.FILE_CHUNK (0x05) on TCP 5000.
 *
 * Wire payload format:
 * [36 bytes ASCII transferId (UUID)] [4 bytes int32 chunkIndex] [chunkData bytes]
 * Total header overhead = 40 bytes.
 */
public record FileChunk(String transferId, int chunkIndex, byte[] data) {

    public static final int HEADER_BYTES = GroupFileConstants.TRANSFER_ID_LENGTH_BYTES + 4; // 36 + 4 = 40

    public FileChunk {
        Objects.requireNonNull(transferId, "transferId must not be null");
        if (transferId.length() != GroupFileConstants.TRANSFER_ID_LENGTH_BYTES) {
            throw new IllegalArgumentException("transferId must be exactly "
                    + GroupFileConstants.TRANSFER_ID_LENGTH_BYTES + " chars (UUID format)");
        }
        if (chunkIndex < 0) {
            throw new IllegalArgumentException("chunkIndex must be non-negative: " + chunkIndex);
        }
        data = data != null ? data : new byte[0];
    }

    /**
     * Encodes this chunk into the 40-byte header + data payload byte array.
     */
    public byte[] encode() {
        ByteBuffer buffer = ByteBuffer.allocate(HEADER_BYTES + data.length);
        byte[] idBytes = transferId.getBytes(StandardCharsets.US_ASCII);
        buffer.put(idBytes);
        buffer.putInt(chunkIndex);
        buffer.put(data);
        return buffer.array();
    }

    /**
     * Decodes a FILE_CHUNK payload into a FileChunk object.
     */
    public static FileChunk decode(byte[] payload) {
        if (payload == null || payload.length < HEADER_BYTES) {
            throw new IllegalArgumentException("Invalid FILE_CHUNK payload: length must be >= " + HEADER_BYTES);
        }

        ByteBuffer buffer = ByteBuffer.wrap(payload);
        byte[] idBytes = new byte[GroupFileConstants.TRANSFER_ID_LENGTH_BYTES];
        buffer.get(idBytes);
        String transferId = new String(idBytes, StandardCharsets.US_ASCII);
        int chunkIndex = buffer.getInt();
        int dataLength = buffer.remaining();
        byte[] data = new byte[dataLength];
        buffer.get(data);

        return new FileChunk(transferId, chunkIndex, data);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof FileChunk that)) return false;
        return chunkIndex == that.chunkIndex &&
                Objects.equals(transferId, that.transferId) &&
                Arrays.equals(data, that.data);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(transferId, chunkIndex);
        result = 31 * result + Arrays.hashCode(data);
        return result;
    }
}
