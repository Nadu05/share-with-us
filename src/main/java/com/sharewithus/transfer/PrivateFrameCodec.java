package com.sharewithus.transfer;

import com.sharewithus.config.AppProperties;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Binary wire codec for encoding and decoding {@link PrivateFrame} objects on TCP 5001.
 *
 * Implements length-prefixed framing:
 * - 4-byte big-endian frame body length prefix
 * - 1-byte frame type code (0x10, 0x11, 0x12)
 * - Type-specific fields with big-endian numeric encoding and uint16 length-prefixed UTF-8 strings
 */
public class PrivateFrameCodec {

    /**
     * Proposed defensive maximum frame body size limit (128 KB).
     *
     * Note: This is an unconfirmed defensive boundary to prevent heap exhaustion
     * from corrupt packet headers; it is NOT an official team-leader protocol requirement.
     */
    public static final int PROPOSED_MAX_FRAME_SIZE = 128 * 1024; // 128 KB

    public static final int MAX_SENDER_ID_BYTES = 255;
    public static final int MAX_FILE_NAME_BYTES = 1024;
    public static final int MAX_ACK_MESSAGE_BYTES = 4096;
    public static final int SHA256_HEX_LENGTH = 64;
    public static final int GCM_IV_LENGTH = 12;

    private static final byte WIRE_TRANSFER_TYPE_TEXT = 0x01;
    private static final byte WIRE_TRANSFER_TYPE_FILE = 0x02;

    private static final byte WIRE_ACK_STATUS_SUCCESS = 0x00;
    private static final byte WIRE_ACK_STATUS_FAILED_CHECKSUM = 0x01;
    private static final byte WIRE_ACK_STATUS_FAILED_SECURITY = 0x02;

    private final long maxFileSizeBytes;

    public PrivateFrameCodec(AppProperties appProperties) {
        Objects.requireNonNull(appProperties, "AppProperties must not be null");
        this.maxFileSizeBytes = appProperties.getFiles().getMaxSizeBytes();
    }

    public PrivateFrameCodec(long maxFileSizeBytes) {
        this.maxFileSizeBytes = maxFileSizeBytes;
    }

    public PrivateFrameCodec() {
        this(new AppProperties().getFiles().getMaxSizeBytes());
    }

    /**
     * Serializes a PrivateFrame into the output stream using length-prefixed binary format.
     * The entire frame is fully built and validated in memory before being written.
     *
     * @param frame frame to serialize (must not be null)
     * @param out   target output stream
     * @throws IOException if validation or serialization fails
     */
    public void encode(PrivateFrame frame, OutputStream out) throws IOException {
        Objects.requireNonNull(frame, "PrivateFrame must not be null");
        Objects.requireNonNull(out, "OutputStream must not be null");

        ByteArrayOutputStream bodyOut = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(bodyOut);

        switch (frame.getType()) {
            case TRANSFER_INIT -> encodeTransferInit(frame, dos);
            case DATA_CHUNK -> encodeDataChunk(frame, dos);
            case TRANSFER_ACK -> encodeTransferAck(frame, dos);
            default -> throw new IOException("Unsupported frame type for encoding: " + frame.getType());
        }

        dos.flush();
        byte[] body = bodyOut.toByteArray();

        if (body.length == 0) {
            throw new IOException("Frame body length must be positive, got 0");
        }
        if (body.length > PROPOSED_MAX_FRAME_SIZE) {
            throw new IOException("Frame body length " + body.length
                    + " exceeds proposed defensive limit of 128 KB (" + PROPOSED_MAX_FRAME_SIZE + " bytes)");
        }

        DataOutputStream target = new DataOutputStream(out);
        target.writeInt(body.length);
        target.write(body);
        target.flush();
    }

