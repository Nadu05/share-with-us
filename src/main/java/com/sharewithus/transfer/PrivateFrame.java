package com.sharewithus.transfer;

import java.util.Objects;

/**
 * Immutable model for the current local TCP 5001 direct-transfer frame implementation.
 *
 * <p>These frame values are not an approved/versioned interoperation contract.
 * The application carries its random AES key in the {@code encryptedSessionKey}
 * field inside mutually authenticated TLS, after the peer certificate pin is
 * approved; the key is not independently encrypted.</p>
 *
 * Supports three frame types:
 * 1. TRANSFER_INIT (0x10) – Announces a direct private text or file transfer with metadata and session key bytes.
 * 2. DATA_CHUNK (0x11) – Carries an AES-256-GCM encrypted payload chunk with a 12-byte IV and sequence number.
 * 3. TRANSFER_ACK (0x12) – Confirms receipt and SHA-256/GCM integrity verification status.
 */
public final class PrivateFrame {

    public static final int GCM_IV_LENGTH = 12;

    /**
     * Protocol wire codes for TCP 5001 frames.
     */
    public enum Type {
        TRANSFER_INIT((byte) 0x10),
        DATA_CHUNK((byte) 0x11),
        TRANSFER_ACK((byte) 0x12);

        private final byte code;

        Type(byte code) {
            this.code = code;
        }

        public byte getCode() {
            return code;
        }

        public static Type fromCode(byte code) {
            for (Type type : values()) {
                if (type.code == code) {
                    return type;
                }
            }
            throw new IllegalArgumentException(String.format("Unknown frame code: 0x%02X", code));
        }
    }

    public enum TransferType {
        TEXT,
        FILE
    }

    public enum AckStatus {
        SUCCESS,
        FAILED_CHECKSUM,
        FAILED_SECURITY
    }

    private final Type type;
    private final TransferType transferType;
    private final String senderId;
    private final String fileName;
    private final long fileSizeBytes;
    private final String sha256Hex;
    private final byte[] encryptedSessionKey;
    private final int sequenceNumber;
    private final byte[] iv;
    private final byte[] encryptedPayload;
    private final AckStatus status;
    private final String message;

    private PrivateFrame(
            Type type,
            TransferType transferType,
            String senderId,
            String fileName,
            long fileSizeBytes,
            String sha256Hex,
            byte[] encryptedSessionKey,
            int sequenceNumber,
            byte[] iv,
            byte[] encryptedPayload,
            AckStatus status,
            String message
    ) {
        this.type = type;
        this.transferType = transferType;
        this.senderId = senderId;
        this.fileName = fileName;
        this.fileSizeBytes = fileSizeBytes;
        this.sha256Hex = sha256Hex;
        this.encryptedSessionKey = encryptedSessionKey != null ? encryptedSessionKey.clone() : null;
        this.sequenceNumber = sequenceNumber;
        this.iv = iv != null ? iv.clone() : null;
        this.encryptedPayload = encryptedPayload != null ? encryptedPayload.clone() : null;
        this.status = status;
        this.message = message != null ? message : "";
    }

    /**
     * Creates a {@link Type#TRANSFER_INIT} frame.
     *
     * @param transferType        TEXT or FILE (must not be null)
     * @param senderId            id of the sending member (must not be null or blank)
     * @param fileName            original filename (required for FILE, optional for TEXT)
     * @param fileSizeBytes       total payload/file size in bytes (must be non-negative)
     * @param sha256Hex           expected SHA-256 hex digest
     * @param encryptedSessionKey encrypted AES-256 session key (must not be null or empty)
     * @return a valid immutable TRANSFER_INIT frame
     */
    public static PrivateFrame init(
            TransferType transferType,
            String senderId,
            String fileName,
            long fileSizeBytes,
            String sha256Hex,
            byte[] encryptedSessionKey
    ) {
        if (transferType == null) {
            throw new IllegalArgumentException("TransferType must not be null");
        }
        if (senderId == null || senderId.isBlank()) {
            throw new IllegalArgumentException("senderId must not be null or blank");
        }
        if (transferType == TransferType.FILE && (fileName == null || fileName.isBlank())) {
            throw new IllegalArgumentException("fileName must not be null or blank for FILE transfers");
        }
        if (fileSizeBytes < 0) {
            throw new IllegalArgumentException("fileSizeBytes must not be negative: " + fileSizeBytes);
        }
        if (encryptedSessionKey == null || encryptedSessionKey.length == 0) {
            throw new IllegalArgumentException("encryptedSessionKey must not be null or empty");
        }

        return new PrivateFrame(
                Type.TRANSFER_INIT,
                transferType,
                senderId,
                fileName,
                fileSizeBytes,
                sha256Hex,
                encryptedSessionKey,
                0,
                null,
                null,
                null,
                ""
        );
    }

    /**
     * Creates a {@link Type#DATA_CHUNK} frame.
     *
     * @param sequenceNumber   zero-based index of this chunk (must be non-negative)
     * @param iv               12-byte initialization vector (must be non-null and exactly 12 bytes)
     * @param encryptedPayload AES-GCM encrypted bytes with authentication tag (must not be null or empty)
     * @return a valid immutable DATA_CHUNK frame
     */
    public static PrivateFrame chunk(int sequenceNumber, byte[] iv, byte[] encryptedPayload) {
        if (sequenceNumber < 0) {
            throw new IllegalArgumentException("sequenceNumber must not be negative: " + sequenceNumber);
        }
        if (iv == null || iv.length != GCM_IV_LENGTH) {
            throw new IllegalArgumentException(String.format(
                    "IV must be exactly 12 bytes, got %s",
                    iv == null ? "null" : iv.length
            ));
        }
        if (encryptedPayload == null || encryptedPayload.length == 0) {
            throw new IllegalArgumentException("encryptedPayload must not be null or empty");
        }

        return new PrivateFrame(
                Type.DATA_CHUNK,
                null,
                null,
                null,
                0,
                null,
                null,
                sequenceNumber,
                iv,
                encryptedPayload,
                null,
                ""
        );
    }

    /**
     * Creates a {@link Type#TRANSFER_ACK} frame.
     *
     * @param status  result status (SUCCESS, FAILED_CHECKSUM, FAILED_SECURITY) (must not be null)
     * @param message descriptive status or error message (null defaults to empty string)
     * @return a valid immutable TRANSFER_ACK frame
     */
    public static PrivateFrame ack(AckStatus status, String message) {
        if (status == null) {
            throw new IllegalArgumentException("AckStatus must not be null");
        }

        return new PrivateFrame(
                Type.TRANSFER_ACK,
                null,
                null,
                null,
                0,
                null,
                null,
                0,
                null,
                null,
                status,
                message
        );
    }

    public Type getType() {
        return type;
    }

    public TransferType getTransferType() {
        return transferType;
    }

    public String getSenderId() {
        return senderId;
    }

    public String getFileName() {
        return fileName;
    }

    public long getFileSizeBytes() {
        return fileSizeBytes;
    }

    public String getSha256Hex() {
        return sha256Hex;
    }

    public byte[] getEncryptedSessionKey() {
        return encryptedSessionKey != null ? encryptedSessionKey.clone() : null;
    }

    public int getSequenceNumber() {
        return sequenceNumber;
    }

    public byte[] getIv() {
        return iv != null ? iv.clone() : null;
    }

    public byte[] getEncryptedPayload() {
        return encryptedPayload != null ? encryptedPayload.clone() : null;
    }

    public AckStatus getStatus() {
        return status;
    }

    public String getMessage() {
        return message;
    }
}
