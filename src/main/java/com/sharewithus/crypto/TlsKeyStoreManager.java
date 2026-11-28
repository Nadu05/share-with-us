package com.sharewithus.crypto;

import com.sharewithus.config.AppProperties;
import com.sharewithus.transfer.PrivateTlsPeer;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Date;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

/**
 * Production PKCS12 TLS Keystore Lifecycle Manager for Member 4 (Direct P2P Private TLS).
 *
 * Responsibilities:
 * - Generate a node-specific RSA 2048-bit keypair and self-signed X.509 certificate
 *   on first application startup when the PKCS12 keystore does not exist.
 * - Load existing keystores on subsequent startups without overwriting them.
 * - Create parent directories automatically when generating the keystore.
 * - Manage TLS 1.3 {@link SSLContext} and {@link KeyManagerFactory} using JSSE.
 * - Resolve passwords securely from environment variables without hardcoded defaults.
 * - Never log or expose passwords or private key material.
 * - Safely detect and reject missing, empty, or corrupted keystores without silent replacement.
 * - Support constructor and dependency injection for {@link PrivateTlsPeer}.
 *
 * <p>Keystore generation is performed in-process via BouncyCastle's public APIs.
 * No {@code keytool} subprocess is spawned, so passwords are never exposed as
 * process arguments and no command-line timeout/cleanup handling is required.</p>
 *
 * <p><b>Unresolved integration requirement:</b> the project does not yet define how
 * self-signed peer certificates are authenticated. {@link #createSslContext()} uses
 * the default JSSE trust managers, which reject self-signed peer certificates on
 * outbound connections. A peer trust policy must be decided by the team leader before
 * direct P2P transfers can authenticate peers; callers may supply custom
 * {@link TrustManager}s via {@link #createSslContext(TrustManager[])} once that
 * policy is defined.</p>
 */
@Component
public class TlsKeyStoreManager {

    public static final String KEYSTORE_TYPE = "PKCS12";
    public static final String KEY_ALGORITHM = "RSA";
    public static final int KEY_SIZE = 2048;
    public static final int VALIDITY_DAYS = 365;
    public static final String DEFAULT_ALIAS = "private-peer";

    public static final String ENV_KEYSTORE_PASSWORD = "SHAREWITHUS_KEYSTORE_PASSWORD";
    public static final String ALT_ENV_KEYSTORE_PASSWORD = "TLS_KEYSTORE_PASSWORD";
    public static final String SYS_PROP_KEYSTORE_PASSWORD = "sharewithus.keystore.password";

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final String CERT_SIGNATURE_ALGORITHM = "SHA256withRSA";
    private static final long NOT_BEFORE_SKEW_MS = 5 * 60 * 1000L;

    private final Path keystorePath;
    private final String alias;
    private final Function<String, String> envProvider;
    private final char[] explicitPassword;

    /**
     * Spring DI constructor binding to configured {@link AppProperties}.
     */
    @Autowired
    public TlsKeyStoreManager(AppProperties appProperties) {
        this(
                resolveKeystorePath(appProperties),
                DEFAULT_ALIAS,
                System::getenv,
                null
        );
    }

    /**
     * Constructor allowing custom keystore path and environment variable resolver (useful for testing).
     */
    public TlsKeyStoreManager(Path keystorePath, Function<String, String> envProvider) {
        this(keystorePath, DEFAULT_ALIAS, envProvider, null);
    }

    /**
     * Constructor allowing custom keystore path and explicit in-memory password (useful for unit testing).
     */
    public TlsKeyStoreManager(Path keystorePath, char[] explicitPassword) {
        this(keystorePath, DEFAULT_ALIAS, System::getenv, explicitPassword);
    }

    /**
     * Full constructor for maximum flexibility.
     */
    public TlsKeyStoreManager(Path keystorePath, String alias, Function<String, String> envProvider, char[] explicitPassword) {
        this.keystorePath = Objects.requireNonNull(keystorePath, "Keystore path must not be null");
        this.alias = (alias != null && !alias.isBlank()) ? alias : DEFAULT_ALIAS;
        this.envProvider = (envProvider != null) ? envProvider : System::getenv;
        this.explicitPassword = (explicitPassword != null) ? explicitPassword.clone() : null;
    }

    /**
     * Default constructor using standard properties fallback.
     */
    public TlsKeyStoreManager() {
        this(new AppProperties());
    }

    private static Path resolveKeystorePath(AppProperties appProperties) {
        if (appProperties != null && appProperties.getSecurity() != null && appProperties.getSecurity().getKeystorePath() != null) {
            return Path.of(appProperties.getSecurity().getKeystorePath());
        }
        return Path.of("./data/security/private-peer.p12");
    }