    /**
     * Reads and deserializes a single PrivateFrame from the input stream.
     *
     * @param in source input stream
     * @return the deserialized PrivateFrame, or {@code null} if the stream is cleanly at EOF
     * @throws EOFException if stream closes prematurely mid-header or mid-body
     * @throws IOException  if protocol boundaries, validation limits, or format checks fail
     */
    public PrivateFrame decode(InputStream in) throws IOException {
        Objects.requireNonNull(in, "InputStream must not be null");

        int b0 = in.read();
        if (b0 == -1) {
            return null; // Clean EOF at frame boundary
        }

        int b1 = in.read();
        int b2 = in.read();
        int b3 = in.read();
        if ((b1 | b2 | b3) < 0) {
            throw new EOFException("Premature end of stream while reading frame length prefix");
        }

        int bodyLength = ((b0 & 0xFF) << 24)
                | ((b1 & 0xFF) << 16)
                | ((b2 & 0xFF) << 8)
                | (b3 & 0xFF);

        if (bodyLength <= 0) {
            throw new IOException("Frame body length must be strictly positive, got: " + bodyLength);
        }
        if (bodyLength > PROPOSED_MAX_FRAME_SIZE) {
            throw new IOException("Frame body length " + bodyLength
                    + " exceeds proposed defensive limit of 128 KB (" + PROPOSED_MAX_FRAME_SIZE + " bytes)");
        }

        int remaining = bodyLength;
        checkRemaining(remaining, 1, "frameType");
        int typeCode = readByte(in, "frameType");
        remaining -= 1;

        if (typeCode == PrivateFrame.Type.TRANSFER_INIT.getCode()) {
            return decodeTransferInit(in, remaining);
        } else if (typeCode == PrivateFrame.Type.DATA_CHUNK.getCode()) {
            return decodeDataChunk(in, remaining);
        } else if (typeCode == PrivateFrame.Type.TRANSFER_ACK.getCode()) {
            return decodeTransferAck(in, remaining);
        } else {
            throw new IOException(String.format("Unknown frame code: 0x%02X", typeCode));
        }
    }

    // ------------------------------------------------------------------------
    // Encoding Helpers
    // ------------------------------------------------------------------------

    private void encodeTransferInit(PrivateFrame frame, DataOutputStream dos) throws IOException {
        dos.writeByte(PrivateFrame.Type.TRANSFER_INIT.getCode());

        byte transferTypeCode = frame.getTransferType() == PrivateFrame.TransferType.TEXT
                ? WIRE_TRANSFER_TYPE_TEXT
                : WIRE_TRANSFER_TYPE_FILE;
        dos.writeByte(transferTypeCode);

        byte[] senderIdBytes = encodeStrictUtf8(frame.getSenderId(), "senderId");
        if (senderIdBytes.length < 1 || senderIdBytes.length > MAX_SENDER_ID_BYTES) {
            throw new IOException("senderId length must be between 1 and " + MAX_SENDER_ID_BYTES
                    + " UTF-8 bytes, got " + senderIdBytes.length);
        }
        dos.writeShort(senderIdBytes.length);
        dos.write(senderIdBytes);

        if (frame.getTransferType() == PrivateFrame.TransferType.FILE) {
            if (frame.getFileName() == null || frame.getFileName().isBlank()) {
                throw new IOException("fileName is required for FILE transfers");
            }
            byte[] fileNameBytes = encodeStrictUtf8(frame.getFileName(), "fileName");
            if (fileNameBytes.length < 1 || fileNameBytes.length > MAX_FILE_NAME_BYTES) {
                throw new IOException("fileName length must be between 1 and " + MAX_FILE_NAME_BYTES
                        + " UTF-8 bytes, got " + fileNameBytes.length);
            }
            dos.writeByte(0x01); // hasFileName = 1
            dos.writeShort(fileNameBytes.length);
            dos.write(fileNameBytes);

            if (frame.getFileSizeBytes() > maxFileSizeBytes) {
                throw new IOException("FILE size " + frame.getFileSizeBytes()
                        + " exceeds configured 25 MB limit (" + maxFileSizeBytes + " bytes)");
            }
        } else {
            if (frame.getFileName() != null) {
                byte[] fileNameBytes = encodeStrictUtf8(frame.getFileName(), "fileName");
                dos.writeByte(0x01); // hasFileName = 1
                dos.writeShort(fileNameBytes.length);
                dos.write(fileNameBytes);
            } else {
                dos.writeByte(0x00); // hasFileName = 0
            }
        }

        dos.writeLong(frame.getFileSizeBytes());

        validateSha256(frame.getSha256Hex());
        byte[] shaBytes = encodeStrictUtf8(frame.getSha256Hex(), "sha256Hex");
        dos.writeShort(shaBytes.length);
        dos.write(shaBytes);

        byte[] keyBytes = frame.getEncryptedSessionKey();
        if (keyBytes == null || keyBytes.length == 0) {
            throw new IOException("encryptedSessionKey must not be null or empty");
        }
        dos.writeShort(keyBytes.length);
        dos.write(keyBytes);
    }

