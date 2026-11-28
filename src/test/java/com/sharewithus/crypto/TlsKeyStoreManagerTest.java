package com.sharewithus.crypto;

import com.sharewithus.config.AppProperties;
import com.sharewithus.transfer.PrivateTlsPeer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Focused unit tests for {@link TlsKeyStoreManager}.
 *
 * Tests:
 * 1. First-time keystore generation.
 * 2. Loading an existing keystore.
 * 3. Persistence across manager instances/restarts.
 * 4. SSLContext creation.
 * 5. Missing password configuration fails safely.
 * 6. Corrupted keystore detection (no silent replacement).
 * 7. Refusing to overwrite an existing keystore.
 * 8. Load-or-create idempotency.
 * 9. PrivateTlsPeer constructor integration.
 */
class TlsKeyStoreManagerTest {

    // A fixed test password supplied via explicit-password constructor to avoid env-var dependency.
    private static final char[] TEST_PASSWORD = "test-p@ssw0rd-secure".toCharArray();

    @TempDir
    Path tempDir;

    private Path keystorePath;

    @BeforeEach
    void setUp() {
        keystorePath = tempDir.resolve("test-keystore.p12");
    }

    @AfterEach
    void tearDown() {
        // Clear any system properties set during tests
        System.clearProperty(TlsKeyStoreManager.SYS_PROP_KEYSTORE_PASSWORD);
    }

    // -------------------------------------------------------------------------
    // Helper
    // -------------------------------------------------------------------------

    private TlsKeyStoreManager managerWithExplicitPassword(Path path) {
        return new TlsKeyStoreManager(path, TEST_PASSWORD);
    }

    // -------------------------------------------------------------------------
    // 1. First-time keystore generation
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("generateKeyStore should create a valid PKCS12 file when none exists")
    void generateKeyStore_createsValidPkcs12File() throws GeneralSecurityException, IOException {
        TlsKeyStoreManager manager = managerWithExplicitPassword(keystorePath);

        assertThat(Files.exists(keystorePath)).isFalse();

        manager.generateKeyStore();

        assertThat(Files.exists(keystorePath)).isTrue();
        assertThat(Files.size(keystorePath)).isGreaterThan(0L);
    }

    @Test
    @DisplayName("generateKeyStore should create parent directories automatically")
    void generateKeyStore_createsParentDirectories() throws GeneralSecurityException, IOException {
        Path nestedPath = tempDir.resolve("security/sub/dir/peer.p12");
        TlsKeyStoreManager manager = new TlsKeyStoreManager(nestedPath, TEST_PASSWORD);

        manager.generateKeyStore();

        assertThat(Files.exists(nestedPath)).isTrue();
        assertThat(Files.size(nestedPath)).isGreaterThan(0L);
    }

    @Test
    @DisplayName("generateKeyStore should refuse to overwrite an existing keystore")
    void generateKeyStore_refusesToOverwriteExistingKeystore() throws GeneralSecurityException, IOException {
        TlsKeyStoreManager manager = managerWithExplicitPassword(keystorePath);
        manager.generateKeyStore(); // First generation succeeds

        assertThatThrownBy(manager::generateKeyStore)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already exists");
    }

    @Test
    @DisplayName("generateKeyStore should produce a unique node-specific keystore each time (different files)")
    void generateKeyStore_producesNodeSpecificKeystore() throws GeneralSecurityException, IOException {
        Path path1 = tempDir.resolve("peer1.p12");
        Path path2 = tempDir.resolve("peer2.p12");

        TlsKeyStoreManager m1 = new TlsKeyStoreManager(path1, TEST_PASSWORD);
        TlsKeyStoreManager m2 = new TlsKeyStoreManager(path2, TEST_PASSWORD);

        m1.generateKeyStore();
        m2.generateKeyStore();

        // Both exist
        assertThat(Files.exists(path1)).isTrue();
        assertThat(Files.exists(path2)).isTrue();

        // The keystores are distinct in content (different node UUIDs → different certificates)
        byte[] content1 = Files.readAllBytes(path1);
        byte[] content2 = Files.readAllBytes(path2);
        assertThat(content1).isNotEqualTo(content2);
    }

