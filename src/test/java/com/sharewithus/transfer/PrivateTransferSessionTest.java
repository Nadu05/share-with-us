package com.sharewithus.transfer;

import com.sharewithus.crypto.CryptoHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PrivateTransferSessionTest {

    private CryptoHelper cryptoHelper;
    private SecretKey key;
    private PrivateTransferSession session;

    @BeforeEach
    void setUp() {
        cryptoHelper = new CryptoHelper();
        key = cryptoHelper.generateAesKey();
        session = new PrivateTransferSession(cryptoHelper, key);
    }

    @Test
    @DisplayName("text encrypt/decrypt round-trip preserves content")
    void textRoundTrip() throws Exception {
        String text = "Hello, private peer! 🔒";
        PrivateTransferSession.EncryptedPayload p = session.encryptText(text);
        assertThat(p.iv()).hasSize(CryptoHelper.GCM_IV_LENGTH_BYTES);
        assertThat(session.decryptText(p)).isEqualTo(text);
    }

    @Test
    @DisplayName("every encryption uses a fresh IV (no IV reuse)")
    void ivsAreUniquePerEncryption() throws Exception {
        Set<String> ivs = new HashSet<>();
        for (int i = 0; i < 50; i++) {
            ivs.add(java.util.Base64.getEncoder().encodeToString(session.encryptText("m" + i).iv()));
        }
        assertThat(ivs).hasSize(50);
    }

    @Test
    @DisplayName("tampered ciphertext fails GCM authentication")
    void tamperedCiphertextRejected() throws Exception {
        PrivateTransferSession.EncryptedPayload p = session.encryptText("secret");
        byte[] tampered = p.ciphertext().clone();
        tampered[tampered.length - 1] ^= 0x01;
        assertThatThrownBy(() -> session.decryptBytes(
                new PrivateTransferSession.EncryptedPayload(p.iv(), tampered)))
                .isInstanceOf(GeneralSecurityException.class);
    }

    @Test
    @DisplayName("wrong key fails authentication")
    void wrongKeyRejected() throws Exception {
        PrivateTransferSession.EncryptedPayload p = session.encryptText("secret");
        PrivateTransferSession other = new PrivateTransferSession(cryptoHelper,
                cryptoHelper.generateAesKey());
        assertThatThrownBy(() -> other.decryptBytes(p))
                .isInstanceOf(GeneralSecurityException.class);
    }

    @Test
    @DisplayName("file chunk encrypt/decrypt round-trip preserves bytes")
    void chunkRoundTrip() throws Exception {
        byte[] chunk = new byte[1024];
        new java.security.SecureRandom().nextBytes(chunk);
        PrivateTransferSession.EncryptedPayload p = session.encryptChunk(chunk);
        assertThat(session.decryptChunk(p.iv(), p.ciphertext())).isEqualTo(chunk);
    }

    @Test
    @DisplayName("utf8 round-trip via raw bytes")
    void utf8BytesRoundTrip() throws Exception {
        byte[] data = "ünïcödé ✓".getBytes(StandardCharsets.UTF_8);
        PrivateTransferSession.EncryptedPayload p = session.encryptBytes(data);
        assertThat(session.decryptBytes(p)).isEqualTo(data);
    }
}
