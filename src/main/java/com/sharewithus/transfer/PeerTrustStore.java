package com.sharewithus.transfer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.regex.Pattern;

/**
 * Stores locally approved peer certificate fingerprints, keyed by authenticated
 * application user ID. Initial approval must be confirmed by the user after
 * comparing the fingerprint through a separate trusted channel.
 */
public final class PeerTrustStore {

    private static final String KEY_PREFIX = "peer.";
    private static final Pattern FINGERPRINT = Pattern.compile("[0-9a-f]{64}");

    private final Path file;
    private final Map<String, String> fingerprints = new HashMap<>();

    public PeerTrustStore(Path file) throws IOException {
        this.file = Objects.requireNonNull(file, "Peer trust-store path must not be null")
                .toAbsolutePath().normalize();
        load();
    }

    private PeerTrustStore() {
        file = null;
    }

    static PeerTrustStore inMemory() {
        return new PeerTrustStore();
    }

    public static String fingerprint(X509Certificate certificate)
            throws GeneralSecurityException {
        Objects.requireNonNull(certificate, "Peer certificate must not be null");
        return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
    }

    public static String formatFingerprint(String fingerprint) {
    String normalized = normalizeFingerprint(fingerprint);
    StringBuilder formatted = new StringBuilder();

    for (int i = 0; i < normalized.length(); i += 2) {
        if (i > 0) {
            formatted.append(':');
        }

        formatted.append(normalized, i, i + 2);
    }

    return formatted.toString().toUpperCase(java.util.Locale.ROOT);
}
    public synchronized Optional<String> findFingerprint(String userId) {
        requireUserId(userId);
        return Optional.ofNullable(fingerprints.get(userId.trim()));
    }

    public synchronized boolean matches(String userId, String fingerprint) {
    String key = requireUserId(userId);
    String normalized = normalizeFingerprint(fingerprint);

    String expected = fingerprints.get(key);
    return expected != null && expected.equals(normalized);
}

    public synchronized void trust(String userId, String fingerprint) throws IOException {
        String key = requireUserId(userId);
        String normalized = normalizeFingerprint(fingerprint);
        String previous = fingerprints.put(key, normalized);
        try {
            save();
        } catch (IOException e) {
            if (previous == null) {
                fingerprints.remove(key);
            } else {
                fingerprints.put(key, previous);
            }
            throw e;
        }
    }

    private void load() throws IOException {
        if (file == null || !Files.exists(file)) {
            return;
        }
        if (!Files.isRegularFile(file)) {
            throw new IOException("Peer trust-store path is not a regular file: " + file);
        }
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(file)) {
            properties.load(input);
        }
        for (String propertyName : properties.stringPropertyNames()) {
            if (!propertyName.startsWith(KEY_PREFIX)) {
                throw new IOException("Unexpected entry in peer trust store");
            }
            String userId;
            try {
                userId = new String(Base64.getUrlDecoder().decode(
                        propertyName.substring(KEY_PREFIX.length())), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid user ID entry in peer trust store", e);
            }
            String fingerprint = normalizeFingerprint(properties.getProperty(propertyName));
            fingerprints.put(requireUserId(userId), fingerprint);
        }
    }

    private void save() throws IOException {
        if (file == null) {
            return;
        }
        Path parent = file.getParent();
        Files.createDirectories(parent);
        Properties properties = new Properties();
        fingerprints.forEach((userId, fingerprint) -> properties.setProperty(
                KEY_PREFIX + Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(userId.getBytes(StandardCharsets.UTF_8)),
                fingerprint));

        Path temporary = Files.createTempFile(parent, file.getFileName().toString(), ".tmp");
        try {
            try (OutputStream output = Files.newOutputStream(temporary)) {
                properties.store(output, "Pinned Share With Us peer certificate fingerprints");
            }
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static String requireUserId(String userId) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("Peer user ID must not be blank");
        }
        return userId.trim();
    }

    private static String normalizeFingerprint(String fingerprint) {
        if (fingerprint == null) {
            throw new IllegalArgumentException("Peer certificate fingerprint must not be null");
        }
        String normalized = fingerprint.replace(":", "").trim().toLowerCase(java.util.Locale.ROOT);
        if (!FINGERPRINT.matcher(normalized).matches()) {
            throw new IllegalArgumentException("Peer certificate fingerprint must be a SHA-256 hex value");
        }
        return normalized;
    }
}