    // -------------------------------------------------------------------------
    // 2. Load existing keystore
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("loadKeyStore should return a KeyStore containing the generated alias")
    void loadKeyStore_returnsKeyStoreWithAlias() throws GeneralSecurityException, IOException {
        TlsKeyStoreManager manager = managerWithExplicitPassword(keystorePath);
        manager.generateKeyStore();

        KeyStore loaded = manager.loadKeyStore();

        assertThat(loaded).isNotNull();
        assertThat(loaded.containsAlias(TlsKeyStoreManager.DEFAULT_ALIAS)).isTrue();
    }

    @Test
    @DisplayName("loadKeyStore should fail with FileNotFoundException when keystore file is absent")
    void loadKeyStore_throwsFileNotFoundWhenMissing() {
        TlsKeyStoreManager manager = managerWithExplicitPassword(keystorePath);

        assertThatThrownBy(manager::loadKeyStore)
                .isInstanceOf(FileNotFoundException.class)
                .hasMessageContaining("does not exist");
    }

    @Test
    @DisplayName("loadKeyStore should fail with GeneralSecurityException when keystore file is empty")
    void loadKeyStore_throwsOnEmptyFile() throws IOException {
        Files.createFile(keystorePath); // creates 0-byte file
        TlsKeyStoreManager manager = managerWithExplicitPassword(keystorePath);

        assertThatThrownBy(manager::loadKeyStore)
                .isInstanceOf(GeneralSecurityException.class)
                .hasMessageContaining("empty");
    }

    // -------------------------------------------------------------------------
    // 3. Persistence across manager instances/restarts
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("keystore generated by one manager instance should be loadable by a second instance (simulating restart)")
    void loadKeyStore_persistsAcrossManagerInstances() throws GeneralSecurityException, IOException {
        // Instance 1: generate
        TlsKeyStoreManager firstRun = managerWithExplicitPassword(keystorePath);
        firstRun.generateKeyStore();

        // Instance 2: load independently (same path and password)
        TlsKeyStoreManager secondRun = managerWithExplicitPassword(keystorePath);
        KeyStore loaded = secondRun.loadKeyStore();

        assertThat(loaded).isNotNull();
        assertThat(loaded.containsAlias(TlsKeyStoreManager.DEFAULT_ALIAS)).isTrue();
    }

    @Test
    @DisplayName("loadOrCreateKeyStore should generate on first call and load on subsequent calls")
    void loadOrCreateKeyStore_isIdempotent() throws GeneralSecurityException, IOException {
        TlsKeyStoreManager manager = managerWithExplicitPassword(keystorePath);

        assertThat(Files.exists(keystorePath)).isFalse();

        // First call: should generate, then load
        KeyStore first = manager.loadOrCreateKeyStore();
        assertThat(Files.exists(keystorePath)).isTrue();
        assertThat(first).isNotNull();

        // Second call: should load without regenerating
        byte[] contentAfterFirstCall = Files.readAllBytes(keystorePath);
        KeyStore second = manager.loadOrCreateKeyStore();
        byte[] contentAfterSecondCall = Files.readAllBytes(keystorePath);

        assertThat(second).isNotNull();
        assertThat(contentAfterSecondCall).isEqualTo(contentAfterFirstCall);
    }

    // -------------------------------------------------------------------------
    // 4. SSLContext creation
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("createSslContext should return a TLS 1.3 SSLContext ready for use")
    void createSslContext_returnsTls13Context() throws GeneralSecurityException, IOException {
        TlsKeyStoreManager manager = managerWithExplicitPassword(keystorePath);

        SSLContext ctx = manager.createSslContext();

        assertThat(ctx).isNotNull();
        assertThat(ctx.getProtocol()).isEqualTo(PrivateTlsPeer.TLS_PROTOCOL_VERSION);
        assertThat(ctx.getServerSocketFactory()).isNotNull();
        assertThat(ctx.getSocketFactory()).isNotNull();
    }