    public Path getKeystorePath() {
        return keystorePath;
    }

    public String getAlias() {
        return alias;
    }

    public boolean keyStoreExists() {
        return Files.exists(keystorePath);
    }

    /**
     * Resolves the keystore password from configured sources.
     * Priority:
     * 1. Injected explicit in-memory password.
     * 2. Environment variable {@code SHAREWITHUS_KEYSTORE_PASSWORD}.
     * 3. Alternate environment variable {@code TLS_KEYSTORE_PASSWORD}.
     * 4. System property {@code sharewithus.keystore.password}.
     *
     * Fails safely if no password is configured. Callers must clear the
     * returned array with {@link Arrays#fill(char[], char)} after use.
     */
    private char[] resolvePassword() throws GeneralSecurityException {
        if (explicitPassword != null) {
            return explicitPassword.clone();
        }
        String pass = envProvider.apply(ENV_KEYSTORE_PASSWORD);
        if (pass == null || pass.isBlank()) {
            pass = envProvider.apply(ALT_ENV_KEYSTORE_PASSWORD);
        }
        if (pass == null || pass.isBlank()) {
            pass = System.getProperty(SYS_PROP_KEYSTORE_PASSWORD);
        }
        if (pass == null || pass.isBlank()) {
            // Fallback for local runs without env configuration: a password
            // file is created alongside a NEW keystore (never for an existing
            // one, which would be unrecoverable). Env/sysprop still win.
            char[] fromFile = resolvePasswordFile();
            if (fromFile != null) {
                return fromFile;
            }
            throw new GeneralSecurityException(
                    "Keystore password is not configured. Please set the " + ENV_KEYSTORE_PASSWORD
                            + " environment variable or " + SYS_PROP_KEYSTORE_PASSWORD
                            + " system property.");
        }
        return pass.toCharArray();
    }

    /** Sibling file holding the auto-generated keystore password, if any. */
    private Path passwordFilePath() {
        return keystorePath.resolveSibling(keystorePath.getFileName() + ".pwd");
    }

    /**
     * Reads an existing password file, or — only when no keystore exists yet —
     * generates a random password, persists it owner-only, and returns it.
     * Returns {@code null} when the keystore already exists and no password
     * is configured anywhere (unsafe to guess; caller must fail).
     */
    private char[] resolvePasswordFile() throws GeneralSecurityException {
        Path pwdFile = passwordFilePath();
        try {
            if (Files.exists(pwdFile)) {
                String stored = Files.readString(pwdFile).trim();
                if (!stored.isEmpty()) {
                    return stored.toCharArray();
                }
            }
            if (Files.exists(keystorePath)) {
                return null; // existing keystore, no configured password: fail safely
            }
            byte[] random = new byte[24];
            SECURE_RANDOM.nextBytes(random);
            String generated = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(random);
            Path parent = pwdFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(pwdFile, generated);
            try {
                Files.setPosixFilePermissions(pwdFile,
                        java.util.Set.of(
                                java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                                java.nio.file.attribute.PosixFilePermission.OWNER_WRITE));
            } catch (UnsupportedOperationException | IOException ignored) {
                // Non-POSIX filesystem: default ACLs apply.
            }
            return generated.toCharArray();
        } catch (IOException e) {
            throw new GeneralSecurityException("Failed to resolve keystore password file", e);
        }
    }

