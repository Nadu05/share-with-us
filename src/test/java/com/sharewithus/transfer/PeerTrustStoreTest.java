package com.sharewithus.transfer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PeerTrustStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void pinsPersistByUserIdAndRejectOtherCertificates() throws Exception {
        Path file = tempDir.resolve("security/peers.properties");
        String firstFingerprint = "a".repeat(64);
        String rotatedFingerprint = "b".repeat(64);

        PeerTrustStore store = new PeerTrustStore(file);
        store.trust("peer-one", firstFingerprint);
        assertThat(store.matches("peer-one", firstFingerprint)).isTrue();
        assertThat(store.matches("peer-two", firstFingerprint)).isFalse();
        assertThat(store.matches("peer-one", rotatedFingerprint)).isFalse();

        PeerTrustStore reloaded = new PeerTrustStore(file);
        assertThat(reloaded.findFingerprint("peer-one")).contains(firstFingerprint);
        reloaded.trust("peer-one", rotatedFingerprint);

        assertThat(new PeerTrustStore(file).matches("peer-one", rotatedFingerprint)).isTrue();
    }

    @Test
    void rejectsMalformedFingerprints() throws Exception {
        PeerTrustStore store = new PeerTrustStore(tempDir.resolve("peers.properties"));

        assertThatThrownBy(() -> store.trust("peer-one", "not-a-fingerprint"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.matches("peer-one", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void formatsSha256FingerprintInGroupsOfBytes() {
        String fingerprint = "0123456789abcdef".repeat(4);

        assertThat(PeerTrustStore.formatFingerprint(fingerprint))
                .isEqualTo("01:23:45:67:89:AB:CD:EF:01:23:45:67:89:AB:CD:EF:"
                        + "01:23:45:67:89:AB:CD:EF:01:23:45:67:89:AB:CD:EF");
    }
}