    @Test
    @DisplayName("createSslContext should use the configured keystore alias")
    void createSslContext_usesConfiguredAlias() throws GeneralSecurityException, IOException {
        TlsKeyStoreManager manager = managerWithExplicitPassword(keystorePath);
        KeyStore ks = manager.loadOrCreateKeyStore();

        assertThat(ks.containsAlias(TlsKeyStoreManager.DEFAULT_ALIAS)).isTrue();
    }

    // -------------------------------------------------------------------------
    // 5. Missing password configuration fails safely
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("generateKeyStore auto-provisions a password file when none is configured")
    void generateKeyStore_autoProvisionsPasswordFile() throws GeneralSecurityException, IOException {
        // No env vars, no sysprop, no explicit password, keystore absent:
        // a random password is generated, persisted to <keystore>.pwd, and used.
        System.clearProperty(TlsKeyStoreManager.SYS_PROP_KEYSTORE_PASSWORD);
        TlsKeyStoreManager manager = new TlsKeyStoreManager(
                keystorePath,
                TlsKeyStoreManager.DEFAULT_ALIAS,
                varName -> null,
                null
        );

        manager.generateKeyStore();

        Path pwdFile = keystorePath.resolveSibling(keystorePath.getFileName() + ".pwd");
        assertThat(Files.exists(keystorePath)).isTrue();
        assertThat(Files.exists(pwdFile)).isTrue();
        assertThat(Files.readString(pwdFile).trim()).isNotBlank();

        // A fresh manager with no configured password can now load the keystore
        // via the persisted password file.
        TlsKeyStoreManager reloader = new TlsKeyStoreManager(
                keystorePath,
                TlsKeyStoreManager.DEFAULT_ALIAS,
                varName -> null,
                null
        );
        assertThat(reloader.loadKeyStore()).isNotNull();
    }

    @Test
    @DisplayName("loadKeyStore should fail with GeneralSecurityException when no password is configured")
    void loadKeyStore_failsWhenPasswordNotConfigured() throws GeneralSecurityException, IOException {
        // Generate the keystore first using a valid password
        TlsKeyStoreManager generatorManager = managerWithExplicitPassword(keystorePath);
        generatorManager.generateKeyStore();

        // Now try to load with no password configured
        System.clearProperty(TlsKeyStoreManager.SYS_PROP_KEYSTORE_PASSWORD);
        TlsKeyStoreManager noPasswordManager = new TlsKeyStoreManager(
                keystorePath,
                TlsKeyStoreManager.DEFAULT_ALIAS,
                varName -> null,
                null
        );

        assertThatThrownBy(noPasswordManager::loadKeyStore)
                .isInstanceOf(GeneralSecurityException.class)
                .hasMessageContaining("Keystore password is not configured");
    }

    @Test
    @DisplayName("password should be resolved from SHAREWITHUS_KEYSTORE_PASSWORD environment variable")
    void generateKeyStore_resolvesPasswordFromPrimaryEnvVar() throws GeneralSecurityException, IOException {
        // Simulate the primary env var being set
        Map<String, String> fakeEnv = Map.of(TlsKeyStoreManager.ENV_KEYSTORE_PASSWORD, "env-password-value");
        TlsKeyStoreManager manager = new TlsKeyStoreManager(
                keystorePath,
                TlsKeyStoreManager.DEFAULT_ALIAS,
                fakeEnv::get,
                null
        );

        manager.generateKeyStore();

        assertThat(Files.exists(keystorePath)).isTrue();
    }

    @Test
    @DisplayName("password should fall back to TLS_KEYSTORE_PASSWORD alternate env var")
    void generateKeyStore_resolvesPasswordFromAlternateEnvVar() throws GeneralSecurityException, IOException {
        // Primary env var missing, alternate is set
        Map<String, String> fakeEnv = Map.of(TlsKeyStoreManager.ALT_ENV_KEYSTORE_PASSWORD, "alt-env-password");
        TlsKeyStoreManager manager = new TlsKeyStoreManager(
                keystorePath,
                TlsKeyStoreManager.DEFAULT_ALIAS,
                fakeEnv::get,
                null
        );

        manager.generateKeyStore();

        assertThat(Files.exists(keystorePath)).isTrue();
    }

