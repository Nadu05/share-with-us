package com.sharewithus.transfer;

import com.sharewithus.config.AppProperties;
import com.sharewithus.crypto.CryptoHelper;
import com.sharewithus.crypto.TlsKeyStoreManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PrivateChatServiceE2ETest {

    @TempDir
    Path tempDir;

    private PrivateChatService alice;
    private PrivateChatService bob;
    private final List<PrivateChatService.ReceivedFileSummary> receivedFiles =
            new CopyOnWriteArrayList<>();
    private final AtomicReference<String> receivedText = new AtomicReference<>();
    private final AtomicReference<String> receivedSender = new AtomicReference<>();
    private final AtomicReference<PrivateFrame.AckStatus> receivedAck = new AtomicReference<>();
    private CountDownLatch textReceived;
    private CountDownLatch fileReceived;
    private CountDownLatch ackReceived;
    private Path bobStorage;
    private PeerTrustStore aliceTrust;
    private PeerTrustStore bobTrust;

    @BeforeEach
    void startPeers() throws Exception {
        aliceTrust = PeerTrustStore.inMemory();
        bobTrust = PeerTrustStore.inMemory();
        alice = createService("alice", 0, aliceTrust);
        bob = createService("bob", 0, bobTrust);
        bobStorage = tempDir.resolve("bob");
        alice.startForAuthenticatedUser("alice-id");
        bob.startForAuthenticatedUser("bob-id");
        textReceived = new CountDownLatch(1);
        fileReceived = new CountDownLatch(3);
        ackReceived = new CountDownLatch(1);

        bob.setStatusListener(new PrivateChatService.StatusListener() {
            @Override
            public java.util.concurrent.CompletableFuture<Boolean> requestPeerTrust(
                    String claimedUserId, String fingerprint, String previousFingerprint) {
                return java.util.concurrent.CompletableFuture.completedFuture(true);
            }

            @Override
            public void onPrivateTextReceived(javax.net.ssl.SSLSocket socket, String senderId, String text) {
                receivedSender.set(senderId);
                receivedText.set(text);
                textReceived.countDown();
            }

            @Override
            public void onPrivateFileReceived(
                    javax.net.ssl.SSLSocket socket,
                    PrivateChatService.ReceivedFileSummary summary) {
                receivedFiles.add(summary);
                fileReceived.countDown();
            }
        });
        alice.setStatusListener(new PrivateChatService.StatusListener() {
            @Override
            public java.util.concurrent.CompletableFuture<Boolean> requestPeerTrust(
                    String claimedUserId, String fingerprint, String previousFingerprint) {
                return java.util.concurrent.CompletableFuture.completedFuture(true);
            }

            @Override
            public void onTransferAck(javax.net.ssl.SSLSocket socket, PrivateFrame.AckStatus status) {
                receivedAck.set(status);
                ackReceived.countDown();
            }
        });
    }

    @AfterEach
    void stopPeers() {
        if (alice != null) {
            alice.stop();
        }
        if (bob != null) {
            bob.stop();
        }
    }

    @Test
    void twoPeersExchangeTextFileEmptyFileAndDuplicateFilename() throws Exception {
        assertThat(alice.getPort()).isPositive();
        assertThat(bob.getPort()).isPositive();

        PrivateChatService.TransferResult textResult = alice.sendPrivateText(
                "127.0.0.1", bob.getPort(), "alice-id", "bob-id", "Hello from Alice")
                .get(10, TimeUnit.SECONDS);
        assertThat(textResult.acknowledged()).isTrue();
        assertThat(textReceived.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(receivedSender.get()).isEqualTo("alice-id");
        assertThat(receivedText.get()).isEqualTo("Hello from Alice");
        assertThat(aliceTrust.findFingerprint("bob-id")).isPresent();
        assertThat(bobTrust.findFingerprint("alice-id")).isPresent();

        Path normal = tempDir.resolve("duplicate.txt");
        Files.writeString(normal, "verified private file");
        PrivateChatService.TransferResult normalResult = alice.sendPrivateFile(
                "127.0.0.1", bob.getPort(), "alice-id", "bob-id", normal)
                .get(10, TimeUnit.SECONDS);
        assertThat(normalResult.acknowledged()).isTrue();

        PrivateChatService.TransferResult duplicateResult = alice.sendPrivateFile(
                "127.0.0.1", bob.getPort(), "alice-id", "bob-id", normal)
                .get(10, TimeUnit.SECONDS);
        assertThat(duplicateResult.acknowledged()).isTrue();

        Path empty = Files.createFile(tempDir.resolve("empty.txt"));
        PrivateChatService.TransferResult emptyResult = alice.sendPrivateFile(
                "127.0.0.1", bob.getPort(), "alice-id", "bob-id", empty)
                .get(10, TimeUnit.SECONDS);
        assertThat(emptyResult.acknowledged()).isTrue();
        assertThat(fileReceived.await(5, TimeUnit.SECONDS))
                .as("received file summaries: %s", receivedFiles).isTrue();

        assertThat(receivedFiles).hasSize(3);
        assertThat(Files.readString(receivedFiles.get(0).publishedPath()))
                .isEqualTo("verified private file");
        assertThat(receivedFiles.get(1).publishedPath().getFileName().toString())
                .isEqualTo("duplicate (1).txt");
        assertThat(Files.size(receivedFiles.get(2).publishedPath())).isZero();
        assertThat(receivedFiles.get(2).sha256Hex())
                .isEqualTo(new CryptoHelper().computeSha256(new byte[0]));
    }

    @Test
    void rejectsOversizeFileAndReportsConnectionFailure() throws Exception {
        Path oversized = tempDir.resolve("oversized.bin");
        try (java.io.RandomAccessFile file = new java.io.RandomAccessFile(oversized.toFile(), "rw")) {
            file.setLength(PrivateFileTransfer.MAX_FILE_SIZE_BYTES + 1);
        }
        assertThatThrownBy(() -> alice.sendPrivateFile(
                "127.0.0.1", bob.getPort(), "alice-id", "bob-id", oversized)
                .get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(java.security.GeneralSecurityException.class);

        int closedPort = findClosedPort();
        assertThatThrownBy(() -> alice.sendPrivateText(
                "127.0.0.1", closedPort, "alice-id", "bob-id", "not delivered")
                .get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(IOException.class);
        assertThat(alice.activeConnectionCount()).isZero();
    }

    @Test
    void refusesFirstContactWhenPeerFingerprintApprovalIsDeclined() throws Exception {
        bob.setStatusListener(new PrivateChatService.StatusListener() {
            @Override
            public java.util.concurrent.CompletableFuture<Boolean> requestPeerTrust(
                    String claimedUserId, String fingerprint, String previousFingerprint) {
                return java.util.concurrent.CompletableFuture.completedFuture(false);
            }

            @Test
            void refusesToSendWhenCallerSenderIdDoesNotMatchAuthenticatedSession() throws Exception {
                assertThatThrownBy(() -> alice.sendPrivateText(
                        "127.0.0.1", bob.getPort(), "forged-id", "bob-id", "must not send")
                        .join())
                        .hasCauseInstanceOf(SecurityException.class);
                assertThat(receivedText.get()).isNull();
            }
        });

        PrivateChatService.TransferResult result = alice.sendPrivateText(
                "127.0.0.1", bob.getPort(), "alice-id", "bob-id", "must not arrive")
                .get(10, TimeUnit.SECONDS);

        assertThat(result.status()).isEqualTo(PrivateFrame.AckStatus.FAILED_SECURITY);
        assertThat(receivedText.get()).isNull();
        assertThat(bobTrust.findFingerprint("alice-id")).isEmpty();
    }

    @Test
    void rejectsCorruptedFileAndNeverPublishesIt() throws Exception {
        byte[] content = "corrupted".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        PrivateTransferSession session = new PrivateTransferSession(
                new CryptoHelper(), new SecretKeySpec(key, "AES"));
        String wrongHash = "0".repeat(64);
        PrivateFrame init = PrivateFrame.init(PrivateFrame.TransferType.FILE,
                "alice-id", "bad.txt", content.length, wrongHash, key);

        javax.net.ssl.SSLSocket socket = alice.connectToPeer("127.0.0.1", bob.getPort());
        alice.sendFrame(socket, init);
        alice.sendEncryptedChunk(socket, session, 0, content);

        assertThat(ackReceived.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(receivedAck.get()).isEqualTo(PrivateFrame.AckStatus.FAILED_CHECKSUM);
        Path inbox = bobStorage.toAbsolutePath().normalize().resolve("private-inbox");
        assertThat(inbox.resolve("bad.txt")).doesNotExist();
        try (var files = Files.list(inbox)) {
            assertThat(files.anyMatch(path ->
                    path.getFileName().toString().contains(".part-"))).isFalse();
        }
    }

    @Test
    void interruptedInboundFileCleansTemporaryFile() throws Exception {
        CountDownLatch initReceived = new CountDownLatch(1);
        bob.setStatusListener(new PrivateChatService.StatusListener() {
            @Override
            public java.util.concurrent.CompletableFuture<Boolean> requestPeerTrust(
                    String claimedUserId, String fingerprint, String previousFingerprint) {
                return java.util.concurrent.CompletableFuture.completedFuture(true);
            }

            @Override
            public void onTransferInit(javax.net.ssl.SSLSocket socket,
                                       PrivateChatService.TransferSummary summary) {
                initReceived.countDown();
            }
        });

        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        PrivateFrame init = PrivateFrame.init(PrivateFrame.TransferType.FILE,
                "alice-id", "partial.txt", 1024,
                new CryptoHelper().computeSha256(new byte[1024]), key);
        javax.net.ssl.SSLSocket socket = alice.connectToPeer("127.0.0.1", bob.getPort());
        alice.sendFrame(socket, init);
        assertThat(initReceived.await(5, TimeUnit.SECONDS)).isTrue();
        waitForTemporaryFile();
        socket.close();

        Path inbox = bobStorage.toAbsolutePath().normalize().resolve("private-inbox");
        waitUntil(() -> {
            try (var files = Files.list(inbox)) {
                return files.noneMatch(path -> path.getFileName().toString().contains(".part-"));
            } catch (IOException e) {
                return true;
            }
        });
        assertThat(Files.exists(inbox.resolve("partial.txt"))).isFalse();
    }

    private PrivateChatService createService(
            String name, int port, PeerTrustStore trustStore) throws Exception {
        AppProperties properties = new AppProperties();
        properties.getPorts().setTls(port);
        properties.getSecurity().setTransferTimeoutMs(2_000);
        properties.getStorage().setDir(tempDir.resolve(name).toString());
        TlsKeyStoreManager keyStore = new TlsKeyStoreManager(
                tempDir.resolve(name + ".p12"), ("test-password-" + name).toCharArray());
        javax.net.ssl.TrustManager[] trustManagers = {
                new com.sharewithus.crypto.ProvisionalSelfSignedTrustManager()
        };
        PrivateFrameCodec codec = new PrivateFrameCodec(properties);
        PrivateTlsPeer peer = new PrivateTlsPeer(properties, codec,
                keyStore.createSslContext(trustManagers));
        return new PrivateChatService(peer, properties, trustStore);
    }

    private static int findClosedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private void waitForTemporaryFile() throws Exception {
        Path inbox = bobStorage.toAbsolutePath().normalize().resolve("private-inbox");
        waitUntil(() -> {
            try (var files = Files.list(inbox)) {
                return files.anyMatch(path -> path.getFileName().toString().contains(".part-"));
            } catch (IOException e) {
                return false;
            }
        });
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