    /**
     * Generates a new node-specific PKCS12 keystore containing a 2048-bit RSA keypair
     * and self-signed X.509 certificate, entirely in-process.
     *
     * <p>The keystore is first written to a temporary sibling file and then moved into
     * place without replacing an existing file, so a concurrent or pre-existing
     * keystore (valid or corrupted) is never overwritten. Only the temporary file is
     * ever deleted on failure.</p>
     *
     * @throws IllegalStateException    if the keystore already exists.
     * @throws GeneralSecurityException if key/certificate generation fails.
     * @throws IOException              if filesystem operations fail.
     */
    public synchronized void generateKeyStore() throws GeneralSecurityException, IOException {
        if (Files.exists(keystorePath)) {
            throw new IllegalStateException("Keystore file already exists at " + keystorePath + "; refusing to overwrite.");
        }

        Path parent = keystorePath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        char[] password = resolvePassword();
        try {
            KeyPair keyPair = generateRsaKeyPair();
            X509Certificate certificate = generateSelfSignedCertificate(keyPair);

            KeyStore keyStore = KeyStore.getInstance(KEYSTORE_TYPE);
            keyStore.load(null, null);
            keyStore.setKeyEntry(alias, keyPair.getPrivate(), password, new Certificate[]{certificate});

            Path tempFile = keystorePath.resolveSibling(
                    keystorePath.getFileName() + ".tmp-" + UUID.randomUUID());
            try (OutputStream out = Files.newOutputStream(tempFile,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                keyStore.store(out, password);
            } catch (IOException | RuntimeException e) {
                Files.deleteIfExists(tempFile);
                throw e;
            }

            try {
                // Publish without ever replacing an existing target: the move
                // carries no REPLACE_EXISTING option, so a concurrently created
                // or pre-existing keystore always wins.
                moveNoReplace(tempFile, keystorePath);
            } catch (FileAlreadyExistsException e) {
                throw new IllegalStateException(
                        "Keystore file already exists at " + keystorePath + "; refusing to overwrite.", e);
            } finally {
                Files.deleteIfExists(tempFile); // no-op after a successful move
            }

            // Verify the freshly written keystore round-trips: correct format,
            // expected alias, recoverable private key and valid certificate.
            loadKeyStore();
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    /**
     * Moves {@code source} to {@code target} without replacing an existing target.
     * Uses a plain {@link Files#move(Path, Path, java.nio.file.CopyOption...)} with
     * no {@code REPLACE_EXISTING} (or any other) option: the sole priority is that
     * an existing keystore is never overwritten, so no atomicity is claimed or
     * required. If the target exists the move fails with
     * {@link FileAlreadyExistsException}.
     */
    private static void moveNoReplace(Path source, Path target) throws IOException {
        try {
            Files.move(source, target);
        } catch (IOException e) {
            // Some platforms (e.g. Windows) report an existing target during a
            // move as AccessDeniedException instead of FileAlreadyExistsException.
            // Normalize that case so callers can reliably detect the lost
            // publish race and never overwrite the existing file.
            if (Files.exists(target)) {
                throw new FileAlreadyExistsException(target.toString(), null, e.getMessage());
            }
            throw e;
        }
    }

    private KeyPair generateRsaKeyPair() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance(KEY_ALGORITHM);
        generator.initialize(KEY_SIZE, SECURE_RANDOM);
        return generator.generateKeyPair();
    }

    private X509Certificate generateSelfSignedCertificate(KeyPair keyPair) throws GeneralSecurityException {
        try {
            String nodeUuid = UUID.randomUUID().toString().substring(0, 8);
            X500Name subject = new X500Name("CN=ShareWithUs-" + nodeUuid + ", OU=P2P, O=ShareWithUs");

            long now = System.currentTimeMillis();
            // Positive, non-zero serial number.
            BigInteger serial = new BigInteger(63, SECURE_RANDOM).add(BigInteger.ONE);
            Date notBefore = new Date(now - NOT_BEFORE_SKEW_MS);
            Date notAfter = new Date(now + VALIDITY_DAYS * 24L * 60L * 60L * 1000L);

            JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                    subject, serial, notBefore, notAfter, subject, keyPair.getPublic());
            ContentSigner signer = new JcaContentSignerBuilder(CERT_SIGNATURE_ALGORITHM)
                    .build(keyPair.getPrivate());
            X509CertificateHolder holder = builder.build(signer);
            return new JcaX509CertificateConverter().getCertificate(holder);
        } catch (GeneralSecurityException e) {
            throw e;
        } catch (Exception e) {
            throw new GeneralSecurityException("Failed to generate self-signed X.509 certificate", e);
        }
    }

    /**
     * Loads an existing PKCS12 keystore from the configured path and validates that
     * the configured alias holds a private key with an X.509 certificate chain.
     * Fails safely without overwriting or modifying the file if it is corrupted or missing.
     *
     * @return loaded and validated {@link KeyStore}
     * @throws FileNotFoundException    if the file does not exist.
     * @throws GeneralSecurityException if the file is empty, corrupted, the password is
     *                                  wrong, or the expected key/certificate entry is absent.
     * @throws IOException              if reading the file fails.
     */
    public synchronized KeyStore loadKeyStore() throws GeneralSecurityException, IOException {
        if (!Files.exists(keystorePath)) {
            throw new FileNotFoundException("Keystore file does not exist: " + keystorePath);
        }

        if (Files.size(keystorePath) == 0) {
            throw new GeneralSecurityException("Keystore file is empty (corrupted): " + keystorePath);
        }

        char[] password = resolvePassword();
        try {
            KeyStore keyStore = KeyStore.getInstance(KEYSTORE_TYPE);
            try (InputStream in = Files.newInputStream(keystorePath)) {
                keyStore.load(in, password);
            } catch (IOException e) {
                throw new GeneralSecurityException(
                        "Failed to load PKCS12 keystore from " + keystorePath
                                + ": invalid format, wrong password, or corrupted file", e);
            }

            validateKeyStore(keyStore, password);
            return keyStore;
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    /**
     * Validates that the keystore contains the configured alias as a private-key entry
     * backed by an X.509 certificate chain, and that the private key is recoverable
     * with the configured password.
     */
    private void validateKeyStore(KeyStore keyStore, char[] password) throws GeneralSecurityException {
        if (!keyStore.containsAlias(alias)) {
            throw new GeneralSecurityException(
                    "Keystore does not contain the configured alias '" + alias + "': " + keystorePath);
        }
        if (!keyStore.isKeyEntry(alias)) {
            throw new GeneralSecurityException(
                    "Keystore alias '" + alias + "' does not contain a private key entry: " + keystorePath);
        }

        Certificate[] chain = keyStore.getCertificateChain(alias);
        if (chain == null || chain.length == 0 || !(chain[0] instanceof X509Certificate certificate)) {
            throw new GeneralSecurityException(
                    "Keystore alias '" + alias + "' is missing an X.509 certificate chain: " + keystorePath);
        }

        Key privateKey;
        try {
            privateKey = keyStore.getKey(alias, password);
        } catch (GeneralSecurityException e) {
            throw new GeneralSecurityException(
                    "Unable to recover the private key for alias '" + alias + "' in " + keystorePath, e);
        }
        if (!(privateKey instanceof PrivateKey key)) {
            throw new GeneralSecurityException(
                    "Keystore alias '" + alias + "' does not contain a private key: " + keystorePath);
        }

        // Prove the recovered private key corresponds to the certificate's public
        // key via a cryptographic challenge: sign random bytes with the private
        // key and verify the signature with the certificate public key.
        verifyKeyMatchesCertificate(key, certificate);

        try {
            certificate.checkValidity();
        } catch (CertificateException e) {
            throw new GeneralSecurityException(
                    "Certificate for alias '" + alias + "' in " + keystorePath + " is not currently valid", e);
        }
    }

    private void verifyKeyMatchesCertificate(PrivateKey privateKey, X509Certificate certificate)
            throws GeneralSecurityException {
        byte[] challenge = new byte[32];
        SECURE_RANDOM.nextBytes(challenge);

        Signature signer = Signature.getInstance(CERT_SIGNATURE_ALGORITHM);
        signer.initSign(privateKey);
        signer.update(challenge);
        byte[] signature = signer.sign();

        Signature verifier = Signature.getInstance(CERT_SIGNATURE_ALGORITHM);
        verifier.initVerify(certificate.getPublicKey());
        verifier.update(challenge);
        if (!verifier.verify(signature)) {
            throw new GeneralSecurityException(
                    "Private key does not match the certificate public key for alias '" + alias + "'");
        }
    }

    /**
     * Loads the existing keystore, or generates a new one if it does not yet exist.
     * If the file exists but is corrupted, this method will fail and NOT overwrite the existing file.
     *
     * @return loaded {@link KeyStore}
     */
    public synchronized KeyStore loadOrCreateKeyStore() throws GeneralSecurityException, IOException {
        if (!Files.exists(keystorePath)) {
            try {
                generateKeyStore();
            } catch (IllegalStateException e) {
                // A concurrent manager instance published the keystore first;
                // fall through and load the existing file instead of failing.
                if (!Files.exists(keystorePath)) {
                    throw e;
                }
            }
        }
        return loadKeyStore();
    }

    /**
     * Creates and initializes a TLS 1.3 {@link SSLContext} using the node's PKCS12 keystore.
     * Uses default JSSE trust verification; see the class-level note on the unresolved
     * peer certificate trust policy.
     */
    public SSLContext createSslContext() throws GeneralSecurityException, IOException {
        return createSslContext(null);
    }

    /**
     * Creates and initializes a TLS 1.3 {@link SSLContext} with custom {@link TrustManager} array.
     *
     * @param trustManagers optional custom trust managers, or {@code null} to use JSSE defaults.
     */
    public SSLContext createSslContext(TrustManager[] trustManagers) throws GeneralSecurityException, IOException {
        KeyStore keyStore = loadOrCreateKeyStore();
        char[] password = resolvePassword();
        try {
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(keyStore, password);

            SSLContext sslContext = SSLContext.getInstance(PrivateTlsPeer.TLS_PROTOCOL_VERSION);
            sslContext.init(kmf.getKeyManagers(), trustManagers, new SecureRandom());
            return sslContext;
        } finally {
            Arrays.fill(password, '\0');
        }
    }
}