    @Test
    @DisplayName("password should fall back to system property sharewithus.keystore.password")
    void generateKeyStore_resolvesPasswordFromSystemProperty() throws GeneralSecurityException, IOException {
        System.setProperty(TlsKeyStoreManager.SYS_PROP_KEYSTORE_PASSWORD, "sysprop-password");

        TlsKeyStoreManager manager = new TlsKeyStoreManager(
                keystorePath,
                TlsKeyStoreManager.DEFAULT_ALIAS,
                varName -> null, // no env vars
                null
        );

        manager.generateKeyStore();

        assertThat(Files.exists(keystorePath)).isTrue();
    }

    // -------------------------------------------------------------------------
    // 6. Corrupted keystore handling — no silent replacement
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("loadKeyStore should fail with GeneralSecurityException on a corrupted (non-PKCS12) file")
    void loadKeyStore_throwsOnCorruptedFile() throws IOException {
        // Write garbage bytes that are definitely not valid PKCS12
        Files.write(keystorePath, "this is not a valid PKCS12 keystore".getBytes());
        TlsKeyStoreManager manager = managerWithExplicitPassword(keystorePath);

        assertThatThrownBy(manager::loadKeyStore)
                .isInstanceOf(GeneralSecurityException.class)
                .hasMessageContaining("corrupted");
    }

    @Test
    @DisplayName("loadOrCreateKeyStore should NOT overwrite an existing corrupted keystore")
    void loadOrCreateKeyStore_doesNotOverwriteCorruptedKeystore() throws IOException {
        // Write a corrupt keystore (non-empty but invalid)
        byte[] corruptedBytes = "CORRUPTED_GARBAGE_DATA".getBytes();
        Files.write(keystorePath, corruptedBytes);

        TlsKeyStoreManager manager = managerWithExplicitPassword(keystorePath);

        // loadOrCreateKeyStore should detect the existing file and try to load it, not replace it
        assertThatThrownBy(manager::loadOrCreateKeyStore)
                .isInstanceOf(GeneralSecurityException.class);

        // The corrupted file must still be intact (not overwritten with a new keystore)
        assertThat(Files.readAllBytes(keystorePath)).isEqualTo(corruptedBytes);
    }

    // -------------------------------------------------------------------------
    // 7. AppProperties binding
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("TlsKeyStoreManager should resolve keystore path from AppProperties.Security")
    void manager_resolvesKeystorePathFromAppProperties() {
        AppProperties props = new AppProperties();
        props.getSecurity().setKeystorePath("./custom/path/to/peer.p12");

        TlsKeyStoreManager manager = new TlsKeyStoreManager(props);

        assertThat(manager.getKeystorePath()).isEqualTo(Path.of("./custom/path/to/peer.p12"));
    }

    @Test
    @DisplayName("keyStoreExists should return false when file is absent and true after generation")
    void keyStoreExists_reflectsFilePresence() throws GeneralSecurityException, IOException {
        TlsKeyStoreManager manager = managerWithExplicitPassword(keystorePath);

        assertThat(manager.keyStoreExists()).isFalse();
        manager.generateKeyStore();
        assertThat(manager.keyStoreExists()).isTrue();
    }

    // -------------------------------------------------------------------------
    // 9. Generated certificate and key properties
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("generateKeyStore should produce an RSA 2048 self-signed SHA256withRSA X.509 certificate with a recoverable private key")
    void generateKeyStore_producesValidRsa2048CertificateAndKey() throws GeneralSecurityException, IOException {
        TlsKeyStoreManager manager = managerWithExplicitPassword(keystorePath);
        manager.generateKeyStore();

        KeyStore ks = manager.loadKeyStore();
        Certificate cert = ks.getCertificate(TlsKeyStoreManager.DEFAULT_ALIAS);

        assertThat(cert).isInstanceOf(X509Certificate.class);
        X509Certificate x509 = (X509Certificate) cert;
        assertThat(x509.getSigAlgName()).contains("SHA256withRSA");
        assertThat(x509.getPublicKey()).isInstanceOf(RSAPublicKey.class);
        assertThat(((RSAPublicKey) x509.getPublicKey()).getModulus().bitLength()).isEqualTo(2048);
        // Self-signed: subject and issuer must match.
        assertThat(x509.getSubjectX500Principal()).isEqualTo(x509.getIssuerX500Principal());
        x509.checkValidity();

        Key key = ks.getKey(TlsKeyStoreManager.DEFAULT_ALIAS, TEST_PASSWORD);
        assertThat(key).isInstanceOf(PrivateKey.class);
    }

