package com.sharewithus.crypto;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.crypto.AEADBadTagException;
import javax.crypto.SecretKey;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * TDD Unit Tests for {@link CryptoHelper}.
 *
 * Verifies cryptographic operations required for Member 4:
 * 1. AES-256 key generation
 * 2. 12-byte random IV generation
 * 3. AES/GCM/NoPadding encryption with a 128-bit authentication tag
 * 4. AES-GCM decryption
 * 5. Tampered ciphertext, modified IV, and wrong key rejection (AEADBadTagException)
 * 6. SHA-256 digest calculation and verification
 */
class CryptoHelperTest {

    private CryptoHelper cryptoHelper;

    @BeforeEach
    void setUp() {
        cryptoHelper = new CryptoHelper();
    }

    // ------------------------------------------------------------------------
    // 1. AES-256 Key Generation
    // ------------------------------------------------------------------------

    @Test
    @DisplayName("generateAesKey should produce a valid 256-bit (32-byte) AES SecretKey")
    void generateAesKey_shouldProduceValid256BitKey() {
        SecretKey key = cryptoHelper.generateAesKey();

        assertThat(key).isNotNull();
        assertThat(key.getAlgorithm()).isEqualTo("AES");
        assertThat(key.getEncoded()).hasSize(CryptoHelper.AES_KEY_SIZE_BYTES); // 32 bytes = 256 bits
    }

    @Test
    @DisplayName("generateAesKey should produce unique cryptographic keys on subsequent calls")
    void generateAesKey_shouldProduceUniqueKeys() {
        SecretKey key1 = cryptoHelper.generateAesKey();
        SecretKey key2 = cryptoHelper.generateAesKey();

        assertThat(key1.getEncoded()).isNotEqualTo(key2.getEncoded());
    }

    // ------------------------------------------------------------------------
    // 2. 12-Byte Random IV Generation
    // ------------------------------------------------------------------------

    @Test
    @DisplayName("generateIv should produce a secure random 12-byte initialization vector")
    void generateIv_shouldProduce12ByteVector() {
        byte[] iv = cryptoHelper.generateIv();

        assertThat(iv).isNotNull();
        assertThat(iv).hasSize(CryptoHelper.GCM_IV_LENGTH_BYTES); // 12 bytes standard for GCM
    }

    @Test
    @DisplayName("generateIv should produce unique IVs across consecutive calls to prevent IV reuse")
    void generateIv_shouldProduceUniqueIvs() {
        byte[] iv1 = cryptoHelper.generateIv();
        byte[] iv2 = cryptoHelper.generateIv();

        assertThat(iv1).isNotEqualTo(iv2);
    }

    // ------------------------------------------------------------------------
    // 3 & 4. AES/GCM/NoPadding Encryption & Decryption
    // ------------------------------------------------------------------------

    @Test
    @DisplayName("encryptAesGcm and decryptAesGcm should successfully roundtrip plaintext")
    void encryptAndDecryptAesGcm_shouldRoundtripPlaintext() throws GeneralSecurityException {
        SecretKey key = cryptoHelper.generateAesKey();
        byte[] iv = cryptoHelper.generateIv();
        byte[] plaintext = "Confidential Peer-to-Peer Message on TCP 5001".getBytes(StandardCharsets.UTF_8);

        byte[] ciphertext = cryptoHelper.encryptAesGcm(plaintext, key, iv);

        assertThat(ciphertext).isNotNull();
        assertThat(ciphertext).isNotEqualTo(plaintext);
        // Ciphertext length must equal plaintext length + 16 bytes (128-bit GCM authentication tag)
        assertThat(ciphertext).hasSize(plaintext.length + CryptoHelper.GCM_TAG_LENGTH_BYTES);

        byte[] decrypted = cryptoHelper.decryptAesGcm(ciphertext, key, iv);
        assertThat(decrypted).isEqualTo(plaintext);
        assertThat(new String(decrypted, StandardCharsets.UTF_8)).isEqualTo("Confidential Peer-to-Peer Message on TCP 5001");
    }

    @Test
    @DisplayName("encryptAesGcm should handle empty byte arrays correctly")
    void encryptAndDecryptAesGcm_shouldHandleEmptyPayload() throws GeneralSecurityException {
        SecretKey key = cryptoHelper.generateAesKey();
        byte[] iv = cryptoHelper.generateIv();
        byte[] emptyPlaintext = new byte[0];

        byte[] ciphertext = cryptoHelper.encryptAesGcm(emptyPlaintext, key, iv);

        // Ciphertext should contain only the 16-byte authentication tag
        assertThat(ciphertext).hasSize(CryptoHelper.GCM_TAG_LENGTH_BYTES);

        byte[] decrypted = cryptoHelper.decryptAesGcm(ciphertext, key, iv);
        assertThat(decrypted).isEmpty();
    }

    @Test
    @DisplayName("encryptAesGcm should handle large payloads (e.g., 1 MB chunk)")
    void encryptAndDecryptAesGcm_shouldHandleLargePayload() throws GeneralSecurityException {
        SecretKey key = cryptoHelper.generateAesKey();
        byte[] iv = cryptoHelper.generateIv();
        byte[] largePayload = new byte[1024 * 1024]; // 1 MB
        Arrays.fill(largePayload, (byte) 0x5A);

        byte[] ciphertext = cryptoHelper.encryptAesGcm(largePayload, key, iv);
        assertThat(ciphertext).hasSize(largePayload.length + CryptoHelper.GCM_TAG_LENGTH_BYTES);

        byte[] decrypted = cryptoHelper.decryptAesGcm(ciphertext, key, iv);
        assertThat(decrypted).isEqualTo(largePayload);
    }

    // ------------------------------------------------------------------------
    // 5. Tampered Ciphertext & Modified IV Rejection
    // ------------------------------------------------------------------------