    private void encodeDataChunk(PrivateFrame frame, DataOutputStream dos) throws IOException {
        if (frame.getSequenceNumber() < 0) {
            throw new IOException("sequenceNumber must not be negative: " + frame.getSequenceNumber());
        }
        byte[] iv = frame.getIv();
        if (iv == null || iv.length != GCM_IV_LENGTH) {
            throw new IOException("IV must be exactly 12 bytes");
        }
        byte[] payload = frame.getEncryptedPayload();
        if (payload == null || payload.length == 0) {
            throw new IOException("encryptedPayload must not be null or empty");
        }

        dos.writeByte(PrivateFrame.Type.DATA_CHUNK.getCode());
        dos.writeInt(frame.getSequenceNumber());
        dos.write(iv);
        dos.writeInt(payload.length);
        dos.write(payload);
    }

    private void encodeTransferAck(PrivateFrame frame, DataOutputStream dos) throws IOException {
        dos.writeByte(PrivateFrame.Type.TRANSFER_ACK.getCode());

        byte statusCode = switch (frame.getStatus()) {
            case SUCCESS -> WIRE_ACK_STATUS_SUCCESS;
            case FAILED_CHECKSUM -> WIRE_ACK_STATUS_FAILED_CHECKSUM;
            case FAILED_SECURITY -> WIRE_ACK_STATUS_FAILED_SECURITY;
        };
        dos.writeByte(statusCode);

        byte[] msgBytes = encodeStrictUtf8(frame.getMessage(), "message");
        if (msgBytes.length > MAX_ACK_MESSAGE_BYTES) {
            throw new IOException("ACK message length " + msgBytes.length
                    + " exceeds maximum allowed limit of " + MAX_ACK_MESSAGE_BYTES + " UTF-8 bytes");
        }
        dos.writeShort(msgBytes.length);
        dos.write(msgBytes);
    }

    // ------------------------------------------------------------------------
    // Decoding Helpers
    // ------------------------------------------------------------------------