    // -------------------------------------------------------------------------
    // 10. Alias and entry validation on load
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("loadKeyStore should reject a keystore that only contains an unrelated alias")
    void loadKeyStore_rejectsKeystoreWithUnrelatedAlias() throws Exception {
        // Build a valid keystore elsewhere, then re-store its key entry under a
        // different alias at the path under test.
        Path donorPath = tempDir.resolve("donor.p12");
        KeyStore donor = generateAndLoad(donorPath);

        KeyStore foreign = KeyStore.getInstance(TlsKeyStoreManager.KEYSTORE_TYPE);
        foreign.load(null, null);
        foreign.setKeyEntry(
                "unrelated-alias",
                donor.getKey(TlsKeyStoreManager.DEFAULT_ALIAS, TEST_PASSWORD),
                TEST_PASSWORD,
                donor.getCertificateChain(TlsKeyStoreManager.DEFAULT_ALIAS)
        );
        try (OutputStream out = Files.newOutputStream(keystorePath)) {
            foreign.store(out, TEST_PASSWORD);
        }

        TlsKeyStoreManager manager = managerWithExplicitPassword(keystorePath);
        assertThatThrownBy(manager::loadKeyStore)
                .isInstanceOf(GeneralSecurityException.class)
                .hasMessageContaining("alias");
    }

    @Test
    @DisplayName("loadKeyStore should reject the expected alias when it holds no private key")
    void loadKeyStore_rejectsAliasWithoutPrivateKey() throws Exception {
        Path donorPath = tempDir.resolve("donor.p12");
        KeyStore donor = generateAndLoad(donorPath);

        KeyStore foreign = KeyStore.getInstance(TlsKeyStoreManager.KEYSTORE_TYPE);
        foreign.load(null, null);
        foreign.setCertificateEntry(
                TlsKeyStoreManager.DEFAULT_ALIAS,
                donor.getCertificate(TlsKeyStoreManager.DEFAULT_ALIAS)
        );
        try (OutputStream out = Files.newOutputStream(keystorePath)) {
            foreign.store(out, TEST_PASSWORD);
        }

        TlsKeyStoreManager manager = managerWithExplicitPassword(keystorePath);
        assertThatThrownBy(manager::loadKeyStore)
                .isInstanceOf(GeneralSecurityException.class);
    }

    @Test
    @DisplayName("loadKeyStore should reject a keystore opened with the wrong password")
    void loadKeyStore_rejectsWrongPassword() throws GeneralSecurityException, IOException {
        managerWithExplicitPassword(keystorePath).generateKeyStore();

        char[] wrongPassword = "a-different-password".toCharArray();
        TlsKeyStoreManager wrongPwManager = new TlsKeyStoreManager(keystorePath, wrongPassword);

        assertThatThrownBy(wrongPwManager::loadKeyStore)
                .isInstanceOf(GeneralSecurityException.class);
    }

    // -------------------------------------------------------------------------
    // 11. Corrupted keystore is never overwritten by generateKeyStore
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("generateKeyStore should refuse to overwrite an existing corrupted keystore")
    void generateKeyStore_refusesToOverwriteCorruptedKeystore() throws IOException {
        byte[] garbage = "THIS_IS_NOT_A_VALID_KEYSTORE".getBytes();
        Files.write(keystorePath, garbage);

        TlsKeyStoreManager manager = managerWithExplicitPassword(keystorePath);

        assertThatThrownBy(manager::generateKeyStore)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already exists");

        assertThat(Files.readAllBytes(keystorePath)).isEqualTo(garbage);
    }