    @Test
    @DisplayName("decryptAesGcm should throw AEADBadTagException when a byte in ciphertext is modified")
    void decryptAesGcm_withTamperedCiphertext_shouldThrowException() {
        SecretKey key = cryptoHelper.generateAesKey();
        byte[] iv = cryptoHelper.generateIv();
        byte[] plaintext = "Tamper detection test payload".getBytes(StandardCharsets.UTF_8);

        byte[] ciphertext = cryptoHelper.encryptAesGcm(plaintext, key, iv);

        // Tamper with the first byte of the ciphertext
        ciphertext[0] ^= 0x01;

        assertThatThrownBy(() -> cryptoHelper.decryptAesGcm(ciphertext, key, iv))
                .isInstanceOf(GeneralSecurityException.class)
                .hasCauseInstanceOf(AEADBadTagException.class);
    }

    @Test
    @DisplayName("decryptAesGcm should throw AEADBadTagException when a byte in the GCM tag is modified")
    void decryptAesGcm_withTamperedTag_shouldThrowException() {
        SecretKey key = cryptoHelper.generateAesKey();
        byte[] iv = cryptoHelper.generateIv();
        byte[] plaintext = "Tag tampering test payload".getBytes(StandardCharsets.UTF_8);

        byte[] ciphertext = cryptoHelper.encryptAesGcm(plaintext, key, iv);

        // Tamper with the last byte (part of the 128-bit authentication tag)
        ciphertext[ciphertext.length - 1] ^= 0xFF;

        assertThatThrownBy(() -> cryptoHelper.decryptAesGcm(ciphertext, key, iv))
                .isInstanceOf(GeneralSecurityException.class)
                .hasCauseInstanceOf(AEADBadTagException.class);
    }

    @Test
    @DisplayName("decryptAesGcm should fail authentication when IV does not match the encryption IV")
    void decryptAesGcm_withModifiedIv_shouldThrowException() {
        SecretKey key = cryptoHelper.generateAesKey();
        byte[] encryptionIv = cryptoHelper.generateIv();
        byte[] modifiedIv = cryptoHelper.generateIv();
        byte[] plaintext = "IV verification test".getBytes(StandardCharsets.UTF_8);

        byte[] ciphertext = cryptoHelper.encryptAesGcm(plaintext, key, encryptionIv);

        assertThatThrownBy(() -> cryptoHelper.decryptAesGcm(ciphertext, key, modifiedIv))
                .isInstanceOf(GeneralSecurityException.class);
    }

    @Test
    @DisplayName("decryptAesGcm should fail authentication when decrypted with a different key")
    void decryptAesGcm_withWrongKey_shouldThrowException() {
        SecretKey correctKey = cryptoHelper.generateAesKey();
        SecretKey wrongKey = cryptoHelper.generateAesKey();
        byte[] iv = cryptoHelper.generateIv();
        byte[] plaintext = "Wrong key authentication test".getBytes(StandardCharsets.UTF_8);

        byte[] ciphertext = cryptoHelper.encryptAesGcm(plaintext, correctKey, iv);

        assertThatThrownBy(() -> cryptoHelper.decryptAesGcm(ciphertext, wrongKey, iv))
                .isInstanceOf(GeneralSecurityException.class);
    }

    // ------------------------------------------------------------------------
    // 6. SHA-256 Digest Calculation & Verification
    // ------------------------------------------------------------------------

    @Test
    @DisplayName("computeSha256(byte[]) should return standard lowercase 64-character hex digest")
    void computeSha256_withByteArray_shouldReturnCorrectHex() {
        // Known NIST vector: "hello world" -> b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9
        byte[] input = "hello world".getBytes(StandardCharsets.UTF_8);
        String expectedHash = "b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9";

        String actualHash = cryptoHelper.computeSha256(input);

        assertThat(actualHash).isEqualTo(expectedHash);
        assertThat(actualHash).hasSize(64);
    }

    @Test
    @DisplayName("computeSha256 should return correct digest for empty data")
    void computeSha256_withEmptyData_shouldReturnStandardEmptyHash() {
        // Known vector for empty input: e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855
        byte[] empty = new byte[0];
        String expectedHash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

        String actualHash = cryptoHelper.computeSha256(empty);

        assertThat(actualHash).isEqualTo(expectedHash);
    }

    @Test
    @DisplayName("computeSha256(InputStream) should return identical hash as byte array computation")
    void computeSha256_withInputStream_shouldMatchByteArrayHash() throws Exception {
        byte[] data = "Streaming SHA-256 integrity check for 25 MB file transfer".getBytes(StandardCharsets.UTF_8);

        String fromBytes = cryptoHelper.computeSha256(data);
        String fromStream = cryptoHelper.computeSha256(new ByteArrayInputStream(data));

        assertThat(fromStream).isEqualTo(fromBytes);
    }

    @Test
    @DisplayName("verifySha256 should return true for matching digest and false for tampered data")
    void verifySha256_shouldValidateIntegrityAccurately() {
        byte[] original = "Original payload content".getBytes(StandardCharsets.UTF_8);
        byte[] tampered = "Tampered payload content".getBytes(StandardCharsets.UTF_8);

        String expectedHash = cryptoHelper.computeSha256(original);

        assertThat(cryptoHelper.verifySha256(original, expectedHash)).isTrue();
        // Case-insensitive comparison check
        assertThat(cryptoHelper.verifySha256(original, expectedHash.toUpperCase())).isTrue();
        // Tampered payload check
        assertThat(cryptoHelper.verifySha256(tampered, expectedHash)).isFalse();
        // Malformed hash check
        assertThat(cryptoHelper.verifySha256(original, "invalid_hash")).isFalse();
    }
}