    private PrivateFrame decodeTransferInit(InputStream in, int remaining) throws IOException {
        checkRemaining(remaining, 1, "transferType");
        int transferTypeCode = readByte(in, "transferType");
        remaining -= 1;

        PrivateFrame.TransferType transferType;
        if (transferTypeCode == WIRE_TRANSFER_TYPE_TEXT) {
            transferType = PrivateFrame.TransferType.TEXT;
        } else if (transferTypeCode == WIRE_TRANSFER_TYPE_FILE) {
            transferType = PrivateFrame.TransferType.FILE;
        } else {
            throw new IOException(String.format("Invalid TransferType code: 0x%02X", transferTypeCode));
        }

        checkRemaining(remaining, 2, "senderIdLength");
        int senderIdLen = readUnsignedShort(in, "senderIdLength");
        remaining -= 2;

        checkRemaining(remaining, senderIdLen, "senderId");
        if (senderIdLen < 1 || senderIdLen > MAX_SENDER_ID_BYTES) {
            throw new IOException("Invalid senderId length: " + senderIdLen
                    + " (must be between 1 and " + MAX_SENDER_ID_BYTES + " UTF-8 bytes)");
        }
        byte[] senderIdBytes = readBytes(in, senderIdLen, "senderId");
        remaining -= senderIdLen;
        String senderId = decodeStrictUtf8(senderIdBytes, "senderId");
        if (senderId.isBlank()) {
            throw new IOException("senderId must not be blank");
        }

        checkRemaining(remaining, 1, "hasFileName");
        int hasFileName = readByte(in, "hasFileName");
        remaining -= 1;

        if (hasFileName != 0x00 && hasFileName != 0x01) {
            throw new IOException("Invalid hasFileName flag: " + hasFileName + " (must be 0x00 or 0x01)");
        }
        if (transferType == PrivateFrame.TransferType.FILE && hasFileName == 0x00) {
            throw new IOException("fileName is required for FILE transfers");
        }

        String fileName = null;
        if (hasFileName == 0x01) {
            checkRemaining(remaining, 2, "fileNameLength");
            int fileNameLen = readUnsignedShort(in, "fileNameLength");
            remaining -= 2;

            checkRemaining(remaining, fileNameLen, "fileName");
            if (fileNameLen < 1 || fileNameLen > MAX_FILE_NAME_BYTES) {
                throw new IOException("Invalid fileName length: " + fileNameLen
                        + " (must be between 1 and " + MAX_FILE_NAME_BYTES + " UTF-8 bytes)");
            }
            byte[] fileNameBytes = readBytes(in, fileNameLen, "fileName");
            remaining -= fileNameLen;
            fileName = decodeStrictUtf8(fileNameBytes, "fileName");
            if (fileName.isBlank()) {
                throw new IOException("fileName must not be blank");
            }
        }

        checkRemaining(remaining, 8, "fileSizeBytes");
        long fileSizeBytes = readLong(in, "fileSizeBytes");
        remaining -= 8;

        if (fileSizeBytes < 0) {
            throw new IOException("fileSizeBytes must not be negative: " + fileSizeBytes);
        }
        if (transferType == PrivateFrame.TransferType.FILE && fileSizeBytes > maxFileSizeBytes) {
            throw new IOException("FILE size " + fileSizeBytes
                    + " exceeds configured 25 MB limit (" + maxFileSizeBytes + " bytes)");
        }

        checkRemaining(remaining, 2, "sha256HexLength");
        int shaLen = readUnsignedShort(in, "sha256HexLength");
        remaining -= 2;

        checkRemaining(remaining, shaLen, "sha256Hex");
        byte[] shaBytes = readBytes(in, shaLen, "sha256Hex");
        remaining -= shaLen;
        String sha256Hex = decodeStrictUtf8(shaBytes, "sha256Hex");
        validateSha256(sha256Hex);

        checkRemaining(remaining, 2, "sessionKeyLength");
        int keyLen = readUnsignedShort(in, "sessionKeyLength");
        remaining -= 2;

        checkRemaining(remaining, keyLen, "session key");
        if (keyLen == 0) {
            throw new IOException("Invalid session key: length is zero");
        }
        byte[] keyBytes = readBytes(in, keyLen, "session key");
        remaining -= keyLen;

        checkNoTrailingBytes(remaining);

        return PrivateFrame.init(transferType, senderId, fileName, fileSizeBytes, sha256Hex, keyBytes);
    }

    private PrivateFrame decodeDataChunk(InputStream in, int remaining) throws IOException {
        checkRemaining(remaining, 4, "sequenceNumber");
        int sequenceNumber = readInt(in, "sequenceNumber");
        remaining -= 4;

        if (sequenceNumber < 0) {
            throw new IOException("DATA_CHUNK sequence number must not be negative: " + sequenceNumber);
        }

        checkRemaining(remaining, GCM_IV_LENGTH, "IV");
        byte[] iv = readBytes(in, GCM_IV_LENGTH, "IV");
        remaining -= GCM_IV_LENGTH;

        checkRemaining(remaining, 4, "payloadLength");
        int payloadLength = readInt(in, "payloadLength");
        remaining -= 4;

        checkRemaining(remaining, payloadLength, "payload");
        if (payloadLength <= 0) {
            throw new IOException("DATA_CHUNK payload length must be positive, got: " + payloadLength);
        }
        byte[] payload = readBytes(in, payloadLength, "payload");
        remaining -= payloadLength;

        checkNoTrailingBytes(remaining);

        return PrivateFrame.chunk(sequenceNumber, iv, payload);
    }

    private PrivateFrame decodeTransferAck(InputStream in, int remaining) throws IOException {
        checkRemaining(remaining, 1, "ackStatus");
        int statusCode = readByte(in, "ackStatus");
        remaining -= 1;

        PrivateFrame.AckStatus status;
        if (statusCode == WIRE_ACK_STATUS_SUCCESS) {
            status = PrivateFrame.AckStatus.SUCCESS;
        } else if (statusCode == WIRE_ACK_STATUS_FAILED_CHECKSUM) {
            status = PrivateFrame.AckStatus.FAILED_CHECKSUM;
        } else if (statusCode == WIRE_ACK_STATUS_FAILED_SECURITY) {
            status = PrivateFrame.AckStatus.FAILED_SECURITY;
        } else {
            throw new IOException(String.format("Invalid AckStatus code: 0x%02X", statusCode));
        }

        checkRemaining(remaining, 2, "messageLength");
        int msgLen = readUnsignedShort(in, "messageLength");
        remaining -= 2;

        checkRemaining(remaining, msgLen, "message");
        if (msgLen > MAX_ACK_MESSAGE_BYTES) {
            throw new IOException("ACK message length " + msgLen
                    + " exceeds maximum allowed limit of " + MAX_ACK_MESSAGE_BYTES + " UTF-8 bytes");
        }
        byte[] msgBytes = readBytes(in, msgLen, "message");
        remaining -= msgLen;
        String message = decodeStrictUtf8(msgBytes, "message");

        checkNoTrailingBytes(remaining);

        return PrivateFrame.ack(status, message);
    }

