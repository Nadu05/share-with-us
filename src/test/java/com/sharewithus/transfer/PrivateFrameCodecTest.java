package com.sharewithus.transfer;

import com.sharewithus.config.AppProperties;
import com.sharewithus.crypto.CryptoHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * TDD Unit Tests for {@link PrivateFrameCodec}.
 *
 * Verifies length-prefixed binary wire encoding and decoding on TCP 5001:
 * 1. Happy-path roundtrip for TRANSFER_INIT, DATA_CHUNK, and TRANSFER_ACK
 * 2. Exact wire framing sizes and 64 KB chunk + 16-byte AES-GCM tag calculations
 * 3. Multi-frame streaming, boundary preservation, and IV uniqueness across chunks
 * 4. Clean EOF vs. truncated frame EOFException handling
 * 5. Strict UTF-8 validation (malformed sequence rejection in senderId and fileName on encode & decode)
 * 6. UTF-8 byte boundary constraints on encode and decode (senderId <= 255 B, fileName <= 1024 B, ACK msg <= 4096 B)
 * 7. Strict 64-hex character SHA-256 validation on encode and decode
 * 8. Configured 25 MB FILE size limit vs. unconstrained TEXT transfers
 * 9. Defensive frame body length checking (zero, negative, sub-field overflow, and proposed 128 KB limit)
 * 10. Strict wire protocol field validations (zero-length fields, missing flags, negative seqNums, trailing unparsed bytes)
 */
class PrivateFrameCodecTest {

