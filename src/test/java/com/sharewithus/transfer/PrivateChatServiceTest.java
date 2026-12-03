package com.sharewithus.transfer;

import com.sharewithus.config.AppProperties;
import com.sharewithus.crypto.CryptoHelper;
import com.sharewithus.crypto.TlsKeyStoreManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.crypto.SecretKey;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit and loopback TLS integration tests for {@link PrivateChatService}.
 *
 * Uses a single self-signed test keystore (via {@link TlsKeyStoreManager}) whose
 * certificate is trusted by the test {@link SSLContext} on both ends, so the
 * TLS 1.3 handshake succeeds on loopback. No production trust policy is implied.
 *
 * NOTE: {@link #TEST_KEY_PLACEHOLDER} is an explicitly test-only placeholder for
 * the required-but-unspecified {@code encryptedSessionKey} field. It is never a
 * real session key and must not be used by production code.
 */
class PrivateChatServiceTest {

    private static final byte[] TEST_KEY_PLACEHOLDER =
            "test-only-placeholder-not-a-real-session-key".getBytes(StandardCharsets.UTF_8);
    private static final byte[] TEST_IV = new byte[PrivateFrame.GCM_IV_LENGTH]; // zeroed IV, test only
    private static final String TEST_SHA256 = "0".repeat(64);
    private static final byte[] CHUNK_PAYLOAD = new byte[]{0x01, 0x02, 0x03}; // 3 bytes

    @TempDir
    Path tempDir;

    private AppProperties appProperties;
    private PrivateFrameCodec codec;
    private SSLContext testSslContext;
    private final List<PrivateChatService> services = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        appProperties = new AppProperties();
        codec = new PrivateFrameCodec(appProperties);
        testSslContext = createTrustedTestContext();
    }

    @AfterEach
    void tearDown() {
        for (PrivateChatService service : services) {
            service.stop();
        }
        services.clear();
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private SSLContext createTrustedTestContext() throws Exception {
        char[] password = "test-only-password".toCharArray();
        TlsKeyStoreManager manager = new TlsKeyStoreManager(tempDir.resolve("svc-test.p12"), password);
        KeyStore ks = manager.loadOrCreateKeyStore();

        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, password);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);

        SSLContext ctx = SSLContext.getInstance(PrivateTlsPeer.TLS_PROTOCOL_VERSION);
        ctx.init(kmf.getKeyManagers(), tmf.getTrustManagers(), new SecureRandom());
        return ctx;
    }

    private PrivateChatService newService() throws IOException {
        return newService(codec);
    }

    private PrivateChatService newService(PrivateFrameCodec peerCodec) throws IOException {
        PrivateTlsPeer peer = new PrivateTlsPeer(0, peerCodec, testSslContext);
        PrivateChatService service = new PrivateChatService(peer, appProperties);
        services.add(service);
        installTestTrustApproval(service);
        service.start();
        return service;
    }

    private static void installTestTrustApproval(PrivateChatService service) {
        service.setStatusListener(new PrivateChatService.StatusListener() {
            @Override
            public java.util.concurrent.CompletableFuture<Boolean> requestPeerTrust(
                    String claimedUserId, String fingerprint, String previousFingerprint) {
                return java.util.concurrent.CompletableFuture.completedFuture(true);
            }
        });
    }

    private static PrivateFrame textInit(String senderId, long sizeBytes) {
        return PrivateFrame.init(PrivateFrame.TransferType.TEXT, senderId, null,
                sizeBytes, TEST_SHA256, TEST_KEY_PLACEHOLDER);
    }

    private static PrivateFrame dataChunk(int seq) {
        return PrivateFrame.chunk(seq, TEST_IV, CHUNK_PAYLOAD);
    }

    /**
     * Sends a frame bypassing {@link PrivateChatService#sendFrame} so tests can
     * exercise receiver-side validation of sequences the service would reject
     * client-side.
     */
    private void sendRaw(SSLSocket socket, PrivateFrame frame) throws IOException {
        sendRaw(socket, frame, codec);
    }

    private void sendRaw(SSLSocket socket, PrivateFrame frame, PrivateFrameCodec wireCodec)
            throws IOException {
        OutputStream out = socket.getOutputStream();
        wireCodec.encode(frame, out);
        out.flush();
    }

    private static final class RecordingListener implements PrivateChatService.Listener {
        final CountDownLatch initLatch = new CountDownLatch(1);
        final CountDownLatch chunkLatch = new CountDownLatch(1);
        final CountDownLatch ackLatch = new CountDownLatch(1);
        final CountDownLatch completeLatch = new CountDownLatch(1);
        final CountDownLatch errorLatch = new CountDownLatch(1);
        final CountDownLatch openedLatch = new CountDownLatch(1);
        final CountDownLatch closedLatch = new CountDownLatch(1);
        final CountDownLatch receivedFileLatch = new CountDownLatch(1);
        final List<PrivateFrame> inits = new CopyOnWriteArrayList<>();
        final List<PrivateFrame> chunks = new CopyOnWriteArrayList<>();
        final List<PrivateFrame> acks = new CopyOnWriteArrayList<>();
        final AtomicInteger completeCount = new AtomicInteger();
        final AtomicInteger chunkCount = new AtomicInteger();
        final AtomicInteger receivedFileCount = new AtomicInteger();
        final AtomicLong lastTotalBytes = new AtomicLong(-1);
        final AtomicReference<SSLSocket> lastSocket = new AtomicReference<>();
        final AtomicReference<String> lastError = new AtomicReference<>();
        final AtomicReference<Path> receivedFilePath = new AtomicReference<>();
        final AtomicReference<PrivateFrame> receivedFileInit = new AtomicReference<>();
        final AtomicReference<String> receivedTransferId = new AtomicReference<>();
        final AtomicInteger completeCountAtFileCallback = new AtomicInteger();

        @Override public void onConnectionOpened(SSLSocket socket) {
            lastSocket.set(socket);
            openedLatch.countDown();
        }
        @Override public void onConnectionClosed(SSLSocket socket) {
            closedLatch.countDown();
        }
        @Override public void onTransferInit(SSLSocket socket, PrivateFrame frame) {
            lastSocket.set(socket);
            inits.add(frame);
            initLatch.countDown();
        }
        @Override public void onDataChunk(SSLSocket socket, PrivateFrame frame) {
            chunkCount.incrementAndGet();
            chunks.add(frame);
            chunkLatch.countDown();
        }
        @Override public void onTransferAck(SSLSocket socket, PrivateFrame frame) {
            acks.add(frame);
            ackLatch.countDown();
        }
        @Override public void onTransferComplete(SSLSocket socket, PrivateFrame initFrame, long totalBytes) {
            completeCount.incrementAndGet();
            lastTotalBytes.set(totalBytes);
            completeLatch.countDown();
        }
        @Override public void onPrivateFileReceived(SSLSocket socket, PrivateFrame initFrame,
                                                    Path publishedPath, String transferId) {
            receivedFileInit.set(initFrame);
            receivedFilePath.set(publishedPath);
            receivedTransferId.set(transferId);
            completeCountAtFileCallback.set(completeCount.get());
            receivedFileCount.incrementAndGet();
            receivedFileLatch.countDown();
        }
        @Override public void onProtocolError(SSLSocket socket, String reason) {
            lastError.set(reason);
            errorLatch.countDown();
        }
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
    }

    private static void awaitChunkCount(RecordingListener listener, int expected)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (listener.chunkCount.get() < expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(listener.chunkCount.get()).isEqualTo(expected);
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    @Test
    @DisplayName("start/stop should be idempotent and reflect running state")
    void lifecycle_isIdempotent() throws Exception {
        PrivateChatService service = newService();
        assertThat(service.isRunning()).isTrue();
        assertThat(service.getPort()).isGreaterThan(0);

        service.start(); // second start is a no-op
        assertThat(service.isRunning()).isTrue();

        service.stop();
        assertThat(service.isRunning()).isFalse();
        service.stop(); // second stop is a no-op
        assertThat(service.isRunning()).isFalse();
    }

    @Test
    @DisplayName("connectToPeer should fail when the service is not running")
    void connectToPeer_requiresRunningService() throws Exception {
        PrivateTlsPeer peer = new PrivateTlsPeer(0, codec, testSslContext);
        PrivateChatService service = new PrivateChatService(peer, appProperties);
        services.add(service);

        assertThatThrownBy(() -> service.connectToPeer("127.0.0.1", 1))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("service should survive stop followed by restart and accept new connections")
    void lifecycle_restartAfterStop() throws Exception {
        PrivateChatService service = newService();
        int firstPort = service.getPort();
        service.stop();
        assertThat(service.isRunning()).isFalse();

        service.start();
        assertThat(service.isRunning()).isTrue();
        assertThat(service.getPort()).isGreaterThan(0);
        assertThat(service.getPort()).isNotEqualTo(firstPort);
    }

    // ------------------------------------------------------------------
    // Outbound connection + inbound dispatch (loopback TLS)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("connectToPeer should open a TLS connection, fire onConnectionOpened, and dispatch TRANSFER_INIT inbound")
    void connectAndDispatch_transferInit() throws Exception {
        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);

        PrivateChatService sender = newService();
        RecordingListener senderListener = new RecordingListener();
        sender.setListener(senderListener);

        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());

        await(senderListener.openedLatch);

        sender.sendFrame(socket, textInit("alice", 11L));

        await(receiverListener.initLatch);
        assertThat(receiverListener.inits).hasSize(1);
        assertThat(receiverListener.inits.get(0).getSenderId()).isEqualTo("alice");
        assertThat(receiverListener.inits.get(0).getTransferType())
                .isEqualTo(PrivateFrame.TransferType.TEXT);
    }

    @Test
    @DisplayName("DATA_CHUNK sequence numbers must be contiguous from zero")
    void dataChunk_sequenceValidation() throws Exception {
        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);

        PrivateChatService sender = newService();
        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());

        sender.sendFrame(socket, textInit("bob", 3L));
        await(receiverListener.initLatch);

        sender.sendFrame(socket, dataChunk(0));
        await(receiverListener.chunkLatch);

        // Out-of-order sequence must trigger a protocol error and close the connection.
        // Bypass sendFrame: client-side outbound sequence enforcement would reject seq 2.
        sendRaw(socket, dataChunk(2));
        await(receiverListener.errorLatch);
        assertThat(receiverListener.lastError.get()).contains("sequence");
    }

    @Test
    @DisplayName("DATA_CHUNK without a preceding TRANSFER_INIT is rejected")
    void dataChunk_withoutInit_rejected() throws Exception {
        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);

        PrivateChatService sender = newService();
        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());

        // sendFrame now rejects outbound DATA_CHUNK without an active transfer
        // client-side; use the raw codec bypass to exercise receiver validation.
        sendRaw(socket, dataChunk(0));
        await(receiverListener.errorLatch);
        assertThat(receiverListener.lastError.get()).contains("TRANSFER_INIT");
    }

    @Test
    @DisplayName("sendFrame rejects DATA_CHUNK when no outbound transfer is active")
    void dataChunk_withoutOutboundInit_rejectedClientSide() throws Exception {
        PrivateChatService sender = newService();
        PrivateChatService receiver = newService();
        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());

        assertThatThrownBy(() -> sender.sendFrame(socket, dataChunk(0)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("active outbound transfer");
    }

    @Test
    @DisplayName("second TRANSFER_INIT on the same connection is rejected client-side (one transfer per connection)")
    void secondTransferInit_rejected() throws Exception {
        PrivateChatService receiver = newService();
        PrivateChatService sender = newService();
        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());

        sender.sendFrame(socket, textInit("carol", 3L));
        assertThat(sender.hasPendingOutboundTransfer(socket)).isTrue();

        assertThatThrownBy(() -> sender.sendFrame(socket, textInit("carol", 3L)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("active transfer");
    }

    @Test
    @DisplayName("receiver also rejects a second TRANSFER_INIT arriving on an active connection")
    void secondTransferInit_rejectedByReceiver() throws Exception {
        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);

        PrivateChatService sender = newService();
        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());

        // First INIT via raw send so the sender's own tracking is not engaged;
        // the receiver must still enforce one-transfer-per-connection.
        sendRaw(socket, textInit("carol", 3L));
        await(receiverListener.initLatch);

        sendRaw(socket, textInit("carol", 3L));
        await(receiverListener.errorLatch);
        assertThat(receiverListener.lastError.get()).contains("TRANSFER_INIT");
    }

    @Test
    @DisplayName("oversize FILE TRANSFER_INIT is rejected on both send and receive; TEXT is unrestricted")
    void transferInit_oversizeRejected() throws Exception {
        appProperties.getFiles().setMaxSizeBytes(Long.MAX_VALUE);
        // Receiver uses an uncapped codec so the oversize FILE frame reaches
        // service dispatch (the standard codec enforces the limit at decode).
        PrivateFrameCodec uncappedCodec = new PrivateFrameCodec(Long.MAX_VALUE);
        PrivateChatService receiver = newService(uncappedCodec);
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);

        PrivateChatService sender = newService();
        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());

        long tooBig = PrivateFileTransfer.MAX_FILE_SIZE_BYTES + 1;
        PrivateFrame bigFileInit = PrivateFrame.init(PrivateFrame.TransferType.FILE,
                "dave", "big.bin", tooBig, TEST_SHA256, TEST_KEY_PLACEHOLDER);

        // Client-side guard: sendFrame rejects oversize FILE INIT before the wire.
        assertThatThrownBy(() -> sender.sendFrame(socket, bigFileInit))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exceeds");

        // Receiver-side guard: raw oversize FILE INIT via the uncapped codec.
        // NOTE: the protocol error closes this connection, so the TEXT check
        // below uses a fresh socket.
        sendRaw(socket, bigFileInit, uncappedCodec);
        await(receiverListener.errorLatch);
        assertThat(receiverListener.lastError.get()).contains("exceeds");

        // TEXT messages are not subject to the file-size limit (fresh connection).
        SSLSocket socket2 = sender.connectToPeer("127.0.0.1", receiver.getPort());
        sender.sendFrame(socket2, textInit("dave", tooBig));
        await(receiverListener.initLatch);
        assertThat(receiverListener.inits.get(0).getSenderId()).isEqualTo("dave");
    }

    // ------------------------------------------------------------------
    // ACK routing, completion tracking, byte counts
    // ------------------------------------------------------------------

    @Test
    @DisplayName("outbound TRANSFER_INIT followed by TRANSFER_ACK completes the transfer exactly once")
    void outboundTransfer_ackCompletesOnce() throws Exception {
        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);

        PrivateChatService sender = newService();
        RecordingListener senderListener = new RecordingListener();
        sender.setListener(senderListener);

        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());
        sender.sendFrame(socket, textInit("erin", 3L));
        sender.sendFrame(socket, dataChunk(0));
        assertThat(sender.hasPendingOutboundTransfer(socket)).isTrue();

        await(receiverListener.initLatch);
        await(receiverListener.chunkLatch);

        // Receiver ACKs; sender's outbound transfer must complete.
        receiver.sendTransferAck(receiverListener.lastSocket.get(),
                PrivateFrame.AckStatus.SUCCESS, "OK");

        await(senderListener.completeLatch);
        await(senderListener.ackLatch);
        assertThat(senderListener.completeCount.get()).isEqualTo(1);
        // One DATA_CHUNK of 3 encrypted payload bytes was sent.
        assertThat(senderListener.lastTotalBytes.get()).isEqualTo(CHUNK_PAYLOAD.length);
        assertThat(sender.hasPendingOutboundTransfer(socket)).isFalse();

        // A duplicate ACK must not fire onTransferComplete again.
        SSLSocket receiverSideSocket = receiverListener.lastSocket.get();
        receiver.sendFrame(receiverSideSocket, PrivateFrame.ack(PrivateFrame.AckStatus.SUCCESS, "dup"));
        await(senderListener.ackLatch); // second ACK still delivered as an event
        // Give the reader thread a moment; completion count must remain 1.
        Thread.sleep(300);
        assertThat(senderListener.completeCount.get()).isEqualTo(1);
        assertThat(senderListener.acks).hasSize(2);
    }

    @Test
    @DisplayName("sendTransferAck reports the preserved encrypted byte count exactly once")
    void sendTransferAck_preservesByteCount() throws Exception {
        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);

        PrivateChatService sender = newService();
        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());

        sendRaw(socket, textInit("frank", 6L));
        sendRaw(socket, dataChunk(0));
        sendRaw(socket, dataChunk(1));

        await(receiverListener.initLatch);
        awaitChunkCount(receiverListener, 2);

        SSLSocket inbound = receiverListener.lastSocket.get();
        receiver.sendTransferAck(inbound, PrivateFrame.AckStatus.SUCCESS, "OK");

        await(receiverListener.completeLatch);
        assertThat(receiverListener.completeCount.get()).isEqualTo(1);
        // Two chunks x 3 encrypted payload bytes each = 6 (ciphertext bytes, not plaintext).
        assertThat(receiverListener.lastTotalBytes.get()).isEqualTo(2L * CHUNK_PAYLOAD.length);

        // Second ACK send completes nothing further.
        receiver.sendTransferAck(inbound, PrivateFrame.AckStatus.SUCCESS, "again");
        Thread.sleep(300);
        assertThat(receiverListener.completeCount.get()).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    // Concurrency, cleanup, failure handling
    // ------------------------------------------------------------------

    @Test
    @DisplayName("two simultaneous outbound connections should dispatch frames to the correct connection state")
    void concurrentConnections_isolated() throws Exception {
        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);

        PrivateChatService sender = newService();

        SSLSocket s1 = sender.connectToPeer("127.0.0.1", receiver.getPort());
        SSLSocket s2 = sender.connectToPeer("127.0.0.1", receiver.getPort());

        sender.sendFrame(s1, textInit("user-one", 3L));
        sender.sendFrame(s2, textInit("user-two", 3L));

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (receiverListener.inits.size() < 2 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(receiverListener.inits).hasSize(2);
        assertThat(receiverListener.inits.stream().map(PrivateFrame::getSenderId))
                .containsExactlyInAnyOrder("user-one", "user-two");
    }

    @Test
    @DisplayName("outbound reader thread should exit and clean up state when the socket closes")
    void outboundReader_cleanupOnClose() throws Exception {
        PrivateChatService receiver = newService();
        PrivateChatService sender = newService();
        RecordingListener senderListener = new RecordingListener();
        sender.setListener(senderListener);

        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());
        await(senderListener.openedLatch);
        assertThat(sender.activeConnectionCount()).isEqualTo(1);

        socket.close();

        await(senderListener.closedLatch);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (sender.activeConnectionCount() != 0 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(sender.activeConnectionCount()).isEqualTo(0);
    }

    @Test
    @DisplayName("accepted inbound connection state is removed after an interrupted transfer")
    void inboundConnection_cleanupOnInterruptedTransfer() throws Exception {
        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);
        PrivateChatService sender = newService();
        SSLSocket outbound = sender.connectToPeer("127.0.0.1", receiver.getPort());
        await(receiverListener.openedLatch);

        PrivateFrame init = PrivateFrame.init(PrivateFrame.TransferType.FILE, "alice",
                "interrupted.bin", 12L, TEST_SHA256, TEST_KEY_PLACEHOLDER);
        sender.sendFrame(outbound, init);
        await(receiverListener.initLatch);
        SSLSocket inbound = receiverListener.lastSocket.get();
        assertThat(receiver.activeConnectionCount()).isEqualTo(1);
        assertThat(receiver.hasPendingInboundTransfer(inbound)).isTrue();

        outbound.close();
        await(receiverListener.closedLatch);

        assertThat(receiver.activeConnectionCount()).isZero();
        assertThat(receiver.hasPendingInboundTransfer(inbound)).isFalse();
        assertThat(receiverListener.receivedFileCount.get()).isZero();
    }

    @Test
    @DisplayName("malformed frame closes and removes accepted inbound connection state")
    void inboundConnection_cleanupOnMalformedFrame() throws Exception {
        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);
        PrivateChatService sender = newService();
        SSLSocket outbound = sender.connectToPeer("127.0.0.1", receiver.getPort());
        await(receiverListener.openedLatch);

        outbound.getOutputStream().write(new byte[]{0, 0, 0, 0});
        outbound.getOutputStream().flush();
        await(receiverListener.closedLatch);

        assertThat(receiver.activeConnectionCount()).isZero();
        assertThat(receiverListener.initLatch.getCount()).isEqualTo(1);
        assertThat(receiverListener.receivedFileCount.get()).isZero();
    }

    @Test
    @DisplayName("inbound transfer timeout removes accepted connection and pending state")
    void inboundConnection_timeoutClearsPendingTransfer() throws Exception {
        appProperties.getSecurity().setTransferTimeoutMs(250);
        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);
        PrivateChatService sender = newService();
        SSLSocket outbound = sender.connectToPeer("127.0.0.1", receiver.getPort());
        await(receiverListener.openedLatch);
        sender.sendFrame(outbound, PrivateFrame.init(PrivateFrame.TransferType.FILE, "alice",
                "timeout.bin", 8L, TEST_SHA256, TEST_KEY_PLACEHOLDER));
        await(receiverListener.initLatch);
        SSLSocket inbound = receiverListener.lastSocket.get();
        assertThat(receiver.hasPendingInboundTransfer(inbound)).isTrue();

        await(receiverListener.closedLatch);

        assertThat(receiver.activeConnectionCount()).isZero();
        assertThat(receiver.hasPendingInboundTransfer(inbound)).isFalse();
        assertThat(receiverListener.receivedFileCount.get()).isZero();
    }

    @Test
    @DisplayName("stop should close outbound sockets and terminate reader threads")
    void stop_closesOutboundConnections() throws Exception {
        PrivateChatService receiver = newService();
        PrivateChatService sender = newService();
        RecordingListener senderListener = new RecordingListener();
        sender.setListener(senderListener);

        sender.connectToPeer("127.0.0.1", receiver.getPort());
        await(senderListener.openedLatch);

        sender.stop();

        await(senderListener.closedLatch);
        assertThat(sender.isRunning()).isFalse();
        assertThat(sender.activeConnectionCount()).isEqualTo(0);
    }

    @Test
    @DisplayName("failed TRANSFER_INIT send must roll back pending outbound transfer state")
    void sendFailure_rollsBackTransferState() throws Exception {
        PrivateChatService receiver = newService();
        PrivateChatService sender = newService();

        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());

        // A malformed SHA-256 passes PrivateFrame.init() but fails codec.encode()
        // inside peer.sendFrame, deterministically exercising the rollback path
        // while the socket and reader thread remain healthy.
        PrivateFrame badInit = PrivateFrame.init(PrivateFrame.TransferType.TEXT, "gina",
                null, 3L, "not-a-valid-sha256", TEST_KEY_PLACEHOLDER);

        assertThatThrownBy(() -> sender.sendFrame(socket, badInit))
                .isInstanceOf(IOException.class);

        // Pending outbound transfer must have been rolled back.
        assertThat(sender.hasPendingOutboundTransfer(socket)).isFalse();

        // The connection still works: a valid INIT is accepted afterwards.
        sender.sendFrame(socket, textInit("gina", 3L));
        assertThat(sender.hasPendingOutboundTransfer(socket)).isTrue();
    }

    @Test
    @DisplayName("outbound DATA_CHUNK with non-contiguous sequence is rejected client-side")
    void outboundChunk_sequenceEnforced() throws Exception {
        PrivateChatService receiver = newService();
        PrivateChatService sender = newService();

        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());
        sender.sendFrame(socket, textInit("henry", 6L));

        // seq 1 without seq 0 must be rejected before hitting the wire.
        assertThatThrownBy(() -> sender.sendFrame(socket, dataChunk(1)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sequence");

        // Transfer is still pending; the correct next sequence still works.
        sender.sendFrame(socket, dataChunk(0));
        assertThat(sender.hasPendingOutboundTransfer(socket)).isTrue();
    }

    @Test
    @DisplayName("concurrent TRANSFER_INIT and DATA_CHUNK sends preserve wire order (INIT always first)")
    void concurrentInitAndChunk_preserveWireOrder() throws Exception {
        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);

        PrivateChatService sender = newService();
        int iterations = 15;

        for (int i = 0; i < iterations; i++) {
            SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());
            PrivateFrame init = textInit("racer-" + i, 3L);
            PrivateFrame chunk = dataChunk(0);

            // Fresh gate per iteration: both senders start simultaneously.
            CountDownLatch gate = new CountDownLatch(1);
            List<Throwable> failures = new CopyOnWriteArrayList<>();

            Thread initThread = new Thread(() -> {
                try {
                    gate.await();
                    sender.sendFrame(socket, init);
                } catch (Throwable t) {
                    failures.add(t);
                }
            }, "init-sender-" + i);
            Thread chunkThread = new Thread(() -> {
                try {
                    gate.await();
                    // Wait until the INIT is registered as the outbound
                    // transfer, then race the writeLock release: the chunk
                    // cannot be validated before the INIT state exists, but
                    // both writers still compete for the socket write.
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (!sender.hasPendingOutboundTransfer(socket)
                            && System.nanoTime() < deadline) {
                        Thread.sleep(1);
                    }
                    sender.sendFrame(socket, chunk);
                } catch (Throwable t) {
                    failures.add(t);
                }
            }, "chunk-sender-" + i);

            initThread.start();
            chunkThread.start();
            gate.countDown();
            initThread.join(5000);
            chunkThread.join(5000);

            assertThat(initThread.isAlive()).isFalse();
            assertThat(chunkThread.isAlive()).isFalse();
            assertThat(failures).as("iteration %d thread failures", i).isEmpty();
        }

        // Every INIT and every chunk must arrive; a chunk that overtook its
        // INIT would have triggered a receiver-side protocol error.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while ((receiverListener.inits.size() < iterations
                || receiverListener.chunkCount.get() < iterations)
                && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(receiverListener.inits).hasSize(iterations);
        assertThat(receiverListener.chunkCount.get()).isEqualTo(iterations);
        assertThat(receiverListener.lastError.get()).isNull();
    }

    @Test
    @DisplayName("connectToPeer racing with stop must not leak connections or reader threads")
    void connectToPeer_racingWithStop() throws Exception {
        for (int i = 0; i < 10; i++) {
            PrivateChatService receiver = newService();
            PrivateChatService sender = newService();
            RecordingListener senderListener = new RecordingListener();
            sender.setListener(senderListener);

            AtomicReference<Throwable> connectError = new AtomicReference<>();
            Thread connector = new Thread(() -> {
                try {
                    sender.connectToPeer("127.0.0.1", receiver.getPort());
                } catch (Throwable t) {
                    connectError.set(t);
                }
            });
            connector.start();
            sender.stop();
            connector.join(5000);

            assertThat(connector.isAlive()).isFalse();
            assertThat(sender.isRunning()).isFalse();
            // Whether connect won or lost the race, no state may remain.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (sender.activeConnectionCount() != 0 && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(sender.activeConnectionCount()).isEqualTo(0);
            if (connectError.get() != null) {
                assertThat(connectError.get())
                        .isInstanceOfAny(IOException.class, IllegalStateException.class);
            }
        }
    }

    @Test
    @DisplayName("inbound frame arriving immediately at startup is dispatched, not discarded")
    void startup_race_inboundFrameNotLost() throws Exception {
        // Repeatedly race a connect+INIT against receiver.start(); the running
        // flag is set before the peer binds, so no frame may be dropped.
        for (int i = 0; i < 10; i++) {
            PrivateChatService receiver = new PrivateChatService(
                    new PrivateTlsPeer(0, codec, testSslContext), appProperties);
            services.add(receiver);
            installTestTrustApproval(receiver);
            RecordingListener receiverListener = new RecordingListener();
            receiver.setListener(receiverListener);

            PrivateChatService sender = newService();
            AtomicReference<SSLSocket> socketRef = new AtomicReference<>();
            Thread racer = new Thread(() -> {
                try {
                    // connectToPeer needs the bound port; retry until start() lands.
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (System.nanoTime() < deadline) {
                        int port = receiver.getPort();
                        if (port > 0) {
                            try {
                                socketRef.set(sender.connectToPeer("127.0.0.1", port));
                                return;
                            } catch (IOException notYet) {
                                // Listener bound but handshake not ready; retry.
                            }
                        }
                        Thread.sleep(5);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            racer.start();
            receiver.start(); // running=true is set before peer.start() binds
            racer.join(15000);
            assertThat(socketRef.get()).isNotNull();

            SSLSocket socket = socketRef.get();
            sender.sendFrame(socket, textInit("startup-" + i, 3L));

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (receiverListener.inits.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(receiverListener.inits).hasSize(1);
        }
    }

    @Test
    @DisplayName("ACK racing the final DATA_CHUNK must not omit its encrypted bytes")
    void ackRacingFinalChunk_preservesByteCount() throws Exception {
        PrivateChatService receiver = newService();
        // Receiver auto-ACKs immediately upon each DATA_CHUNK, maximizing the
        // chance the ACK reaches the sender while the chunk send is in flight.
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(new PrivateChatService.Listener() {
            @Override public void onDataChunk(SSLSocket socket, PrivateFrame frame) {
                receiverListener.onDataChunk(socket, frame);
                try {
                    receiver.sendTransferAck(socket, PrivateFrame.AckStatus.SUCCESS, "OK");
                } catch (IOException ignored) { }
            }
            @Override public void onTransferComplete(SSLSocket s, PrivateFrame f, long b) {
                receiverListener.onTransferComplete(s, f, b);
            }
            @Override public void onTransferInit(SSLSocket s, PrivateFrame f) {
                receiverListener.onTransferInit(s, f);
            }
            @Override public void onTransferAck(SSLSocket s, PrivateFrame f) {
                receiverListener.onTransferAck(s, f);
            }
            @Override public void onProtocolError(SSLSocket s, String r) {
                receiverListener.onProtocolError(s, r);
            }
        });

        PrivateChatService sender = newService();
        RecordingListener senderListener = new RecordingListener();
        sender.setListener(senderListener);

        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());
        sender.sendFrame(socket, textInit("hank", 3L));
        sender.sendFrame(socket, dataChunk(0));

        await(senderListener.completeLatch);
        assertThat(senderListener.lastTotalBytes.get()).isEqualTo(CHUNK_PAYLOAD.length);
        assertThat(senderListener.completeCount.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("a new TRANSFER_INIT immediately after the previous ACK is accepted")
    void initImmediatelyAfterAck_accepted() throws Exception {
        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);

        PrivateChatService sender = newService();
        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());

        sendRaw(socket, textInit("ivan", 3L));
        sendRaw(socket, dataChunk(0));
        await(receiverListener.initLatch);
        awaitChunkCount(receiverListener, 1);

        SSLSocket inbound = receiverListener.lastSocket.get();
        // sendTransferAck clears receivedInit before returning, so the very
        // next INIT on the wire sees clean state.
        receiver.sendTransferAck(inbound, PrivateFrame.AckStatus.SUCCESS, "OK");
        await(receiverListener.completeLatch);

        sendRaw(socket, textInit("ivan-2", 3L));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (receiverListener.inits.size() < 2 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(receiverListener.inits).hasSize(2);
        assertThat(receiverListener.lastError.get()).isNull();
    }

    @Test
    @DisplayName("protocol-error listener can re-enter the service on another connection without deadlock")
    void protocolError_listenerReentryIntoService() throws Exception {
        // Coverage note: this verifies that listener callbacks execute outside
        // internal locks sufficiently for re-entrant service operations on a
        // DIFFERENT connection to complete without deadlock. It does not
        // directly observe the errored socket's state monitor — that is not
        // visible through the public API — but the production refactor
        // guarantees protocolError is invoked after synchronized(state) is
        // released, and the socket is closed in a finally block.
        PrivateChatService receiver = newService();
        PrivateChatService sender = newService();
        RecordingListener senderListener = new RecordingListener();
        sender.setListener(senderListener);

        // Give the receiver its own outbound connection with an active
        // outbound transfer, so the error callback can perform a real
        // re-entrant sendFrame on a *different* socket's state.
        SSLSocket receiverOutbound = receiver.connectToPeer("127.0.0.1", sender.getPort());
        receiver.sendFrame(receiverOutbound, textInit("receiver-side", 3L));

        CountDownLatch reentryDone = new CountDownLatch(1);
        AtomicReference<Throwable> reentryFailure = new AtomicReference<>();
        receiver.setListener(new PrivateChatService.Listener() {
            @Override public void onProtocolError(SSLSocket socket, String reason) {
                try {
                    // Re-entrant service operation from inside the callback:
                    // exercises writeLock + synchronized(state) acquisition
                    // while the errored connection is being torn down.
                    receiver.sendFrame(receiverOutbound, dataChunk(0));
                } catch (Throwable t) {
                    reentryFailure.set(t);
                } finally {
                    reentryDone.countDown();
                }
            }
        });

        SSLSocket badSocket = sender.connectToPeer("127.0.0.1", receiver.getPort());
        sendRaw(badSocket, dataChunk(0)); // no INIT -> protocol error

        // Bounded wait: if the callback deadlocked on a held lock this fails.
        assertThat(reentryDone.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(reentryFailure.get()).isNull();

        // The re-entrant chunk must actually reach the sender.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (senderListener.chunkCount.get() < 1 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(senderListener.chunkCount.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("a throwing onProtocolError listener cannot prevent socket closure")
    void protocolError_throwingListener_stillClosesSocket() throws Exception {
        PrivateChatService receiver = newService();
        PrivateChatService sender = newService();
        RecordingListener senderListener = new RecordingListener();
        sender.setListener(senderListener);

        receiver.setListener(new PrivateChatService.Listener() {
            @Override public void onProtocolError(SSLSocket socket, String reason) {
                throw new RuntimeException("listener failure");
            }
        });

        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());
        assertThat(senderListener.openedLatch.await(5, TimeUnit.SECONDS)).isTrue();

        sendRaw(socket, dataChunk(0)); // protocol error -> listener throws

        // Receiver closed the socket despite the listener exception; the
        // sender's reader observes the close and cleans up.
        assertThat(senderListener.closedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    @DisplayName("inbound frame arriving while start() is still in progress is dispatched")
    void startup_window_inboundFrameDispatched() throws Exception {
        // Deterministic startup-window test: a peer subclass pauses inside
        // start() after super.start() binds the listener, on a second latch
        // the test controls. running is already true at that point, so a frame
        // sent in the window must be dispatched rather than discarded — and we
        // prove dispatch happened BEFORE service.start() returned.
        CountDownLatch listenerBound = new CountDownLatch(1);
        CountDownLatch releaseStart = new CountDownLatch(1);
        PrivateTlsPeer slowPeer = new PrivateTlsPeer(0, codec, testSslContext) {
            @Override
            public synchronized void start() throws IOException {
                super.start();
                listenerBound.countDown();
                try {
                    releaseStart.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        PrivateChatService receiver = new PrivateChatService(slowPeer, appProperties);
        services.add(receiver);
        installTestTrustApproval(receiver);
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);

        PrivateChatService sender = newService();
        AtomicReference<Throwable> connectFailure = new AtomicReference<>();

        Thread starter = new Thread(() -> {
            try {
                receiver.start();
            } catch (IOException e) {
                connectFailure.set(e);
            }
        });
        starter.start();

        try {
            // Wait until the listener is bound (peer.start() already ran), then
            // connect+send while service.start() is still blocked on the latch.
            assertThat(listenerBound.await(5, TimeUnit.SECONDS)).isTrue();
            int port = slowPeer.getPort();
            assertThat(port).isGreaterThan(0);

            SSLSocket socket = sender.connectToPeer("127.0.0.1", port);
            sender.sendFrame(socket, textInit("window", 3L));

            // The INIT must be dispatched while start() is still paused —
            // receiver.start() cannot have returned yet.
            await(receiverListener.initLatch);
            assertThat(receiverListener.inits).hasSize(1);
            assertThat(receiverListener.inits.get(0).getSenderId()).isEqualTo("window");
        } finally {
            // Always release the paused start so no thread is left blocked.
            releaseStart.countDown();
        }

        starter.join(5000);
        assertThat(starter.isAlive()).isFalse();
        assertThat(connectFailure.get()).isNull();
        assertThat(receiver.isRunning()).isTrue();
    }

    @Test
    @DisplayName("TRANSFER_ACK sent via sendFrame uses the same completion path as sendTransferAck")
    void directAckViaSendFrame_completesInboundTransfer() throws Exception {
        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);

        PrivateChatService sender = newService();
        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());

        sendRaw(socket, textInit("kate", 3L));
        sendRaw(socket, dataChunk(0));
        await(receiverListener.initLatch);
        awaitChunkCount(receiverListener, 1);

        SSLSocket inbound = receiverListener.lastSocket.get();
        // Direct ACK through sendFrame must not bypass state cleanup.
        receiver.sendFrame(inbound, PrivateFrame.ack(PrivateFrame.AckStatus.SUCCESS, "OK"));

        await(receiverListener.completeLatch);
        assertThat(receiverListener.completeCount.get()).isEqualTo(1);
        assertThat(receiverListener.lastTotalBytes.get()).isEqualTo(CHUNK_PAYLOAD.length);
        assertThat(receiver.hasPendingInboundTransfer(inbound)).isFalse();

        // A second direct ACK completes nothing further.
        receiver.sendFrame(inbound, PrivateFrame.ack(PrivateFrame.AckStatus.SUCCESS, "dup"));
        Thread.sleep(300);
        assertThat(receiverListener.completeCount.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("sendFrame on an unmanaged socket should be rejected")
    void sendFrame_rejectsUnmanagedSocket() throws Exception {
        PrivateChatService sender = newService();
        PrivateChatService other = newService();

        // A socket managed by a different service instance is unmanaged here.
        SSLSocket foreign = other.connectToPeer("127.0.0.1", sender.getPort());

        assertThatThrownBy(() -> sender.sendFrame(foreign, dataChunk(0)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not managed");
    }

    @Test
    @DisplayName("removeListener clears only the identical listener instance")
    void removeListener_identityChecked() {
        PrivateChatService service = newServiceUnchecked();
        PrivateChatService.Listener first = new PrivateChatService.Listener() { };
        PrivateChatService.Listener second = new PrivateChatService.Listener() { };

        service.setListener(first);
        // Removing a different instance must not clear the registered one.
        assertThat(service.removeListener(second)).isFalse();
        service.setListener(second);
        assertThat(service.removeListener(first)).isFalse();
        assertThat(service.removeListener(second)).isTrue();
        assertThat(service.removeListener(second)).isFalse(); // idempotent
    }

    private PrivateChatService newServiceUnchecked() {
        // newService() throws IOException; tests calling this helper do not
        // perform I/O, so wrap the checked exception.
        try {
            return newService();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------
    // Encrypted chunk integration (PrivateTransferSession + service)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("sendEncryptedChunk encrypts on the wire and decryptChunk round-trips plaintext")
    void encryptedChunk_roundTrip() throws Exception {
        CryptoHelper crypto = new CryptoHelper();
        SecretKey key = crypto.generateAesKey();
        PrivateTransferSession senderSession = new PrivateTransferSession(crypto, key);
        PrivateTransferSession receiverSession = new PrivateTransferSession(crypto, key);

        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);

        PrivateChatService sender = newService();
        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());
        sender.sendFrame(socket, textInit("alice", 100L));

        byte[] plaintext = "secret chunk bytes".getBytes(StandardCharsets.UTF_8);
        sender.sendEncryptedChunk(socket, senderSession, 0, plaintext);

        await(receiverListener.initLatch);
        await(receiverListener.chunkLatch);

        PrivateFrame received = receiverListener.chunks.get(0);
        // Wire carries a fresh 12-byte IV and ciphertext, not plaintext.
        assertThat(received.getIv()).hasSize(12);
        assertThat(received.getEncryptedPayload()).isNotEqualTo(plaintext);
        assertThat(receiver.decryptChunkUnverified(received, receiverSession))
                .isEqualTo(plaintext);
    }

    @Test
    @DisplayName("decryptChunk rejects ciphertext under a wrong session key")
    void encryptedChunk_wrongKeyRejected() throws Exception {
        CryptoHelper crypto = new CryptoHelper();
        PrivateTransferSession senderSession =
                new PrivateTransferSession(crypto, crypto.generateAesKey());
        PrivateTransferSession wrongKeySession =
                new PrivateTransferSession(crypto, crypto.generateAesKey());

        PrivateTransferSession.EncryptedPayload encrypted =
                senderSession.encryptChunk("data".getBytes(StandardCharsets.UTF_8));
        PrivateFrame frame = PrivateFrame.chunk(0, encrypted.iv(), encrypted.ciphertext());

        PrivateChatService service = newServiceUnchecked();
        assertThatThrownBy(() -> service.decryptChunkUnverified(frame, wrongKeySession))
                .isInstanceOf(GeneralSecurityException.class);
    }

    @Test
    @DisplayName("decryptChunk rejects tampered ciphertext (GCM auth failure)")
    void encryptedChunk_tamperedRejected() throws Exception {
        CryptoHelper crypto = new CryptoHelper();
        SecretKey key = crypto.generateAesKey();
        PrivateTransferSession session = new PrivateTransferSession(crypto, key);

        PrivateTransferSession.EncryptedPayload encrypted =
                session.encryptChunk("data".getBytes(StandardCharsets.UTF_8));
        byte[] tampered = encrypted.ciphertext().clone();
        tampered[0] ^= 0x01;
        PrivateFrame frame = PrivateFrame.chunk(0, encrypted.iv(), tampered);

        PrivateChatService service = newServiceUnchecked();
        assertThatThrownBy(() -> service.decryptChunkUnverified(frame, session))
                .isInstanceOf(GeneralSecurityException.class);
    }

    @Test
    @DisplayName("sendEncryptedFile + acceptEncryptedChunk round-trips a file through Reassembler")
    void encryptedFile_roundTrip() throws Exception {
        CryptoHelper crypto = new CryptoHelper();
        SecretKey key = crypto.generateAesKey();
        PrivateTransferSession senderSession = new PrivateTransferSession(crypto, key);
        PrivateTransferSession receiverSession = new PrivateTransferSession(crypto, key);

        byte[] content = new byte[100 * 1024]; // >1 chunk at 48 KB
        new SecureRandom().nextBytes(content);
        Path source = tempDir.resolve("payload.bin");
        java.nio.file.Files.write(source, content);
        String sha = crypto.computeSha256(content);

        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);

        PrivateChatService sender = newService();
        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());

        PrivateFrame init = PrivateFrame.init(PrivateFrame.TransferType.FILE, "alice",
                "payload.bin", content.length, sha, new byte[]{0x01});
        sender.sendEncryptedFileUnverified(socket, senderSession, init, source);

        await(receiverListener.initLatch);
        // Wait until all chunks arrived (3 chunks for 100 KB @ 48 KB).
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (receiverListener.chunkCount.get() < 3 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(receiverListener.chunkCount.get()).isEqualTo(3);

        // Reassemble: decrypt each captured chunk frame into the reassembler.
        PrivateFileTransfer.Reassembler reassembler = PrivateFileTransfer.Reassembler.begin(
                tempDir.resolve("out"), "payload.bin", content.length, sha, 25L * 1024 * 1024);
        for (PrivateFrame chunkFrame : receiverListener.chunks) {
            receiver.acceptEncryptedChunkUnverified(chunkFrame, receiverSession, reassembler);
        }
        Path published = reassembler.complete();
        assertThat(java.nio.file.Files.readAllBytes(published)).isEqualTo(content);
        assertThat(crypto.computeSha256(java.nio.file.Files.readAllBytes(published))).isEqualTo(sha);
    }

    @Test
    @DisplayName("acceptEncryptedChunk rejects a chunk under a wrong session key")
    void acceptEncryptedChunk_wrongKeyRejected() throws Exception {
        CryptoHelper crypto = new CryptoHelper();
        PrivateTransferSession senderSession =
                new PrivateTransferSession(crypto, crypto.generateAesKey());
        PrivateTransferSession wrongKey =
                new PrivateTransferSession(crypto, crypto.generateAesKey());

        PrivateTransferSession.EncryptedPayload encrypted =
                senderSession.encryptChunk(new byte[]{1, 2, 3});
        PrivateFrame frame = PrivateFrame.chunk(0, encrypted.iv(), encrypted.ciphertext());

        PrivateFileTransfer.Reassembler reassembler = PrivateFileTransfer.Reassembler.begin(
                tempDir, "k.bin", 3L, "0".repeat(64), 25L * 1024 * 1024);
        PrivateChatService service = newServiceUnchecked();
        assertThatThrownBy(() -> service.acceptEncryptedChunkUnverified(frame, wrongKey, reassembler))
                .isInstanceOf(GeneralSecurityException.class);
        reassembler.abort();
    }

    // ------------------------------------------------------------------
    // Encrypted text + verified-ACK integration
    // ------------------------------------------------------------------

    @Test
    @DisplayName("sendEncryptedText + decryptTextChunk round-trips over loopback TLS")
    void encryptedText_roundTrip() throws Exception {
        CryptoHelper crypto = new CryptoHelper();
        SecretKey key = crypto.generateAesKey();
        PrivateTransferSession senderSession = new PrivateTransferSession(crypto, key);
        PrivateTransferSession receiverSession = new PrivateTransferSession(crypto, key);

        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);

        PrivateChatService sender = newService();
        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());
        sender.sendEncryptedTextUnverified(socket, senderSession, "alice", "hello private", new byte[]{0x01});

        await(receiverListener.initLatch);
        await(receiverListener.chunkLatch);
        PrivateFrame chunk = receiverListener.chunks.get(0);
        assertThat(chunk.getIv()).hasSize(12);
        assertThat(receiver.decryptTextChunkUnverified(chunk, receiverSession))
                .isEqualTo("hello private");
    }

    @Test
    @DisplayName("completeInboundFile sends SUCCESS ACK only after verified publication")
    void completeInboundFile_successAck() throws Exception {
        CryptoHelper crypto = new CryptoHelper();
        SecretKey key = crypto.generateAesKey();
        PrivateTransferSession senderSession = new PrivateTransferSession(crypto, key);
        PrivateTransferSession receiverSession = new PrivateTransferSession(crypto, key);

        byte[] content = "verified file body".getBytes(StandardCharsets.UTF_8);
        String sha = crypto.computeSha256(content);
        Path source = tempDir.resolve("ack-me.txt");
        java.nio.file.Files.write(source, content);

        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);

        PrivateChatService sender = newService();
        RecordingListener senderListener = new RecordingListener();
        sender.setListener(senderListener);

        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());
        PrivateFrame init = PrivateFrame.init(PrivateFrame.TransferType.FILE, "alice",
                "ack-me.txt", content.length, sha, new byte[]{0x01});
        sender.sendEncryptedFileUnverified(socket, senderSession, init, source);

        await(receiverListener.initLatch);
        await(receiverListener.chunkLatch);
        SSLSocket inbound = receiverListener.lastSocket.get();

        PrivateFileTransfer.Reassembler reassembler = PrivateFileTransfer.Reassembler.begin(
                tempDir.resolve("ack-out"), "ack-me.txt", content.length, sha,
                25L * 1024 * 1024);
        String transferId = reassembler.transferId();
        for (PrivateFrame f : receiverListener.chunks) {
            receiver.acceptEncryptedChunkUnverified(f, receiverSession, reassembler);
        }
        Path published = receiver.completeInboundFileUnverified(inbound, reassembler);
        assertThat(published).isNotNull();
        assertThat(java.nio.file.Files.readAllBytes(published)).isEqualTo(content);

        // Sender receives the SUCCESS ACK and completes its outbound transfer.
        await(senderListener.ackLatch);
        await(senderListener.completeLatch);
        await(receiverListener.receivedFileLatch);
        assertThat(senderListener.completeCount.get()).isEqualTo(1);
        assertThat(receiverListener.receivedFilePath.get()).isEqualTo(published);
        assertThat(receiverListener.receivedFileInit.get().getFileName()).isEqualTo(init.getFileName());
        assertThat(receiverListener.receivedFileInit.get().getSenderId()).isEqualTo(init.getSenderId());
        assertThat(receiverListener.receivedFileInit.get().getFileSizeBytes()).isEqualTo(init.getFileSizeBytes());
        assertThat(receiverListener.receivedFileInit.get().getSha256Hex()).isEqualTo(init.getSha256Hex());
        assertThat(receiverListener.receivedTransferId.get()).isEqualTo(transferId);
        assertThat(receiverListener.completeCountAtFileCallback.get()).isEqualTo(1);
        assertThatThrownBy(() -> receiver.completeInboundFileUnverified(inbound, reassembler))
                .isInstanceOf(IllegalStateException.class);
        assertThat(receiverListener.receivedFileCount.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("completeInboundFile sends FAILED_CHECKSUM ACK on hash mismatch")
    void completeInboundFile_checksumFailureAck() throws Exception {
        CryptoHelper crypto = new CryptoHelper();
        SecretKey key = crypto.generateAesKey();
        PrivateTransferSession senderSession = new PrivateTransferSession(crypto, key);
        PrivateTransferSession receiverSession = new PrivateTransferSession(crypto, key);

        byte[] content = "real content".getBytes(StandardCharsets.UTF_8);
        Path source = tempDir.resolve("bad-ack.bin");
        java.nio.file.Files.write(source, content);
        String wrongSha = crypto.computeSha256("different".getBytes(StandardCharsets.UTF_8));

        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);

        PrivateChatService sender = newService();
        RecordingListener senderListener = new RecordingListener();
        sender.setListener(senderListener);

        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());
        // INIT declares a hash that does not match the actual content.
        PrivateFrame init = PrivateFrame.init(PrivateFrame.TransferType.FILE, "alice",
                "bad-ack.bin", content.length, wrongSha, new byte[]{0x01});
        sender.sendFrame(socket, init);
        PrivateFileTransfer.forEachChunk(source, PrivateFileTransfer.CHUNK_SIZE_BYTES,
                (chunk, sequence, length) ->
                        sender.sendEncryptedChunk(socket, senderSession, sequence, chunk));

        await(receiverListener.initLatch);
        await(receiverListener.chunkLatch);
        SSLSocket inbound = receiverListener.lastSocket.get();

        PrivateFileTransfer.Reassembler reassembler = PrivateFileTransfer.Reassembler.begin(
                tempDir.resolve("bad-out"), "bad-ack.bin", content.length, wrongSha,
                25L * 1024 * 1024);
        for (PrivateFrame f : receiverListener.chunks) {
            receiver.acceptEncryptedChunkUnverified(f, receiverSession, reassembler);
        }
        assertThat(receiver.completeInboundFileUnverified(inbound, reassembler)).isNull();

        await(senderListener.ackLatch);
        assertThat(senderListener.acks.get(0).getStatus())
                .isEqualTo(PrivateFrame.AckStatus.FAILED_CHECKSUM);
        assertThat(receiverListener.receivedFileLatch.getCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("completeInboundFile supports empty files without DATA_CHUNK frames")
    void completeInboundFile_emptyFile() throws Exception {
        CryptoHelper crypto = new CryptoHelper();
        SecretKey key = crypto.generateAesKey();
        PrivateTransferSession session = new PrivateTransferSession(crypto, key);
        Path source = tempDir.resolve("empty-private.bin");
        java.nio.file.Files.createFile(source);
        String emptySha = crypto.computeSha256(new byte[0]);

        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);
        PrivateChatService sender = newService();
        RecordingListener senderListener = new RecordingListener();
        sender.setListener(senderListener);
        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());

        PrivateFrame init = PrivateFrame.init(PrivateFrame.TransferType.FILE, "alice",
                "empty-private.bin", 0, emptySha, TEST_KEY_PLACEHOLDER);
        sender.sendEncryptedFileUnverified(socket, session, init, source);
        await(receiverListener.initLatch);
        assertThat(receiverListener.chunkCount.get()).isZero();

        SSLSocket inbound = receiverListener.lastSocket.get();
        PrivateFileTransfer.Reassembler reassembler = PrivateFileTransfer.Reassembler.begin(
                tempDir.resolve("empty-private-out"), "empty-private.bin", 0, emptySha,
                25L * 1024 * 1024);
        Path published = receiver.completeInboundFileUnverified(inbound, reassembler);
        await(receiverListener.receivedFileLatch);
        await(senderListener.ackLatch);

        assertThat(java.nio.file.Files.size(published)).isZero();
        assertThat(receiverListener.receivedFilePath.get()).isEqualTo(published);
        assertThat(receiverListener.receivedTransferId.get()).isEqualTo(reassembler.transferId());
        assertThat(senderListener.acks.get(0).getStatus()).isEqualTo(PrivateFrame.AckStatus.SUCCESS);
    }

    @Test
    @DisplayName("completeInboundFile rejects reassembler metadata that differs from TRANSFER_INIT")
    void completeInboundFile_rejectsMismatchedMetadata() throws Exception {
        byte[] content = "metadata".getBytes(StandardCharsets.UTF_8);
        String sha = new CryptoHelper().computeSha256(content);
        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);
        PrivateChatService sender = newService();
        RecordingListener senderListener = new RecordingListener();
        sender.setListener(senderListener);
        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());
        PrivateFrame init = PrivateFrame.init(PrivateFrame.TransferType.FILE, "alice",
                "declared.bin", content.length, sha, TEST_KEY_PLACEHOLDER);
        sender.sendFrame(socket, init);

        await(receiverListener.initLatch);
        SSLSocket inbound = receiverListener.lastSocket.get();
        PrivateFileTransfer.Reassembler reassembler = PrivateFileTransfer.Reassembler.begin(
                tempDir.resolve("mismatch-out"), "other.bin", content.length, sha,
                25L * 1024 * 1024);

        assertThat(receiver.completeInboundFileUnverified(inbound, reassembler)).isNull();
        await(senderListener.ackLatch);
        assertThat(senderListener.acks.get(0).getStatus()).isEqualTo(PrivateFrame.AckStatus.FAILED_SECURITY);
        assertThat(receiverListener.receivedFileLatch.getCount()).isEqualTo(1);
        assertThat(java.nio.file.Files.exists(tempDir.resolve("mismatch-out").resolve("other.bin"))).isFalse();
    }

    @Test
    @DisplayName("incomplete inbound file is aborted and never reaches the Saved Area callback")
    void completeInboundFile_incompleteTransferDoesNotPersist() throws Exception {
        byte[] content = "not yet received".getBytes(StandardCharsets.UTF_8);
        String sha = new CryptoHelper().computeSha256(content);
        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);
        PrivateChatService sender = newService();
        RecordingListener senderListener = new RecordingListener();
        sender.setListener(senderListener);
        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());
        PrivateFrame init = PrivateFrame.init(PrivateFrame.TransferType.FILE, "alice",
                "incomplete.bin", content.length, sha, TEST_KEY_PLACEHOLDER);
        sender.sendFrame(socket, init);

        await(receiverListener.initLatch);
        SSLSocket inbound = receiverListener.lastSocket.get();
        Path outputDir = tempDir.resolve("incomplete-out");
        PrivateFileTransfer.Reassembler reassembler = PrivateFileTransfer.Reassembler.begin(
                outputDir, "incomplete.bin", content.length, sha, 25L * 1024 * 1024);

        assertThat(receiver.completeInboundFileUnverified(inbound, reassembler)).isNull();
        await(senderListener.ackLatch);

        assertThat(senderListener.acks.get(0).getStatus()).isEqualTo(PrivateFrame.AckStatus.FAILED_SECURITY);
        assertThat(receiverListener.receivedFileLatch.getCount()).isEqualTo(1);
        try (java.util.stream.Stream<Path> files = java.nio.file.Files.list(outputDir)) {
            assertThat(files).isEmpty();
        }
    }

    @Test
    @DisplayName("duplicate destination failure preserves the existing file and skips Saved Area handoff")
    void completeInboundFile_duplicateDestinationDoesNotPersist() throws Exception {
        CryptoHelper crypto = new CryptoHelper();
        SecretKey key = crypto.generateAesKey();
        PrivateTransferSession senderSession = new PrivateTransferSession(crypto, key);
        PrivateTransferSession receiverSession = new PrivateTransferSession(crypto, key);
        byte[] content = "new content".getBytes(StandardCharsets.UTF_8);
        String sha = crypto.computeSha256(content);
        Path source = tempDir.resolve("duplicate.bin");
        java.nio.file.Files.write(source, content);

        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);
        PrivateChatService sender = newService();
        RecordingListener senderListener = new RecordingListener();
        sender.setListener(senderListener);
        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());
        PrivateFrame init = PrivateFrame.init(PrivateFrame.TransferType.FILE, "alice",
                "duplicate.bin", content.length, sha, TEST_KEY_PLACEHOLDER);
        sender.sendEncryptedFileUnverified(socket, senderSession, init, source);

        await(receiverListener.initLatch);
        await(receiverListener.chunkLatch);
        Path outputDir = tempDir.resolve("duplicate-out");
        java.nio.file.Files.createDirectories(outputDir);
        Path existing = outputDir.resolve("duplicate.bin");
        java.nio.file.Files.writeString(existing, "preexisting");
        PrivateFileTransfer.Reassembler reassembler = PrivateFileTransfer.Reassembler.begin(
                outputDir, "duplicate.bin", content.length, sha, 25L * 1024 * 1024);
        for (PrivateFrame chunk : receiverListener.chunks) {
            receiver.acceptEncryptedChunkUnverified(chunk, receiverSession, reassembler);
        }

        assertThatThrownBy(() -> receiver.completeInboundFileUnverified(
                receiverListener.lastSocket.get(), reassembler))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Refusing to overwrite");
        await(senderListener.ackLatch);

        assertThat(java.nio.file.Files.readString(existing)).isEqualTo("preexisting");
        assertThat(senderListener.acks.get(0).getStatus()).isEqualTo(PrivateFrame.AckStatus.FAILED_SECURITY);
        assertThat(receiverListener.receivedFileLatch.getCount()).isEqualTo(1);
        try (java.util.stream.Stream<Path> files = java.nio.file.Files.list(outputDir)) {
            assertThat(files.count()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("outbound file metadata is measured and rejected before TRANSFER_INIT")
    void outboundFileMetadataMismatchIsRejectedBeforeSending() throws Exception {
        CryptoHelper crypto = new CryptoHelper();
        PrivateTransferSession session =
                new PrivateTransferSession(crypto, crypto.generateAesKey());
        Path source = tempDir.resolve("measured.bin");
        java.nio.file.Files.write(source, "measured".getBytes(StandardCharsets.UTF_8));

        PrivateChatService receiver = newService();
        RecordingListener receiverListener = new RecordingListener();
        receiver.setListener(receiverListener);
        PrivateChatService sender = newService();
        SSLSocket socket = sender.connectToPeer("127.0.0.1", receiver.getPort());
        PrivateFrame mismatchedInit = PrivateFrame.init(PrivateFrame.TransferType.FILE,
                "alice", "measured.bin", 99, crypto.computeSha256(
                        java.nio.file.Files.readAllBytes(source)), TEST_KEY_PLACEHOLDER);

        assertThatThrownBy(() ->
                sender.sendEncryptedFileUnverified(socket, session, mismatchedInit, source))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not match");
        assertThat(sender.hasPendingOutboundTransfer(socket)).isFalse();
        assertThat(receiverListener.initLatch.getCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("low-level payload APIs remain closed without the verified application flow")
    void publicPayloadOperations_failClosed() throws Exception {
        PrivateChatService service = newServiceUnchecked();

        assertThatThrownBy(() -> service.sendEncryptedText(null, null, null, null, null))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("peer identity verification");
        assertThatThrownBy(() -> service.sendEncryptedFile(null, null, null, null))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.decryptChunk(null, null))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.acceptEncryptedChunk(null, null, null))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.completeInboundFile(null, null))
                .isInstanceOf(SecurityException.class);

        assertThat(java.lang.reflect.Modifier.isPublic(
                PrivateChatService.class.getDeclaredMethod(
                        "sendFrame", SSLSocket.class, PrivateFrame.class).getModifiers())).isFalse();
        assertThat(java.lang.reflect.Modifier.isPublic(
                PrivateChatService.class.getDeclaredMethod(
                        "connectToPeer", String.class, int.class).getModifiers())).isFalse();
    }
}
