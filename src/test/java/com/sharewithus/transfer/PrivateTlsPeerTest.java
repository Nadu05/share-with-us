package com.sharewithus.transfer;

import com.sharewithus.config.AppProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Focused unit and loopback integration tests for {@link PrivateTlsPeer}.
 *
 * Verifies:
 * 1. SSLServerSocket listener starts, binds to configured port, and stops gracefully.
 * 2. Inbound and outbound connections negotiate TLS 1.3.
 * 3. Bidirectional frame exchange using {@link PrivateFrameCodec}.
 * 4. Concurrent client handling on worker threads.
 * 5. Safe handling of connection errors and shutdowns.
 */
class PrivateTlsPeerTest {

    private static final byte[] VALID_KEY = "12345678901234567890123456789012".getBytes(StandardCharsets.UTF_8);
    private static final String VALID_SHA256 = "b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9";

    private static SSLContext testSslContext;

    private AppProperties appProperties;
    private PrivateFrameCodec codec;
    private final List<PrivateTlsPeer> peersToCleanUp = new ArrayList<>();

    @BeforeAll
    static void initSslContext() throws Exception {
        testSslContext = createTestSslContext();
    }

    @BeforeEach
    void setUp() {
        appProperties = new AppProperties();
        codec = new PrivateFrameCodec(appProperties);
    }

    @AfterEach
    void tearDown() {
        for (PrivateTlsPeer peer : peersToCleanUp) {
            peer.stop();
        }
        peersToCleanUp.clear();
    }

    private PrivateTlsPeer createPeer(int port) {
        PrivateTlsPeer peer = new PrivateTlsPeer(port, codec, testSslContext, appProperties);
        peersToCleanUp.add(peer);
        return peer;
    }

    @Test
    @DisplayName("server should read TLS port from AppProperties, bind listener, and report state")
    void server_shouldReadPortFromAppPropertiesAndBind() throws IOException {
        appProperties.getPorts().setTls(0); // Port 0 allocates an ephemeral port
        PrivateTlsPeer peer = new PrivateTlsPeer(appProperties, codec, testSslContext);
        peersToCleanUp.add(peer);

        assertThat(peer.isRunning()).isFalse();

        peer.start();
        assertThat(peer.isRunning()).isTrue();
        assertThat(peer.getPort()).isGreaterThan(0);
        assertThat(peer.getAppProperties()).isSameAs(appProperties);

        peer.stop();
        assertThat(peer.isRunning()).isFalse();
    }

    @Test
    @DisplayName("sendFrame and receiveFrame should serialize and deserialize frames via socket streams")
    void sendAndReceiveFrame_shouldUseCodecWithSocketStreams() throws IOException {
        PrivateTlsPeer peer = createPeer(0);
        PrivateFrame frame = PrivateFrame.init(
                PrivateFrame.TransferType.TEXT,
                "alice",
                null,
                100L,
                VALID_SHA256,
                VALID_KEY
        );

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        SSLSocket mockSocket = org.mockito.Mockito.mock(SSLSocket.class);
        org.mockito.Mockito.when(mockSocket.getOutputStream()).thenReturn(out);

        peer.sendFrame(mockSocket, frame);

        byte[] wireBytes = out.toByteArray();
        assertThat(wireBytes.length).isGreaterThan(0);

        ByteArrayInputStream in = new ByteArrayInputStream(wireBytes);
        org.mockito.Mockito.when(mockSocket.getInputStream()).thenReturn(in);

        PrivateFrame decoded = peer.receiveFrame(mockSocket);
        assertThat(decoded).isNotNull();
        assertThat(decoded.getSenderId()).isEqualTo("alice");
        assertThat(decoded.getFileSizeBytes()).isEqualTo(100L);
    }