    // ------------------------------------------------------------------------
    // Low-Level Stream Helpers & Boundary Checks
    // ------------------------------------------------------------------------

    private void checkRemaining(int remaining, int required, String fieldName) throws IOException {
        if (remaining < required) {
            throw new IOException("Malformed frame: " + fieldName + " length exceeds frame body boundary");
        }
    }

    private void checkNoTrailingBytes(int remaining) throws IOException {
        if (remaining > 0) {
            throw new IOException("Malformed frame: " + remaining
                    + " unparsed trailing bytes remaining in frame body");
        }
    }

    private int readByte(InputStream in, String fieldName) throws IOException {
        int b = in.read();
        if (b == -1) {
            throw new EOFException("Premature end of stream while reading " + fieldName);
        }
        return b;
    }

    private int readUnsignedShort(InputStream in, String fieldName) throws IOException {
        int b0 = readByte(in, fieldName);
        int b1 = readByte(in, fieldName);
        return ((b0 & 0xFF) << 8) | (b1 & 0xFF);
    }

    private int readInt(InputStream in, String fieldName) throws IOException {
        int b0 = readByte(in, fieldName);
        int b1 = readByte(in, fieldName);
        int b2 = readByte(in, fieldName);
        int b3 = readByte(in, fieldName);
        return ((b0 & 0xFF) << 24) | ((b1 & 0xFF) << 16) | ((b2 & 0xFF) << 8) | (b3 & 0xFF);
    }

    private long readLong(InputStream in, String fieldName) throws IOException {
        long high = readInt(in, fieldName);
        long low = readInt(in, fieldName) & 0xFFFFFFFFL;
        return (high << 32) | low;
    }

    private byte[] readBytes(InputStream in, int length, String fieldName) throws IOException {
        byte[] data = new byte[length];
        int totalRead = 0;
        while (totalRead < length) {
            int read = in.read(data, totalRead, length - totalRead);
            if (read == -1) {
                throw new EOFException("Premature end of stream while reading " + fieldName
                        + ": expected " + length + " bytes, read " + totalRead);
            }
            totalRead += read;
        }
        return data;
    }

    // ------------------------------------------------------------------------
    // Validation & Strict Charset Utilities
    // ------------------------------------------------------------------------

    private byte[] encodeStrictUtf8(String str, String fieldName) throws IOException {
        if (str == null) {
            return new byte[0];
        }
        try {
            ByteBuffer bb = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(str));
            byte[] bytes = new byte[bb.remaining()];
            bb.get(bytes);
            return bytes;
        } catch (CharacterCodingException e) {
            throw new IOException("Failed to strictly encode " + fieldName + " to UTF-8", e);
        }
    }

    private String decodeStrictUtf8(byte[] bytes, String fieldName) throws IOException {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        try {
            CharBuffer cb = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes));
            return cb.toString();
        } catch (CharacterCodingException e) {
            throw new IOException("Malformed UTF-8 sequence detected in " + fieldName, e);
        }
    }

    private void validateSha256(String sha256Hex) throws IOException {
        if (sha256Hex == null || sha256Hex.length() != SHA256_HEX_LENGTH) {
            throw new IOException("Invalid SHA-256 digest: must be exactly "
                    + SHA256_HEX_LENGTH + " hexadecimal characters, got: " + sha256Hex);
        }
        for (int i = 0; i < SHA256_HEX_LENGTH; i++) {
            char c = sha256Hex.charAt(i);
            boolean isHex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!isHex) {
                throw new IOException("Invalid SHA-256 digest: contains non-hexadecimal character '"
                        + c + "' in " + sha256Hex);
            }
        }
    }
}