    @Test
    @DisplayName("loadKeyStore should reject a private key that does not match the certificate public key")
    void loadKeyStore_rejectsMismatchedKeyAndCertificate() throws Exception {
        // Two independent keystores: splice key material from A with the
        // certificate chain from B under the expected alias.
        KeyStore ksA = generateAndLoad(tempDir.resolve("donor-a.p12"));
        KeyStore ksB = generateAndLoad(tempDir.resolve("donor-b.p12"));

        KeyStore foreign = KeyStore.getInstance(TlsKeyStoreManager.KEYSTORE_TYPE);
        foreign.load(null, null);
        foreign.setKeyEntry(
                TlsKeyStoreManager.DEFAULT_ALIAS,
                ksA.getKey(TlsKeyStoreManager.DEFAULT_ALIAS, TEST_PASSWORD),
                TEST_PASSWORD,
                ksB.getCertificateChain(TlsKeyStoreManager.DEFAULT_ALIAS)
        );
        try (OutputStream out = Files.newOutputStream(keystorePath)) {
            foreign.store(out, TEST_PASSWORD);
        }

        TlsKeyStoreManager manager = managerWithExplicitPassword(keystorePath);
        assertThatThrownBy(manager::loadKeyStore)
                .isInstanceOf(GeneralSecurityException.class)
                .hasMessageContaining("does not match");
    }

    // -------------------------------------------------------------------------
    // 11. Publishing safety: existing keystores are never overwritten
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("generateKeyStore should leave an existing valid keystore byte-for-byte unchanged")
    void generateKeyStore_existingKeystoreRemainsUnchanged() throws GeneralSecurityException, IOException {
        TlsKeyStoreManager manager = managerWithExplicitPassword(keystorePath);
        manager.generateKeyStore();
        byte[] before = Files.readAllBytes(keystorePath);

        assertThatThrownBy(manager::generateKeyStore)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already exists");

        assertThat(Files.readAllBytes(keystorePath)).isEqualTo(before);
    }

    @Test
    @DisplayName("concurrent first-start loadOrCreateKeyStore calls should all succeed on the same keystore")
    void loadOrCreateKeyStore_concurrentFirstStart() throws Exception {
        int threadCount = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        List<Future<KeyStore>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threadCount; i++) {
                futures.add(pool.submit(() -> managerWithExplicitPassword(keystorePath).loadOrCreateKeyStore()));
            }
            pool.shutdown();
            assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();

            for (Future<KeyStore> future : futures) {
                KeyStore ks = future.get();
                assertThat(ks).isNotNull();
                assertThat(ks.containsAlias(TlsKeyStoreManager.DEFAULT_ALIAS)).isTrue();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private KeyStore generateAndLoad(Path path) throws GeneralSecurityException, IOException {
        TlsKeyStoreManager generator = new TlsKeyStoreManager(path, TEST_PASSWORD);
        generator.generateKeyStore();
        KeyStore ks = KeyStore.getInstance(TlsKeyStoreManager.KEYSTORE_TYPE);
        try (InputStream in = Files.newInputStream(path)) {
            ks.load(in, TEST_PASSWORD);
        }
        return ks;
    }

    // -------------------------------------------------------------------------
    // 8. PrivateTlsPeer constructor integration
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("PrivateTlsPeer(AppProperties, codec, TlsKeyStoreManager) should construct without error")
    void privateTlsPeer_acceptsTlsKeyStoreManagerViaConstructor() throws Exception {
        TlsKeyStoreManager manager = managerWithExplicitPassword(keystorePath);
        AppProperties appProperties = new AppProperties();
        appProperties.getPorts().setTls(0); // ephemeral port

        com.sharewithus.transfer.PrivateFrameCodec codec =
                new com.sharewithus.transfer.PrivateFrameCodec(appProperties);

        // Constructor variant that takes TlsKeyStoreManager directly
        com.sharewithus.transfer.PrivateTlsPeer peer =
                new com.sharewithus.transfer.PrivateTlsPeer(appProperties, codec, manager);

        assertThat(peer).isNotNull();
        // The peer should not be running until start() is called
        assertThat(peer.isRunning()).isFalse();
    }
}
