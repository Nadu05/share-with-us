package com.sharewithus.transfer;

import com.sharewithus.crypto.CryptoHelper;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Objects;

/**
 * Per-connection payload crypto session for Member 4 private transfers.
 *
 * Wraps {@link CryptoHelper}'s AES-256-GCM primitives with a caller-supplied
 * session key. Every encrypted payload gets a fresh 12-byte IV from
 * {@link CryptoHelper#generateIv()} — IVs are never reused for a given key.
 *
 * <p>No separate session-key exchange is defined. The application transports
 * its random key inside the mutually TLS-protected connection using the
 * existing {@code encryptedSessionKey} frame field; that field is not
 * independently encrypted. Certificate pin approval happens before the key
 * is accepted, but this is not a central identity authority.</p>
 */
public class PrivateTransferSession {

    /** An encrypted payload: 12-byte IV + AES-256-GCM ciphertext with 128-bit tag. */
    public record EncryptedPayload(byte[] iv, byte[] ciphertext) { }

    private final CryptoHelper cryptoHelper;
    private final SecretKey sessionKey;

    public PrivateTransferSession(CryptoHelper cryptoHelper, SecretKey sessionKey) {
        this.cryptoHelper = Objects.requireNonNull(cryptoHelper, "CryptoHelper must not be null");
        this.sessionKey = Objects.requireNonNull(sessionKey, "Session key must not be null");
    }

    public SecretKey getSessionKey() {
        return sessionKey;
    }

    /** Encrypts UTF-8 text into an {@link EncryptedPayload} with a fresh IV. */
    public EncryptedPayload encryptText(String text) throws GeneralSecurityException {
        Objects.requireNonNull(text, "Text must not be null");
        return encryptBytes(text.getBytes(StandardCharsets.UTF_8));
    }

    /** Decrypts an {@link EncryptedPayload} back to UTF-8 text. */
    public String decryptText(EncryptedPayload payload) throws GeneralSecurityException {
        return new String(decryptBytes(payload), StandardCharsets.UTF_8);
    }

    /** Encrypts arbitrary bytes (e.g. a file chunk) with a fresh IV. */
    public EncryptedPayload encryptBytes(byte[] plaintext) throws GeneralSecurityException {
        Objects.requireNonNull(plaintext, "Plaintext must not be null");
        byte[] iv = cryptoHelper.generateIv();
        byte[] ciphertext = cryptoHelper.encryptAesGcm(plaintext, sessionKey, iv);
        return new EncryptedPayload(iv, ciphertext);
    }

    /**
     * Decrypts ciphertext produced by {@link #encryptBytes}. Throws
     * {@link GeneralSecurityException} on GCM authentication failure — no
     * plaintext is returned before authentication succeeds.
     */
    public byte[] decryptBytes(EncryptedPayload payload) throws GeneralSecurityException {
        Objects.requireNonNull(payload, "Payload must not be null");
        return cryptoHelper.decryptAesGcm(payload.ciphertext(), sessionKey, payload.iv());
    }

    /** Convenience decrypt matching {@link PrivateFrame.DataChunk} fields. */
    public byte[] decryptChunk(byte[] iv, byte[] ciphertext) throws GeneralSecurityException {
        return decryptBytes(new EncryptedPayload(iv, ciphertext));
    }

    /** Encrypts bytes into a {@link PrivateFrame} DATA_CHUNK-ready payload pair. */
    public EncryptedPayload encryptChunk(byte[] plaintextChunk) throws GeneralSecurityException {
        return encryptBytes(plaintextChunk);
    }
}
