package com.sharewithus.crypto;

import org.springframework.stereotype.Component;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Cryptographic helper component for Member 4 (Direct P2P Private Encrypted Transfer).
 *
 * Provides:
 * 1. AES-256 key generation via {@link KeyGenerator}
 * 2. Secure random 12-byte initialization vectors (IV) via {@link SecureRandom}
 * 3. AES/GCM/NoPadding encryption with a 128-bit authentication tag
 * 4. AES-GCM decryption with tamper and tag validation
 * 5. SHA-256 digest calculation and integrity verification
 */
@Component
public class CryptoHelper {

    public static final int AES_KEY_SIZE_BITS = 256;
    public static final int AES_KEY_SIZE_BYTES = AES_KEY_SIZE_BITS / 8; // 32 bytes

    public static final int GCM_IV_LENGTH_BYTES = 12; // 96-bit recommended IV for GCM
    public static final int GCM_TAG_LENGTH_BITS = 128; // 128-bit authentication tag
    public static final int GCM_TAG_LENGTH_BYTES = GCM_TAG_LENGTH_BITS / 8; // 16 bytes

    private static final String AES_ALGORITHM = "AES";
    private static final String CIPHER_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String DIGEST_ALGORITHM = "SHA-256";

    private final SecureRandom secureRandom;

    public CryptoHelper() {
        this.secureRandom = new SecureRandom();
    }

    /**
     * Generates a cryptographically strong 256-bit AES secret key.
     *
     * @return a new AES-256 {@link SecretKey}
     */
    public SecretKey generateAesKey() {
        try {
            KeyGenerator keyGenerator = KeyGenerator.getInstance(AES_ALGORITHM);
            keyGenerator.init(AES_KEY_SIZE_BITS, secureRandom);
            return keyGenerator.generateKey();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("AES algorithm not supported by JVM security provider", e);
        }
    }

    /**
     * Generates a cryptographically secure random 12-byte initialization vector (IV).
     * Standard GCM recommendation is 96 bits (12 bytes) to avoid GHASH overhead.
     *
     * @return 12-byte random IV
     */
    public byte[] generateIv() {
        byte[] iv = new byte[GCM_IV_LENGTH_BYTES];
        secureRandom.nextBytes(iv);
        return iv;
    }

    /**
     * Encrypts plaintext bytes using AES/GCM/NoPadding with a 128-bit authentication tag.
     * The resulting ciphertext contains the encrypted payload followed by the 16-byte tag.
     *
     * @param plaintext bytes to encrypt (must not be null)
     * @param key       AES-256 SecretKey (must not be null)
     * @param iv        12-byte initialization vector (must not be null)
     * @return encrypted ciphertext with 16-byte authentication tag appended
     */
    public byte[] encryptAesGcm(byte[] plaintext, SecretKey key, byte[] iv) {
        Objects.requireNonNull(plaintext, "Plaintext must not be null");
        Objects.requireNonNull(key, "SecretKey must not be null");
        Objects.requireNonNull(iv, "IV must not be null");

        if (iv.length != GCM_IV_LENGTH_BYTES) {
            throw new IllegalArgumentException("Invalid IV length: expected " + GCM_IV_LENGTH_BYTES + " bytes, got " + iv.length);
        }

        try {
            Cipher cipher = Cipher.getInstance(CIPHER_TRANSFORMATION);
            GCMParameterSpec parameterSpec = new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv);
            cipher.init(Cipher.ENCRYPT_MODE, key, parameterSpec);
            return cipher.doFinal(plaintext);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM encryption failed", e);
        }
    }

    /**
     * Decrypts ciphertext and verifies the 128-bit GCM authentication tag.
     *
     * @param ciphertextWithTag ciphertext containing payload and 16-byte authentication tag
     * @param key               AES-256 SecretKey used for encryption
     * @param iv                12-byte initialization vector used for encryption
     * @return decrypted plaintext bytes
     * @throws GeneralSecurityException if decryption or authentication tag verification fails
     */
    public byte[] decryptAesGcm(byte[] ciphertextWithTag, SecretKey key, byte[] iv) throws GeneralSecurityException {
        Objects.requireNonNull(ciphertextWithTag, "Ciphertext must not be null");
        Objects.requireNonNull(key, "SecretKey must not be null");
        Objects.requireNonNull(iv, "IV must not be null");

        if (iv.length != GCM_IV_LENGTH_BYTES) {
            throw new GeneralSecurityException("Invalid IV length: expected " + GCM_IV_LENGTH_BYTES + " bytes, got " + iv.length);
        }

        try {
            Cipher cipher = Cipher.getInstance(CIPHER_TRANSFORMATION);
            GCMParameterSpec parameterSpec = new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv);
            cipher.init(Cipher.DECRYPT_MODE, key, parameterSpec);
            return cipher.doFinal(ciphertextWithTag);
        } catch (AEADBadTagException e) {
            // Propagate as GeneralSecurityException with AEADBadTagException as root cause
            throw new GeneralSecurityException("AES-GCM authentication failed: invalid tag, tampered ciphertext, or wrong key", e);
        }
    }

    /**
     * Computes the SHA-256 digest of an in-memory byte array.
     *
     * @param data payload bytes (must not be null)
     * @return lowercase 64-character hexadecimal digest string
     */
    public String computeSha256(byte[] data) {
        Objects.requireNonNull(data, "Data array must not be null");
        try {
            MessageDigest messageDigest = MessageDigest.getInstance(DIGEST_ALGORITHM);
            byte[] digestBytes = messageDigest.digest(data);
            return HexFormat.of().formatHex(digestBytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not supported by JVM", e);
        }
    }

    /**
     * Computes the SHA-256 digest of an InputStream using streaming chunk reads.
     * Avoids loading large files (up to 25 MB) into JVM heap memory at once.
     *
     * @param inputStream stream to read from (must not be null)
     * @return lowercase 64-character hexadecimal digest string
     * @throws IOException if an I/O error occurs while reading
     */
    public String computeSha256(InputStream inputStream) throws IOException {
        Objects.requireNonNull(inputStream, "InputStream must not be null");
        try {
            MessageDigest messageDigest = MessageDigest.getInstance(DIGEST_ALGORITHM);
            byte[] buffer = new byte[8192]; // 8 KB read buffer
            int bytesRead;
            while ((bytesRead = inputStream.read(buffer)) != -1) {
                messageDigest.update(buffer, 0, bytesRead);
            }
            return HexFormat.of().formatHex(messageDigest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm not supported by JVM", e);
        }
    }

    /**
     * Verifies that the SHA-256 digest of the given data matches the expected hexadecimal string.
     * Handles case-insensitive hex comparison.
     *
     * @param data         payload bytes to verify
     * @param expectedHash expected 64-character hex hash string
     * @return true if digests match byte-for-byte; false otherwise
     */
    public boolean verifySha256(byte[] data, String expectedHash) {
        if (data == null || expectedHash == null) {
            return false;
        }
        String calculatedHash = computeSha256(data);
        return calculatedHash.equalsIgnoreCase(expectedHash.trim());
    }
}