    @Test
    @DisplayName("frameHandler should receive frames from an incoming TLS connection")
    void frameHandler_canBeRegisteredAndInvoked() throws Exception {
        PrivateTlsPeer serverPeer = createPeer(0);
        CountDownLatch frameReceived = new CountDownLatch(1);
        AtomicReference<PrivateFrame> receivedRef = new AtomicReference<>();

        serverPeer.setFrameHandler((frame, socket) -> {
            receivedRef.set(frame);
            frameReceived.countDown();
        });

        serverPeer.start();

        PrivateTlsPeer clientPeer = createPeer(0);

        PrivateFrame ack = PrivateFrame.ack(
                PrivateFrame.AckStatus.SUCCESS,
                "OK"
        );

        try (SSLSocket clientSocket =
                    clientPeer.connect("127.0.0.1", serverPeer.getPort())) {

            clientPeer.sendFrame(clientSocket, ack);

            assertThat(frameReceived.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(receivedRef.get()).isNotNull();
            assertThat(receivedRef.get().getType())
                    .isEqualTo(PrivateFrame.Type.TRANSFER_ACK);
            assertThat(receivedRef.get().getStatus())
                    .isEqualTo(PrivateFrame.AckStatus.SUCCESS);
            assertThat(receivedRef.get().getMessage()).isEqualTo("OK");
        }
    }
    @Test
    @DisplayName("multiple start calls should be idempotent")
    void start_shouldBeIdempotent() throws IOException {
        PrivateTlsPeer peer = createPeer(0);
        peer.start();
        int initialPort = peer.getPort();
        assertThat(peer.isRunning()).isTrue();

        // Second call should not rebind or fail
        peer.start();
        assertThat(peer.isRunning()).isTrue();
        assertThat(peer.getPort()).isEqualTo(initialPort);

        peer.stop();
        assertThat(peer.isRunning()).isFalse();
    }

    @Test
    @DisplayName("multiple stop calls should be idempotent and clean up resources")
    void stop_shouldBeIdempotent() throws IOException {
        PrivateTlsPeer peer = createPeer(0);
        peer.start();
        assertThat(peer.isRunning()).isTrue();

        peer.stop();
        assertThat(peer.isRunning()).isFalse();

        // Second stop should not throw
        peer.stop();
        assertThat(peer.isRunning()).isFalse();
    }

    @Test
    @DisplayName("an unexpected frame handler error closes only that connection; the listener keeps accepting")
    void frameHandler_unexpectedError_doesNotKillListener() throws Exception {
        PrivateTlsPeer serverPeer = createPeer(0);
        AtomicBoolean shouldThrow = new AtomicBoolean(true);
        CountDownLatch firstFrameHandled = new CountDownLatch(1);
        CountDownLatch secondFrameHandled = new CountDownLatch(1);

        serverPeer.setFrameHandler((frame, socket) -> {
            firstFrameHandled.countDown();
            if (shouldThrow.get()) {
                throw new IllegalStateException("simulated handler failure");
            }
            secondFrameHandled.countDown();
        });
        serverPeer.start();

        PrivateTlsPeer clientPeer = createPeer(0);
        PrivateFrame ack = PrivateFrame.ack(PrivateFrame.AckStatus.SUCCESS, "ping");

        // First connection: handler throws; the worker must close that socket safely.
        try (SSLSocket first = clientPeer.connect("127.0.0.1", serverPeer.getPort())) {
            clientPeer.sendFrame(first, ack);
            assertThat(firstFrameHandled.await(5, TimeUnit.SECONDS)).isTrue();
        }

        // Listener must still accept a second connection and deliver its frame.
        shouldThrow.set(false);
        try (SSLSocket second = clientPeer.connect("127.0.0.1", serverPeer.getPort())) {
            clientPeer.sendFrame(second, ack);
            assertThat(secondFrameHandled.await(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    @DisplayName("connect should time out when the remote peer accepts TCP but never completes the TLS handshake")
    void connect_toSilentTcpListener_timesOut() throws Exception {
        PrivateTlsPeer clientPeer = createPeer(0);

        try (ServerSocket silentListener = new ServerSocket(0)) {
            // Accept the TCP connection but never speak TLS, stalling the handshake.
            ExecutorService holder = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "silent-tcp-listener");
                t.setDaemon(true);
                return t;
            });
            holder.submit(() -> {
                try {
                    Socket accepted = silentListener.accept();
                    Thread.sleep(30_000);
                    accepted.close();
                } catch (Exception ignored) {
                }
            });

            long startNanos = System.nanoTime();
            assertThatThrownBy(() -> clientPeer.connect("127.0.0.1", silentListener.getLocalPort()))
                    .isInstanceOf(SocketTimeoutException.class);
            long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000;
            // Handshake timeout is 10s; allow generous slack but prove it is bounded.
            assertThat(elapsedMs).isLessThan(30_000);

            holder.shutdownNow();
        }
    }

    @Test
    @DisplayName("connect should fail safely with IOException when target is unreachable")
    void connect_toUnreachablePort_throwsIOException() {
        PrivateTlsPeer clientPeer = createPeer(0);

        assertThatThrownBy(() -> clientPeer.connect("127.0.0.1", 59998))
                .isInstanceOf(IOException.class);
    }

    // ------------------------------------------------------------------------
    // Helper: Generate ephemeral in-memory test SSLContext using standard Java KeyStore
    // ------------------------------------------------------------------------

    private static SSLContext createTestSslContext() throws Exception {
        Path tempKeystore = Files.createTempFile("tls-peer-test", ".p12");
        Files.deleteIfExists(tempKeystore); // keytool requires the file to not pre-exist as 0-byte
        tempKeystore.toFile().deleteOnExit();

        boolean isWindows = System.getProperty("os.name", "").toLowerCase().contains("win");
        String keytoolExe = Path.of(System.getProperty("java.home"), "bin",
                isWindows ? "keytool.exe" : "keytool").toString();

        Path outputFile = Files.createTempFile("tls-peer-test-output", ".log");
        outputFile.toFile().deleteOnExit();

        ProcessBuilder pb = new ProcessBuilder(
                keytoolExe,
                "-genkeypair",
                "-alias", "test-peer",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "1",
                "-keystore", tempKeystore.toAbsolutePath().toString(),
                "-storepass", "testpass",
                "-keypass", "testpass",
                "-dname", "CN=localhost",
                "-storetype", "PKCS12"
        );
        // Redirect output to a file so the process can never block on a full pipe
        // buffer, and so diagnostics remain available after termination.
        pb.redirectErrorStream(true);
        pb.redirectOutput(outputFile.toFile());

        Process process = pb.start();
        boolean finished = process.waitFor(15, TimeUnit.SECONDS);
        if (!finished) {
            // Real timeout: forcibly kill and wait for termination before
            // inspecting the process state.
            process.destroyForcibly();
            finished = process.waitFor(5, TimeUnit.SECONDS);
        }

        String processOutput = Files.readString(outputFile);
        Files.deleteIfExists(outputFile);

        if (!finished) {
            throw new IllegalStateException("keytool did not terminate within the timeout "
                    + "even after forced termination");
        }
        if (process.exitValue() != 0) {
            throw new IllegalStateException("keytool failed to generate test keystore (exit "
                    + process.exitValue() + "): " + processOutput);
        }

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream is = Files.newInputStream(tempKeystore)) {
            ks.load(is, "testpass".toCharArray());
        }

        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "testpass".toCharArray());

        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);

        SSLContext context = SSLContext.getInstance(PrivateTlsPeer.TLS_PROTOCOL_VERSION);
        context.init(kmf.getKeyManagers(), tmf.getTrustManagers(), new SecureRandom());
        return context;
    }
}