    private static final String VALID_SHA256 = "b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9";
    private static final byte[] VALID_KEY = "12345678901234567890123456789012".getBytes(StandardCharsets.UTF_8);
    private static final byte[] VALID_IV = new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};

    private AppProperties appProperties;
    private long maxFileSizeBytes;
    private PrivateFrameCodec codec;

    @BeforeEach
    void setUp() {
        appProperties = new AppProperties();
        maxFileSizeBytes = appProperties.getFiles().getMaxSizeBytes(); // 26,214,400 bytes (25 MB)
        codec = new PrivateFrameCodec(appProperties);
    }

    // ------------------------------------------------------------------------
    // 1. Happy Path Roundtrip Tests
    // ------------------------------------------------------------------------

    @Test
    @DisplayName("encode and decode FILE TRANSFER_INIT should preserve all fields and non-ASCII UTF-8 names")
    void encodeDecode_fileTransferInit_preservesAllFields() throws IOException {
        String nonAsciiSender = "user-üñîçødë-42";
        String nonAsciiFileName = "résumé-проекта.pdf";
        long fileSizeBytes = maxFileSizeBytes; // exactly 25 MB

        PrivateFrame originalFrame = PrivateFrame.init(
                PrivateFrame.TransferType.FILE,
                nonAsciiSender,
                nonAsciiFileName,
                fileSizeBytes,
                VALID_SHA256,
                VALID_KEY
        );

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        codec.encode(originalFrame, out);

        byte[] wireBytes = out.toByteArray();
        assertThat(wireBytes.length).isGreaterThan(4);

        ByteArrayInputStream in = new ByteArrayInputStream(wireBytes);
        PrivateFrame decodedFrame = codec.decode(in);

        assertThat(decodedFrame).isNotNull();
        assertThat(decodedFrame.getType()).isEqualTo(PrivateFrame.Type.TRANSFER_INIT);
        assertThat(decodedFrame.getTransferType()).isEqualTo(PrivateFrame.TransferType.FILE);
        assertThat(decodedFrame.getSenderId()).isEqualTo(nonAsciiSender);
        assertThat(decodedFrame.getFileName()).isEqualTo(nonAsciiFileName);
        assertThat(decodedFrame.getFileSizeBytes()).isEqualTo(fileSizeBytes);
        assertThat(decodedFrame.getSha256Hex()).isEqualTo(VALID_SHA256);
        assertThat(decodedFrame.getEncryptedSessionKey()).isEqualTo(VALID_KEY);
    }

    @Test
    @DisplayName("encode and decode TEXT TRANSFER_INIT should preserve null fileName and arbitrary size")
    void encodeDecode_textTransferInit_preservesNullFileName() throws IOException {
        long arbitraryTextSize = 50_000_000L; // TEXT does not inherit the 25 MB file limit

        PrivateFrame originalFrame = PrivateFrame.init(
                PrivateFrame.TransferType.TEXT,
                "alice",
                null,
                arbitraryTextSize,
                VALID_SHA256,
                VALID_KEY
        );

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        codec.encode(originalFrame, out);

        PrivateFrame decodedFrame = codec.decode(new ByteArrayInputStream(out.toByteArray()));

        assertThat(decodedFrame).isNotNull();
        assertThat(decodedFrame.getType()).isEqualTo(PrivateFrame.Type.TRANSFER_INIT);
        assertThat(decodedFrame.getTransferType()).isEqualTo(PrivateFrame.TransferType.TEXT);
        assertThat(decodedFrame.getSenderId()).isEqualTo("alice");
        assertThat(decodedFrame.getFileName()).isNull();
        assertThat(decodedFrame.getFileSizeBytes()).isEqualTo(arbitraryTextSize);
        assertThat(decodedFrame.getSha256Hex()).isEqualTo(VALID_SHA256);
        assertThat(decodedFrame.getEncryptedSessionKey()).isEqualTo(VALID_KEY);
    }

    @Test
    @DisplayName("encode and decode DATA_CHUNK should verify exact wire lengths for 64 KB chunk + 16 B tag")
    void encodeDecode_dataChunk_verifiesExactChunkAndPayloadSizes() throws IOException {
        int plaintextChunkSize = 65_536; // 64 KB
        int gcmAuthTagSize = CryptoHelper.GCM_TAG_LENGTH_BYTES; // 16 bytes
        int encryptedPayloadSize = plaintextChunkSize + gcmAuthTagSize; // 65,552 bytes

        byte[] encryptedPayload = new byte[encryptedPayloadSize];
        Arrays.fill(encryptedPayload, (byte) 0x7E);

        PrivateFrame originalFrame = PrivateFrame.chunk(104, VALID_IV, encryptedPayload);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        codec.encode(originalFrame, out);

        byte[] wireBytes = out.toByteArray();

        // Exact wire calculation:
        // 4 bytes: Frame Body Length
        // 1 byte:  Frame Type (0x11)
        // 4 bytes: Sequence Number
        // 12 bytes: GCM IV
        // 4 bytes: Payload Length
        // 65,552 bytes: Payload
        // Total Frame Body = 1 + 4 + 12 + 4 + 65,552 = 65,573 bytes
        // Total Wire Bytes = 4 + 65,573 = 65,577 bytes
        int expectedBodyLength = 21 + encryptedPayloadSize; // 65,573
        int expectedTotalWireLength = 4 + expectedBodyLength; // 65,577

        assertThat(wireBytes).hasSize(expectedTotalWireLength);

        // Verify big-endian 4-byte body length in the wire stream
        int encodedBodyLength = ((wireBytes[0] & 0xFF) << 24)
                | ((wireBytes[1] & 0xFF) << 16)
                | ((wireBytes[2] & 0xFF) << 8)
                | (wireBytes[3] & 0xFF);
        assertThat(encodedBodyLength).isEqualTo(expectedBodyLength);

        // Verify frame type byte
        assertThat(wireBytes[4]).isEqualTo(PrivateFrame.Type.DATA_CHUNK.getCode());

        // Decode and assert full state
        PrivateFrame decodedFrame = codec.decode(new ByteArrayInputStream(wireBytes));
        assertThat(decodedFrame).isNotNull();
        assertThat(decodedFrame.getType()).isEqualTo(PrivateFrame.Type.DATA_CHUNK);
        assertThat(decodedFrame.getSequenceNumber()).isEqualTo(104);
        assertThat(decodedFrame.getIv()).isEqualTo(VALID_IV);
        assertThat(decodedFrame.getEncryptedPayload()).isEqualTo(encryptedPayload);
        assertThat(decodedFrame.getEncryptedPayload()).hasSize(65_552);
    }

    @Test
    @DisplayName("encode and decode TRANSFER_ACK should support all statuses and empty message")
    void encodeDecode_transferAck_allStatusesAndMessages() throws IOException {
        for (PrivateFrame.AckStatus status : PrivateFrame.AckStatus.values()) {
            PrivateFrame frameWithMsg = PrivateFrame.ack(status, "Status explanation for " + status);
            ByteArrayOutputStream out1 = new ByteArrayOutputStream();
            codec.encode(frameWithMsg, out1);

            PrivateFrame decoded1 = codec.decode(new ByteArrayInputStream(out1.toByteArray()));
            assertThat(decoded1).isNotNull();
            assertThat(decoded1.getType()).isEqualTo(PrivateFrame.Type.TRANSFER_ACK);
            assertThat(decoded1.getStatus()).isEqualTo(status);
            assertThat(decoded1.getMessage()).isEqualTo("Status explanation for " + status);

            // Test empty message
            PrivateFrame frameEmptyMsg = PrivateFrame.ack(status, "");
            ByteArrayOutputStream out2 = new ByteArrayOutputStream();
            codec.encode(frameEmptyMsg, out2);

            // Body: 1 (type) + 1 (status) + 2 (msgLen 0) = 4 bytes -> wire = 8 bytes
            assertThat(out2.toByteArray()).hasSize(8);

            PrivateFrame decoded2 = codec.decode(new ByteArrayInputStream(out2.toByteArray()));
            assertThat(decoded2).isNotNull();
            assertThat(decoded2.getStatus()).isEqualTo(status);
            assertThat(decoded2.getMessage()).isEmpty();
        }
    }

    // ------------------------------------------------------------------------
    // 2. Stream Framing & Multi-Frame Sequences (Unique IVs per Chunk)
    // ------------------------------------------------------------------------

    @Test
    @DisplayName("decode should process multiple frames in order, ensuring distinct 12-byte IVs for consecutive chunks")
    void decode_multipleFramesInSingleStream_maintainsOrderAndBoundaries() throws IOException {
        byte[] iv0 = new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};
        byte[] iv1 = new byte[]{12, 11, 10, 9, 8, 7, 6, 5, 4, 3, 2, 1};

        PrivateFrame initFrame = PrivateFrame.init(PrivateFrame.TransferType.FILE, "u1", "data.bin", 1000L, VALID_SHA256, VALID_KEY);
        PrivateFrame chunk0 = PrivateFrame.chunk(0, iv0, "chunk-zero-payload".getBytes(StandardCharsets.UTF_8));
        PrivateFrame chunk1 = PrivateFrame.chunk(1, iv1, "chunk-one-payload".getBytes(StandardCharsets.UTF_8));
        PrivateFrame ackFrame = PrivateFrame.ack(PrivateFrame.AckStatus.SUCCESS, "Complete");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        codec.encode(initFrame, out);
        codec.encode(chunk0, out);
        codec.encode(chunk1, out);
        codec.encode(ackFrame, out);

        ByteArrayInputStream in = new ByteArrayInputStream(out.toByteArray());

        PrivateFrame read1 = codec.decode(in);
        PrivateFrame read2 = codec.decode(in);
        PrivateFrame read3 = codec.decode(in);
        PrivateFrame read4 = codec.decode(in);
        PrivateFrame readEof = codec.decode(in); // clean stream end

        assertThat(read1.getType()).isEqualTo(PrivateFrame.Type.TRANSFER_INIT);

        assertThat(read2.getType()).isEqualTo(PrivateFrame.Type.DATA_CHUNK);
        assertThat(read2.getSequenceNumber()).isEqualTo(0);
        assertThat(read2.getIv()).isEqualTo(iv0);

        assertThat(read3.getType()).isEqualTo(PrivateFrame.Type.DATA_CHUNK);
        assertThat(read3.getSequenceNumber()).isEqualTo(1);
        assertThat(read3.getIv()).isEqualTo(iv1);

        // Ensure consecutive chunks used distinct initialization vectors
        assertThat(read2.getIv()).isNotEqualTo(read3.getIv());

        assertThat(read4.getType()).isEqualTo(PrivateFrame.Type.TRANSFER_ACK);
        assertThat(readEof).isNull();
    }

    // ------------------------------------------------------------------------
    // 3. Clean vs. Truncated EOF Handling
    // ------------------------------------------------------------------------

    @Test
    @DisplayName("decode should return null when stream is cleanly at EOF before any bytes are read")
    void decode_cleanEofAtFrameStart_returnsNull() throws IOException {
        ByteArrayInputStream emptyStream = new ByteArrayInputStream(new byte[0]);
        PrivateFrame result = codec.decode(emptyStream);
        assertThat(result).isNull();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    @DisplayName("decode should throw EOFException if stream closes prematurely mid-length header")
    void decode_truncatedHeader_throwsEOFException(int headerBytes) {
        byte[] truncated = new byte[headerBytes];
        ByteArrayInputStream in = new ByteArrayInputStream(truncated);

        assertThatThrownBy(() -> codec.decode(in))
                .isInstanceOf(EOFException.class);
    }

    @Test
    @DisplayName("decode should throw EOFException if stream closes prematurely mid-body")
    void decode_truncatedBody_throwsEOFException() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(out);
        dos.writeInt(50); // Declares 50 bytes of body
        dos.writeByte(PrivateFrame.Type.TRANSFER_ACK.getCode());
        dos.writeByte(0x00); // SUCCESS
        dos.writeShort(10);  // Declares 10 bytes of message
        dos.write("1234".getBytes(StandardCharsets.UTF_8)); // Only 4 bytes supplied before EOF
        dos.flush();

        ByteArrayInputStream in = new ByteArrayInputStream(out.toByteArray());
        assertThatThrownBy(() -> codec.decode(in))
                .isInstanceOf(EOFException.class);
    }

    // ------------------------------------------------------------------------
    // 4. Strict UTF-8 Validation
    // ------------------------------------------------------------------------

    @Test
    @DisplayName("decode should throw IOException when senderId contains malformed UTF-8 byte sequences")
    void decode_malformedUtf8SenderId_throwsIOException() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(out);

        // Malformed UTF-8 sequence (invalid continuation byte)
        byte[] invalidUtf8 = new byte[]{(byte) 0xC0, (byte) 0xAF};

        int bodyLength = 1 + 1 + (2 + invalidUtf8.length) + 1 + 8 + (2 + 64) + (2 + VALID_KEY.length);
        dos.writeInt(bodyLength);
        dos.writeByte(PrivateFrame.Type.TRANSFER_INIT.getCode());
        dos.writeByte(0x01); // TEXT
        dos.writeShort(invalidUtf8.length);
        dos.write(invalidUtf8); // Malformed senderId
        dos.writeByte(0x00); // no fileName
        dos.writeLong(100L);
        dos.writeShort(64);
        dos.write(VALID_SHA256.getBytes(StandardCharsets.US_ASCII));
        dos.writeShort(VALID_KEY.length);
        dos.write(VALID_KEY);
        dos.flush();

        ByteArrayInputStream in = new ByteArrayInputStream(out.toByteArray());
        assertThatThrownBy(() -> codec.decode(in))
                .isInstanceOf(IOException.class);
    }

    @Test
    @DisplayName("decode should throw IOException when fileName contains malformed UTF-8 byte sequences")
    void decode_malformedUtf8FileName_throwsIOException() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(out);

        byte[] invalidUtf8 = new byte[]{(byte) 0xC0, (byte) 0xAF};

        int bodyLength = 1 + 1 + (2 + 4) + 1 + (2 + invalidUtf8.length) + 8 + (2 + 64) + (2 + VALID_KEY.length);
        dos.writeInt(bodyLength);
        dos.writeByte(PrivateFrame.Type.TRANSFER_INIT.getCode());
        dos.writeByte(0x02); // FILE
        dos.writeShort(4);
        dos.write("user".getBytes(StandardCharsets.UTF_8));
        dos.writeByte(0x01); // has fileName
        dos.writeShort(invalidUtf8.length);
        dos.write(invalidUtf8); // Malformed fileName
        dos.writeLong(100L);
        dos.writeShort(64);
        dos.write(VALID_SHA256.getBytes(StandardCharsets.US_ASCII));
        dos.writeShort(VALID_KEY.length);
        dos.write(VALID_KEY);
        dos.flush();

        ByteArrayInputStream in = new ByteArrayInputStream(out.toByteArray());
        assertThatThrownBy(() -> codec.decode(in))
                .isInstanceOf(IOException.class);
    }

    @Test
    @DisplayName("encode should reject malformed Unicode surrogate sequences without silent replacement")
    void encode_unmappableUnicodeCharacter_throwsException() {
        // String containing an isolated high surrogate with no low surrogate
        String invalidSurrogate = "invalid-\uD800-surrogate";

        PrivateFrame frame = PrivateFrame.init(
                PrivateFrame.TransferType.FILE,
                invalidSurrogate,
                "file.txt",
                100L,
                VALID_SHA256,
                VALID_KEY
        );

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThatThrownBy(() -> codec.encode(frame, out))
                .isInstanceOf(IOException.class);
    }

    // ------------------------------------------------------------------------
    // 5. UTF-8 Byte Length Boundaries (Encode & Decode)
    // ------------------------------------------------------------------------

    @Test
    @DisplayName("senderId up to 255 UTF-8 bytes should succeed; 256 bytes must be rejected on encode and decode")
    void senderId_boundaryValidation_255BytesAllowed_256BytesRejected() throws IOException {
        byte[] bytes255 = new byte[255];
        Arrays.fill(bytes255, (byte) 'a');
        String sender255 = new String(bytes255, StandardCharsets.UTF_8);

        byte[] bytes256 = new byte[256];
        Arrays.fill(bytes256, (byte) 'a');
        String sender256 = new String(bytes256, StandardCharsets.UTF_8);

        // 255 bytes must encode and decode cleanly
        PrivateFrame frame255 = PrivateFrame.init(PrivateFrame.TransferType.FILE, sender255, "file.txt", 100L, VALID_SHA256, VALID_KEY);
        ByteArrayOutputStream out255 = new ByteArrayOutputStream();
        codec.encode(frame255, out255);
        PrivateFrame decoded255 = codec.decode(new ByteArrayInputStream(out255.toByteArray()));
        assertThat(decoded255.getSenderId()).isEqualTo(sender255);

        // 256 bytes must be rejected on encode
        PrivateFrame frame256 = PrivateFrame.init(PrivateFrame.TransferType.FILE, sender256, "file.txt", 100L, VALID_SHA256, VALID_KEY);
        ByteArrayOutputStream out256 = new ByteArrayOutputStream();
        assertThatThrownBy(() -> codec.encode(frame256, out256))
                .isInstanceOf(IOException.class);

        // 256 bytes raw wire frame must be rejected on decode
        ByteArrayOutputStream rawOut = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(rawOut);
        int bodyLength = 1 + 1 + (2 + 256) + 1 + 8 + (2 + 64) + (2 + VALID_KEY.length);
        dos.writeInt(bodyLength);
        dos.writeByte(PrivateFrame.Type.TRANSFER_INIT.getCode());
        dos.writeByte(0x01); // TEXT
        dos.writeShort(256); // 256 bytes declared
        dos.write(bytes256);
        dos.writeByte(0x00); // no fileName
        dos.writeLong(100L);
        dos.writeShort(64);
        dos.write(VALID_SHA256.getBytes(StandardCharsets.US_ASCII));
        dos.writeShort(VALID_KEY.length);
        dos.write(VALID_KEY);
        dos.flush();

        ByteArrayInputStream rawIn = new ByteArrayInputStream(rawOut.toByteArray());
        assertThatThrownBy(() -> codec.decode(rawIn))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("senderId");
    }

    @Test
    @DisplayName("fileName up to 1024 UTF-8 bytes should succeed; 1025 bytes must be rejected on encode and decode")
    void fileName_boundaryValidation_1024BytesAllowed_1025BytesRejected() throws IOException {
        byte[] bytes1024 = new byte[1024];
        Arrays.fill(bytes1024, (byte) 'f');
        String name1024 = new String(bytes1024, StandardCharsets.UTF_8);

        byte[] bytes1025 = new byte[1025];
        Arrays.fill(bytes1025, (byte) 'f');
        String name1025 = new String(bytes1025, StandardCharsets.UTF_8);

        // 1024 bytes must succeed
        PrivateFrame frame1024 = PrivateFrame.init(PrivateFrame.TransferType.FILE, "alice", name1024, 100L, VALID_SHA256, VALID_KEY);
        ByteArrayOutputStream out1024 = new ByteArrayOutputStream();
        codec.encode(frame1024, out1024);
        PrivateFrame decoded1024 = codec.decode(new ByteArrayInputStream(out1024.toByteArray()));
        assertThat(decoded1024.getFileName()).isEqualTo(name1024);

        // 1025 bytes must be rejected on encode
        PrivateFrame frame1025 = PrivateFrame.init(PrivateFrame.TransferType.FILE, "alice", name1025, 100L, VALID_SHA256, VALID_KEY);
        ByteArrayOutputStream out1025 = new ByteArrayOutputStream();
        assertThatThrownBy(() -> codec.encode(frame1025, out1025))
                .isInstanceOf(IOException.class);

        // 1025 bytes raw wire frame must be rejected on decode
        ByteArrayOutputStream rawOut = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(rawOut);
        int bodyLength = 1 + 1 + (2 + 5) + 1 + (2 + 1025) + 8 + (2 + 64) + (2 + VALID_KEY.length);
        dos.writeInt(bodyLength);
        dos.writeByte(PrivateFrame.Type.TRANSFER_INIT.getCode());
        dos.writeByte(0x02); // FILE
        dos.writeShort(5);
        dos.write("alice".getBytes(StandardCharsets.UTF_8));
        dos.writeByte(0x01); // has fileName
        dos.writeShort(1025); // 1025 bytes declared
        dos.write(bytes1025);
        dos.writeLong(100L);
        dos.writeShort(64);
        dos.write(VALID_SHA256.getBytes(StandardCharsets.US_ASCII));
        dos.writeShort(VALID_KEY.length);
        dos.write(VALID_KEY);
        dos.flush();

        ByteArrayInputStream rawIn = new ByteArrayInputStream(rawOut.toByteArray());
        assertThatThrownBy(() -> codec.decode(rawIn))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("fileName");
    }

    @Test
    @DisplayName("ACK message up to 4096 UTF-8 bytes should succeed; 4097 bytes must be rejected on encode and decode")
    void ackMessage_boundaryValidation_4096BytesAllowed_4097BytesRejected() throws IOException {
        byte[] bytes4096 = new byte[4096];
        Arrays.fill(bytes4096, (byte) 'm');
        String msg4096 = new String(bytes4096, StandardCharsets.UTF_8);

        byte[] bytes4097 = new byte[4097];
        Arrays.fill(bytes4097, (byte) 'm');
        String msg4097 = new String(bytes4097, StandardCharsets.UTF_8);

        // 4096 bytes must succeed
        PrivateFrame ack4096 = PrivateFrame.ack(PrivateFrame.AckStatus.SUCCESS, msg4096);
        ByteArrayOutputStream out4096 = new ByteArrayOutputStream();
        codec.encode(ack4096, out4096);
        PrivateFrame decoded4096 = codec.decode(new ByteArrayInputStream(out4096.toByteArray()));
        assertThat(decoded4096.getMessage()).isEqualTo(msg4096);

        // 4097 bytes must be rejected on encode
        PrivateFrame ack4097 = PrivateFrame.ack(PrivateFrame.AckStatus.SUCCESS, msg4097);
        ByteArrayOutputStream out4097 = new ByteArrayOutputStream();
        assertThatThrownBy(() -> codec.encode(ack4097, out4097))
                .isInstanceOf(IOException.class);

        // 4097 bytes raw wire frame must be rejected on decode
        ByteArrayOutputStream rawOut = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(rawOut);
        int bodyLength = 1 + 1 + 2 + 4097;
        dos.writeInt(bodyLength);
        dos.writeByte(PrivateFrame.Type.TRANSFER_ACK.getCode());
        dos.writeByte(0x00); // SUCCESS
        dos.writeShort(4097);
        dos.write(bytes4097);
        dos.flush();

        ByteArrayInputStream rawIn = new ByteArrayInputStream(rawOut.toByteArray());
        assertThatThrownBy(() -> codec.decode(rawIn))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("message");
    }

    // ------------------------------------------------------------------------
    // 6. Strict SHA-256 Hex Validation (Encode & Decode)
    // ------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {
            "b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9", // lowercase 64 hex
            "B94D27B9934D3E08A52E52D7DA7DABFAC484EFE37A5380EE9088F7ACE2EFCDE9", // uppercase 64 hex
            "0000000000000000000000000000000000000000000000000000000000000000"
    })
    @DisplayName("encode and decode should accept valid 64-character hexadecimal SHA-256 digests")
    void sha256_validHex_shouldSucceed(String validDigest) throws IOException {
        PrivateFrame frame = PrivateFrame.init(PrivateFrame.TransferType.FILE, "user", "file.bin", 100L, validDigest, VALID_KEY);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        codec.encode(frame, out);

        PrivateFrame decoded = codec.decode(new ByteArrayInputStream(out.toByteArray()));
        assertThat(decoded.getSha256Hex()).isEqualTo(validDigest);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "short-sha",                                                             // 9 chars
            "b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde",      // 63 chars
            "b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde99",    // 65 chars
            "b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcdz9"     // contains non-hex 'z'
    })
    @DisplayName("encode and decode should reject invalid or malformed SHA-256 strings")
    void sha256_invalidHex_shouldThrowException(String invalidDigest) throws IOException {
        PrivateFrame frame = PrivateFrame.init(PrivateFrame.TransferType.FILE, "user", "file.bin", 100L, invalidDigest, VALID_KEY);
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        // Encode rejection
        assertThatThrownBy(() -> codec.encode(frame, out))
                .isInstanceOf(IOException.class);

        // Decode rejection with raw wire frame
        byte[] invalidDigestBytes = invalidDigest.getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream rawOut = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(rawOut);
        int bodyLength = 1 + 1 + (2 + 4) + 1 + 8 + (2 + invalidDigestBytes.length) + (2 + VALID_KEY.length);
        dos.writeInt(bodyLength);
        dos.writeByte(PrivateFrame.Type.TRANSFER_INIT.getCode());
        dos.writeByte(0x01); // TEXT
        dos.writeShort(4);
        dos.write("user".getBytes(StandardCharsets.UTF_8));
        dos.writeByte(0x00); // no fileName
        dos.writeLong(100L);
        dos.writeShort(invalidDigestBytes.length);
        dos.write(invalidDigestBytes);
        dos.writeShort(VALID_KEY.length);
        dos.write(VALID_KEY);
        dos.flush();

        ByteArrayInputStream rawIn = new ByteArrayInputStream(rawOut.toByteArray());
        assertThatThrownBy(() -> codec.decode(rawIn))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("SHA-256");
    }

    // ------------------------------------------------------------------------
    // 7. Configured 25 MB FILE Limit vs. TEXT Independence
    // ------------------------------------------------------------------------

    @Test
    @DisplayName("encode and decode should reject FILE transfers exceeding configured 25 MB limit")
    void fileTransfer_exceeding25Mb_throwsException() throws IOException {
        long oversizedFile = maxFileSizeBytes + 1; // 26,214,401 bytes

        PrivateFrame frame = PrivateFrame.init(PrivateFrame.TransferType.FILE, "user", "large.zip", oversizedFile, VALID_SHA256, VALID_KEY);
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        // Encode rejection
        assertThatThrownBy(() -> codec.encode(frame, out))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("25 MB");

        // Decode rejection (artificially crafted wire frame)
        ByteArrayOutputStream craftOut = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(craftOut);
        int bodyLength = 1 + 1 + (2 + 4) + 1 + (2 + 9) + 8 + (2 + 64) + (2 + VALID_KEY.length);
        dos.writeInt(bodyLength);
        dos.writeByte(PrivateFrame.Type.TRANSFER_INIT.getCode());
        dos.writeByte(0x02); // FILE
        dos.writeShort(4);
        dos.write("user".getBytes(StandardCharsets.UTF_8));
        dos.writeByte(0x01); // has fileName
        dos.writeShort(9);
        dos.write("large.zip".getBytes(StandardCharsets.UTF_8));
        dos.writeLong(oversizedFile);
        dos.writeShort(64);
        dos.write(VALID_SHA256.getBytes(StandardCharsets.US_ASCII));
        dos.writeShort(VALID_KEY.length);
        dos.write(VALID_KEY);
        dos.flush();

        ByteArrayInputStream in = new ByteArrayInputStream(craftOut.toByteArray());
        assertThatThrownBy(() -> codec.decode(in))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("25 MB");
    }

    @Test
    @DisplayName("TEXT transfers should not inherit the 25 MB FILE size limit")
    void textTransfer_exceeding25Mb_shouldEncodeAndDecodeSuccessfully() throws IOException {
        long largeTextPayloadSize = maxFileSizeBytes + 5_000_000L; // ~31 MB text payload

        PrivateFrame textFrame = PrivateFrame.init(PrivateFrame.TransferType.TEXT, "user", null, largeTextPayloadSize, VALID_SHA256, VALID_KEY);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        codec.encode(textFrame, out);

        PrivateFrame decoded = codec.decode(new ByteArrayInputStream(out.toByteArray()));
        assertThat(decoded.getFileSizeBytes()).isEqualTo(largeTextPayloadSize);
    }

    // ------------------------------------------------------------------------
    // 8. Defensive Length Checking & OOM Prevention
    // ------------------------------------------------------------------------

    @Test
    @DisplayName("decode should reject zero frame body length")
    void decode_zeroFrameBodyLength_throwsIOException() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(out);
        dos.writeInt(0); // Body length is zero
        dos.flush();

        ByteArrayInputStream in = new ByteArrayInputStream(out.toByteArray());
        assertThatThrownBy(() -> codec.decode(in))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Frame body length");
    }

    @Test
    @DisplayName("decode should reject negative frame body length")
    void decode_negativeFrameBodyLength_throwsIOException() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(out);
        dos.writeInt(-1); // Negative body length
        dos.flush();

        ByteArrayInputStream in = new ByteArrayInputStream(out.toByteArray());
        assertThatThrownBy(() -> codec.decode(in))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Frame body length");
    }

    @Test
    @DisplayName("decode should reject frame when a sub-field length claims more bytes than remaining frame body")
    void decode_subFieldLengthExceedsFrameBody_throwsIOExceptionBeforeAllocating() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(out);

        // Frame body claims only 25 bytes
        dos.writeInt(25);
        dos.writeByte(PrivateFrame.Type.TRANSFER_INIT.getCode());
        dos.writeByte(0x01); // TEXT
        // senderId claims 60,000 bytes (far exceeding 25-byte frame body)
        dos.writeShort(60_000);
        dos.flush();

        ByteArrayInputStream in = new ByteArrayInputStream(out.toByteArray());
        assertThatThrownBy(() -> codec.decode(in))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("boundary");
    }

    @Test
    @DisplayName("decode should reject frames exceeding the proposed defensive frame body limit (128 KB, unconfirmed)")
    void decode_frameBodyExceedingProposedLimit_throwsIOException() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(out);

        // 128 KB = 131,072 bytes. Body length 131,073 bytes exceeds proposed limit.
        dos.writeInt(PrivateFrameCodec.PROPOSED_MAX_FRAME_SIZE + 1);
        dos.writeByte(PrivateFrame.Type.DATA_CHUNK.getCode());
        dos.flush();

        ByteArrayInputStream in = new ByteArrayInputStream(out.toByteArray());
        assertThatThrownBy(() -> codec.decode(in))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("128 KB");
    }

    @Test
    @DisplayName("decode should reject unknown frame type codes with IOException")
    void decode_unknownFrameType_throwsIOException() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(out);

        dos.writeInt(10);
        dos.writeByte(0x99); // Unknown type code
        dos.write(new byte[9]);
        dos.flush();

        ByteArrayInputStream in = new ByteArrayInputStream(out.toByteArray());
        assertThatThrownBy(() -> codec.decode(in))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Unknown frame code");
    }

    @Test
    @DisplayName("decode should reject invalid TransferType or AckStatus enum codes")
    void decode_invalidTransferTypeOrAckStatusCode_throwsIOException() throws IOException {
        // Invalid TransferType 0x07
        ByteArrayOutputStream outInit = new ByteArrayOutputStream();
        DataOutputStream dosInit = new DataOutputStream(outInit);
        dosInit.writeInt(10);
        dosInit.writeByte(PrivateFrame.Type.TRANSFER_INIT.getCode());
        dosInit.writeByte(0x07); // invalid TransferType
        dosInit.write(new byte[8]);
        dosInit.flush();

        ByteArrayInputStream inInit = new ByteArrayInputStream(outInit.toByteArray());
        assertThatThrownBy(() -> codec.decode(inInit))
                .isInstanceOf(IOException.class);

        // Invalid AckStatus 0xEE
        ByteArrayOutputStream outAck = new ByteArrayOutputStream();
        DataOutputStream dosAck = new DataOutputStream(outAck);
        dosAck.writeInt(4);
        dosAck.writeByte(PrivateFrame.Type.TRANSFER_ACK.getCode());
        dosAck.writeByte(0xEE); // invalid AckStatus
        dosAck.writeShort(0);   // empty message
        dosAck.flush();

        ByteArrayInputStream inAck = new ByteArrayInputStream(outAck.toByteArray());
        assertThatThrownBy(() -> codec.decode(inAck))
                .isInstanceOf(IOException.class);
    }

    // ------------------------------------------------------------------------
    // 9. Additional Raw-Wire Decoder Validation Tests
    // ------------------------------------------------------------------------

    @Test
    @DisplayName("decode should reject TRANSFER_INIT when senderId length is zero")
    void decode_transferInit_zeroSenderIdLength_throwsIOException() throws IOException {
        ByteArrayOutputStream rawOut = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(rawOut);

        // Body: 1 (type) + 1 (transferType) + 2 (senderIdLen 0) + 1 (no file) + 8 (size) + (2 + 64) + (2 + 32)
        int bodyLength = 1 + 1 + 2 + 1 + 8 + (2 + 64) + (2 + VALID_KEY.length);
        dos.writeInt(bodyLength);
        dos.writeByte(PrivateFrame.Type.TRANSFER_INIT.getCode());
        dos.writeByte(0x01); // TEXT
        dos.writeShort(0);   // Invalid: senderId length = 0!
        dos.writeByte(0x00); // no fileName
        dos.writeLong(100L);
        dos.writeShort(64);
        dos.write(VALID_SHA256.getBytes(StandardCharsets.US_ASCII));
        dos.writeShort(VALID_KEY.length);
        dos.write(VALID_KEY);
        dos.flush();

        ByteArrayInputStream rawIn = new ByteArrayInputStream(rawOut.toByteArray());
        assertThatThrownBy(() -> codec.decode(rawIn))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("senderId");
    }

    @Test
    @DisplayName("decode should reject TRANSFER_INIT when transferType is FILE but hasFileName is 0")
    void decode_fileTransferInit_missingFileNameFlag_throwsIOException() throws IOException {
        ByteArrayOutputStream rawOut = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(rawOut);

        // Body: 1 (type) + 1 (transferType FILE) + (2 + 4) (senderId) + 1 (hasFileName 0) + 8 (size) + (2 + 64) + (2 + 32)
        int bodyLength = 1 + 1 + (2 + 4) + 1 + 8 + (2 + 64) + (2 + VALID_KEY.length);
        dos.writeInt(bodyLength);
        dos.writeByte(PrivateFrame.Type.TRANSFER_INIT.getCode());
        dos.writeByte(0x02); // FILE
        dos.writeShort(4);
        dos.write("user".getBytes(StandardCharsets.UTF_8));
        dos.writeByte(0x00); // Invalid: hasFileName = 0 for FILE transfer!
        dos.writeLong(100L);
        dos.writeShort(64);
        dos.write(VALID_SHA256.getBytes(StandardCharsets.US_ASCII));
        dos.writeShort(VALID_KEY.length);
        dos.write(VALID_KEY);
        dos.flush();

        ByteArrayInputStream rawIn = new ByteArrayInputStream(rawOut.toByteArray());
        assertThatThrownBy(() -> codec.decode(rawIn))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("fileName");
    }

    @Test
    @DisplayName("decode should reject TRANSFER_INIT with an invalid hasFileName flag (e.g. 0x02)")
    void decode_transferInit_invalidHasFileNameFlag_throwsIOException() throws IOException {
        ByteArrayOutputStream rawOut = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(rawOut);

        int bodyLength = 1 + 1 + (2 + 4) + 1 + 8 + (2 + 64) + (2 + VALID_KEY.length);
        dos.writeInt(bodyLength);
        dos.writeByte(PrivateFrame.Type.TRANSFER_INIT.getCode());
        dos.writeByte(0x01); // TEXT
        dos.writeShort(4);
        dos.write("user".getBytes(StandardCharsets.UTF_8));
        dos.writeByte(0x02); // Invalid: hasFileName must be 0x00 or 0x01!
        dos.writeLong(100L);
        dos.writeShort(64);
        dos.write(VALID_SHA256.getBytes(StandardCharsets.US_ASCII));
        dos.writeShort(VALID_KEY.length);
        dos.write(VALID_KEY);
        dos.flush();

        ByteArrayInputStream rawIn = new ByteArrayInputStream(rawOut.toByteArray());
        assertThatThrownBy(() -> codec.decode(rawIn))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("hasFileName");
    }

    @Test
    @DisplayName("decode should reject TRANSFER_INIT when encryptedSessionKey length is zero")
    void decode_transferInit_zeroSessionKeyLength_throwsIOException() throws IOException {
        ByteArrayOutputStream rawOut = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(rawOut);

        int bodyLength = 1 + 1 + (2 + 4) + 1 + 8 + (2 + 64) + 2; // key length 0
        dos.writeInt(bodyLength);
        dos.writeByte(PrivateFrame.Type.TRANSFER_INIT.getCode());
        dos.writeByte(0x01); // TEXT
        dos.writeShort(4);
        dos.write("user".getBytes(StandardCharsets.UTF_8));
        dos.writeByte(0x00); // no fileName
        dos.writeLong(100L);
        dos.writeShort(64);
        dos.write(VALID_SHA256.getBytes(StandardCharsets.US_ASCII));
        dos.writeShort(0);   // Invalid: encryptedSessionKey length = 0!
        dos.flush();

        ByteArrayInputStream rawIn = new ByteArrayInputStream(rawOut.toByteArray());
        assertThatThrownBy(() -> codec.decode(rawIn))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("session key");
    }

    @Test
    @DisplayName("decode should reject DATA_CHUNK when payload length is zero")
    void decode_dataChunk_zeroPayloadLength_throwsIOException() throws IOException {
        ByteArrayOutputStream rawOut = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(rawOut);

        int bodyLength = 1 + 4 + 12 + 4; // 21 bytes (no payload)
        dos.writeInt(bodyLength);
        dos.writeByte(PrivateFrame.Type.DATA_CHUNK.getCode());
        dos.writeInt(0); // seqNum
        dos.write(VALID_IV);
        dos.writeInt(0); // Invalid: payload length = 0!
        dos.flush();

        ByteArrayInputStream rawIn = new ByteArrayInputStream(rawOut.toByteArray());
        assertThatThrownBy(() -> codec.decode(rawIn))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("payload");
    }

    @Test
    @DisplayName("decode should reject DATA_CHUNK with a negative sequence number")
    void decode_dataChunk_negativeSequenceNumber_throwsIOException() throws IOException {
        ByteArrayOutputStream rawOut = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(rawOut);

        int bodyLength = 1 + 4 + 12 + 4 + 10;
        dos.writeInt(bodyLength);
        dos.writeByte(PrivateFrame.Type.DATA_CHUNK.getCode());
        dos.writeInt(-1); // Invalid: negative sequence number!
        dos.write(VALID_IV);
        dos.writeInt(10);
        dos.write(new byte[10]);
        dos.flush();

        ByteArrayInputStream rawIn = new ByteArrayInputStream(rawOut.toByteArray());
        assertThatThrownBy(() -> codec.decode(rawIn))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("sequence");
    }

    @Test
    @DisplayName("decode should reject frame containing extra unparsed trailing bytes after expected fields")
    void decode_frameWithTrailingUnparsedBytes_throwsIOException() throws IOException {
        ByteArrayOutputStream rawOut = new ByteArrayOutputStream();
        DataOutputStream dos = new DataOutputStream(rawOut);

        byte[] msgBytes = "ok".getBytes(StandardCharsets.UTF_8);
        int expectedBodyLength = 1 + 1 + 2 + msgBytes.length; // 6 bytes
        int declaredBodyLength = expectedBodyLength + 10;      // 16 bytes (10 extra bytes trailing)

        dos.writeInt(declaredBodyLength);
        dos.writeByte(PrivateFrame.Type.TRANSFER_ACK.getCode());
        dos.writeByte(0x00); // SUCCESS
        dos.writeShort(msgBytes.length);
        dos.write(msgBytes);
        dos.write(new byte[10]); // 10 trailing unparsed bytes!
        dos.flush();

        ByteArrayInputStream rawIn = new ByteArrayInputStream(rawOut.toByteArray());
        assertThatThrownBy(() -> codec.decode(rawIn))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("trailing");
    }
}
