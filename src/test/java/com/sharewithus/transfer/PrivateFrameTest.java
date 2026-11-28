package com.sharewithus.transfer;

import com.sharewithus.crypto.CryptoHelper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * TDD Unit Tests for {@link PrivateFrame}.
 *
 * Verifies protocol framing models for TCP 5001 direct private transfers:
 * 1. Frame types and protocol code mappings (0x10, 0x11, 0x12)
 * 2. TRANSFER_INIT frame data, validation, and immutability
 * 3. DATA_CHUNK frame data, 12-byte IV requirement, sequence numbers, and immutability
 * 4. TRANSFER_ACK frame data and statuses
 * 5. Defensive copying of all mutable byte arrays
 */
class PrivateFrameTest {

    private static final byte[] VALID_KEY = "12345678901234567890123456789012".getBytes(StandardCharsets.UTF_8);
    private static final byte[] VALID_IV = new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};
    private static final byte[] VALID_PAYLOAD = "encrypted-gcm-payload-with-tag".getBytes(StandardCharsets.UTF_8);
    private static final String VALID_SHA256 = "b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9";

    // ------------------------------------------------------------------------
    // 1. Frame Type & Protocol Code Mapping
    // ------------------------------------------------------------------------

    @Test
    @DisplayName("Frame types should map to their exact protocol codes: INIT=0x10, CHUNK=0x11, ACK=0x12")
    void frameTypes_shouldMapToCorrectProtocolCodes() {
        assertThat(PrivateFrame.Type.TRANSFER_INIT.getCode()).isEqualTo((byte) 0x10);
        assertThat(PrivateFrame.Type.DATA_CHUNK.getCode()).isEqualTo((byte) 0x11);
        assertThat(PrivateFrame.Type.TRANSFER_ACK.getCode()).isEqualTo((byte) 0x12);
    }

    @Test
    @DisplayName("fromCode should resolve byte codes back to their corresponding Frame Type")
    void fromCode_shouldResolveCorrectFrameTypes() {
        assertThat(PrivateFrame.Type.fromCode((byte) 0x10)).isEqualTo(PrivateFrame.Type.TRANSFER_INIT);
        assertThat(PrivateFrame.Type.fromCode((byte) 0x11)).isEqualTo(PrivateFrame.Type.DATA_CHUNK);
        assertThat(PrivateFrame.Type.fromCode((byte) 0x12)).isEqualTo(PrivateFrame.Type.TRANSFER_ACK);
    }

    @ParameterizedTest
    @ValueSource(bytes = {0x00, 0x01, 0x09, 0x13, (byte) 0xFF})
    @DisplayName("fromCode should reject unknown or unsupported protocol codes with IllegalArgumentException")
    void fromCode_shouldRejectUnknownCodes(byte unknownCode) {
        assertThatThrownBy(() -> PrivateFrame.Type.fromCode(unknownCode))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown frame code");
    }

    @Test
    @DisplayName("AckStatus enum should define SUCCESS, FAILED_CHECKSUM, and FAILED_SECURITY")
    void ackStatus_shouldContainRequiredStatuses() {
        assertThat(PrivateFrame.AckStatus.valueOf("SUCCESS")).isEqualTo(PrivateFrame.AckStatus.SUCCESS);
        assertThat(PrivateFrame.AckStatus.valueOf("FAILED_CHECKSUM")).isEqualTo(PrivateFrame.AckStatus.FAILED_CHECKSUM);
        assertThat(PrivateFrame.AckStatus.valueOf("FAILED_SECURITY")).isEqualTo(PrivateFrame.AckStatus.FAILED_SECURITY);
    }

    @Test
    @DisplayName("TransferType enum should define TEXT and FILE")
    void transferType_shouldContainRequiredTypes() {
        assertThat(PrivateFrame.TransferType.valueOf("TEXT")).isEqualTo(PrivateFrame.TransferType.TEXT);
        assertThat(PrivateFrame.TransferType.valueOf("FILE")).isEqualTo(PrivateFrame.TransferType.FILE);
    }

    // ------------------------------------------------------------------------
    // 2. TRANSFER_INIT Frame Creation & Validation
    // ------------------------------------------------------------------------

    @Test
    @DisplayName("init should correctly represent a valid FILE transfer frame")
    void init_shouldCreateValidFileTransferFrame() {
        PrivateFrame frame = PrivateFrame.init(
                PrivateFrame.TransferType.FILE,
                "user-alice",
                "document.pdf",
                2048L,
                VALID_SHA256,
                VALID_KEY
        );

        assertThat(frame.getType()).isEqualTo(PrivateFrame.Type.TRANSFER_INIT);
        assertThat(frame.getTransferType()).isEqualTo(PrivateFrame.TransferType.FILE);
        assertThat(frame.getSenderId()).isEqualTo("user-alice");
        assertThat(frame.getFileName()).isEqualTo("document.pdf");
        assertThat(frame.getFileSizeBytes()).isEqualTo(2048L);
        assertThat(frame.getSha256Hex()).isEqualTo(VALID_SHA256);
        assertThat(frame.getEncryptedSessionKey()).isEqualTo(VALID_KEY);
    }

    @Test
    @DisplayName("init should correctly represent a valid TEXT transfer frame without a fileName")
    void init_shouldCreateValidTextTransferFrame() {
        PrivateFrame frame = PrivateFrame.init(
                PrivateFrame.TransferType.TEXT,
                "user-bob",
                null,
                42L,
                VALID_SHA256,
                VALID_KEY
        );

        assertThat(frame.getType()).isEqualTo(PrivateFrame.Type.TRANSFER_INIT);
        assertThat(frame.getTransferType()).isEqualTo(PrivateFrame.TransferType.TEXT);
        assertThat(frame.getSenderId()).isEqualTo("user-bob");
        assertThat(frame.getFileName()).isNull();
        assertThat(frame.getFileSizeBytes()).isEqualTo(42L);
        assertThat(frame.getSha256Hex()).isEqualTo(VALID_SHA256);
        assertThat(frame.getEncryptedSessionKey()).isEqualTo(VALID_KEY);
    }

    @Test
    @DisplayName("init should reject null TransferType")
    void init_shouldRejectNullTransferType() {
        assertThatThrownBy(() -> PrivateFrame.init(
                null,
                "user-alice",
                "document.pdf",
                100L,
                VALID_SHA256,
                VALID_KEY
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("init should reject blank or empty senderId")
    void init_shouldRejectBlankSenderId(String blankSender) {
        assertThatThrownBy(() -> PrivateFrame.init(
                PrivateFrame.TransferType.FILE,
                blankSender,
                "document.pdf",
                100L,
                VALID_SHA256,
                VALID_KEY
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("init should reject null senderId")
    void init_shouldRejectNullSenderId() {
        assertThatThrownBy(() -> PrivateFrame.init(
                PrivateFrame.TransferType.FILE,
                null,
                "document.pdf",
                100L,
                VALID_SHA256,
                VALID_KEY
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("init for FILE transfer should reject blank fileName")
    void init_fileTransfer_shouldRejectBlankFileName(String blankName) {
        assertThatThrownBy(() -> PrivateFrame.init(
                PrivateFrame.TransferType.FILE,
                "user-alice",
                blankName,
                100L,
                VALID_SHA256,
                VALID_KEY
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("init for FILE transfer should reject null fileName")
    void init_fileTransfer_shouldRejectNullFileName() {
        assertThatThrownBy(() -> PrivateFrame.init(
                PrivateFrame.TransferType.FILE,
                "user-alice",
                null,
                100L,
                VALID_SHA256,
                VALID_KEY
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("init should reject negative fileSizeBytes")
    void init_shouldRejectNegativeFileSize() {
        assertThatThrownBy(() -> PrivateFrame.init(
                PrivateFrame.TransferType.FILE,
                "user-alice",
                "document.pdf",
                -1L,
                VALID_SHA256,
                VALID_KEY
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("init should reject null or empty encryptedSessionKey")
    void init_shouldRejectNullOrEmptySessionKey() {
        assertThatThrownBy(() -> PrivateFrame.init(
                PrivateFrame.TransferType.FILE,
                "user-alice",
                "document.pdf",
                100L,
                VALID_SHA256,
                null
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> PrivateFrame.init(
                PrivateFrame.TransferType.FILE,
                "user-alice",
                "document.pdf",
                100L,
                VALID_SHA256,
                new byte[0]
        )).isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------------
    // 3. DATA_CHUNK Frame Creation & Validation
    // ------------------------------------------------------------------------

    @Test
    @DisplayName("chunk should correctly represent a valid DATA_CHUNK frame")
    void chunk_shouldCreateValidDataFrame() {
        PrivateFrame frame = PrivateFrame.chunk(0, VALID_IV, VALID_PAYLOAD);

        assertThat(frame.getType()).isEqualTo(PrivateFrame.Type.DATA_CHUNK);
        assertThat(frame.getSequenceNumber()).isEqualTo(0);
        assertThat(frame.getIv()).isEqualTo(VALID_IV);
        assertThat(frame.getEncryptedPayload()).isEqualTo(VALID_PAYLOAD);
    }

    @Test
    @DisplayName("chunk should reject negative sequence numbers")
    void chunk_shouldRejectNegativeSequenceNumber() {
        assertThatThrownBy(() -> PrivateFrame.chunk(-1, VALID_IV, VALID_PAYLOAD))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("chunk should strictly require a 12-byte IV matching GCM specification")
    void chunk_shouldRequireExact12ByteIv() {
        byte[] shortIv = new byte[11];
        byte[] longIv = new byte[13];
        byte[] exact12ByteIv = new byte[CryptoHelper.GCM_IV_LENGTH_BYTES]; // 12

        assertThatThrownBy(() -> PrivateFrame.chunk(0, null, VALID_PAYLOAD))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> PrivateFrame.chunk(0, shortIv, VALID_PAYLOAD))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("12");

        assertThatThrownBy(() -> PrivateFrame.chunk(0, longIv, VALID_PAYLOAD))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("12");

        // Exactly 12 bytes must succeed
        PrivateFrame frame = PrivateFrame.chunk(0, exact12ByteIv, VALID_PAYLOAD);
        assertThat(frame.getIv()).hasSize(12);
    }

    @Test
    @DisplayName("chunk should reject null or empty encryptedPayload")
    void chunk_shouldRejectNullOrEmptyPayload() {
        assertThatThrownBy(() -> PrivateFrame.chunk(0, VALID_IV, null))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> PrivateFrame.chunk(0, VALID_IV, new byte[0]))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------------
    // 4. TRANSFER_ACK Frame Creation & Validation
    // ------------------------------------------------------------------------

    @Test
    @DisplayName("ack should correctly represent a valid TRANSFER_ACK frame")
    void ack_shouldCreateValidAckFrame() {
        PrivateFrame frame = PrivateFrame.ack(PrivateFrame.AckStatus.SUCCESS, "File transfer complete and verified");

        assertThat(frame.getType()).isEqualTo(PrivateFrame.Type.TRANSFER_ACK);
        assertThat(frame.getStatus()).isEqualTo(PrivateFrame.AckStatus.SUCCESS);
        assertThat(frame.getMessage()).isEqualTo("File transfer complete and verified");
    }

    @Test
    @DisplayName("ack should allow empty or null message by converting to empty string")
    void ack_shouldHandleNullOrEmptyMessage() {
        PrivateFrame frameNullMsg = PrivateFrame.ack(PrivateFrame.AckStatus.FAILED_CHECKSUM, null);
        assertThat(frameNullMsg.getMessage()).isNotNull().isEmpty();

        PrivateFrame frameEmptyMsg = PrivateFrame.ack(PrivateFrame.AckStatus.FAILED_SECURITY, "");
        assertThat(frameEmptyMsg.getMessage()).isEmpty();
    }

    @Test
    @DisplayName("ack should reject null AckStatus")
    void ack_shouldRejectNullStatus() {
        assertThatThrownBy(() -> PrivateFrame.ack(null, "some message"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------------
    // 5. Defensive Copying & Immutability of Byte Arrays
    // ------------------------------------------------------------------------

    @Test
    @DisplayName("init should defensively copy encryptedSessionKey on input and return")
    void init_shouldDefensivelyCopySessionKey() {
        byte[] originalKey = Arrays.copyOf(VALID_KEY, VALID_KEY.length);

        PrivateFrame frame = PrivateFrame.init(
                PrivateFrame.TransferType.FILE,
                "user-alice",
                "document.pdf",
                100L,
                VALID_SHA256,
                originalKey
        );

        // Mutating the input array must not affect the frame's stored key
        originalKey[0] ^= 0xFF;
        assertThat(frame.getEncryptedSessionKey()[0]).isEqualTo(VALID_KEY[0]);

        // Mutating the returned array must not affect the frame's internal state
        byte[] retrievedKey = frame.getEncryptedSessionKey();
        retrievedKey[0] ^= 0xFF;
        assertThat(frame.getEncryptedSessionKey()[0]).isEqualTo(VALID_KEY[0]);
    }

    @Test
    @DisplayName("chunk should defensively copy IV on input and return")
    void chunk_shouldDefensivelyCopyIv() {
        byte[] originalIv = Arrays.copyOf(VALID_IV, VALID_IV.length);

        PrivateFrame frame = PrivateFrame.chunk(1, originalIv, VALID_PAYLOAD);

        // Mutate input array
        originalIv[0] ^= 0xFF;
        assertThat(frame.getIv()[0]).isEqualTo(VALID_IV[0]);

        // Mutate returned array
        byte[] retrievedIv = frame.getIv();
        retrievedIv[0] ^= 0xFF;
        assertThat(frame.getIv()[0]).isEqualTo(VALID_IV[0]);
    }

    @Test
    @DisplayName("chunk should defensively copy encryptedPayload on input and return")
    void chunk_shouldDefensivelyCopyPayload() {
        byte[] originalPayload = Arrays.copyOf(VALID_PAYLOAD, VALID_PAYLOAD.length);

        PrivateFrame frame = PrivateFrame.chunk(1, VALID_IV, originalPayload);

        // Mutate input array
        originalPayload[0] ^= 0xFF;
        assertThat(frame.getEncryptedPayload()[0]).isEqualTo(VALID_PAYLOAD[0]);

        // Mutate returned array
        byte[] retrievedPayload = frame.getEncryptedPayload();
        retrievedPayload[0] ^= 0xFF;
        assertThat(frame.getEncryptedPayload()[0]).isEqualTo(VALID_PAYLOAD[0]);
    }
}
