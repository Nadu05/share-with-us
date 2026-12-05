package com.sharewithus.transfer;

import com.sharewithus.config.AppProperties;
import com.sharewithus.common.MessageType;
import com.sharewithus.control.ControlPayloads;
import com.sharewithus.control.NioControlClient;
import com.sharewithus.control.NioControlServer;
import com.sharewithus.crypto.CryptoHelper;
import com.sharewithus.crypto.TlsKeyStoreManager;
import com.sharewithus.discovery.PresenceService;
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
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
    private final List<PrivateChatService.ReceivedFileSummary> aliceReceivedFiles =
            new CopyOnWriteArrayList<>();
    private final AtomicReference<String> receivedText = new AtomicReference<>();
    private final AtomicReference<String> receivedSender = new AtomicReference<>();
    private final AtomicReference<String> aliceReceivedText = new AtomicReference<>();
    private final AtomicReference<String> aliceReceivedSender = new AtomicReference<>();
    private final AtomicReference<PrivateFrame.AckStatus> receivedAck = new AtomicReference<>();
    private CountDownLatch textReceived;
    private CountDownLatch fileReceived;
    private CountDownLatch aliceTextReceived;
    private CountDownLatch aliceFileReceived;
    private CountDownLatch ackReceived;
    private Path bobStorage;
    private PeerTrustStore aliceTrust;
    private PeerTrustStore bobTrust;
    private final AtomicReference<PeerLookupGateway> aliceLookup = new AtomicReference<>();
    private final AtomicReference<String> lookedUpRecipient = new AtomicReference<>();
    private final AtomicInteger lookupCalls = new AtomicInteger();
    private final AtomicInteger bobLookupCalls = new AtomicInteger();

    @BeforeEach
    void startPeers() throws Exception {
        aliceTrust = PeerTrustStore.inMemory();
        bobTrust = PeerTrustStore.inMemory();
        aliceLookup.set(userId -> {
            lookedUpRecipient.set(userId);
            lookupCalls.incrementAndGet();
            if (!"bob-id".equals(userId)) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("Peer endpoint not found for user: " + userId));
            }
            return CompletableFuture.completedFuture(new PeerEndpoint("127.0.0.1", bob.getPort()));
        });
        alice = createService("alice", 0, aliceTrust, userId -> aliceLookup.get().lookup(userId));
        bob = createService("bob", 0, bobTrust, userId -> {
            bobLookupCalls.incrementAndGet();
            if (!"alice-id".equals(userId)) {
                return CompletableFuture.failedFuture(
                        new IllegalStateException("Peer endpoint not found for user: " + userId));
            }
            return CompletableFuture.completedFuture(new PeerEndpoint("127.0.0.1", alice.getPort()));
        });
        bobStorage = tempDir.resolve("bob");
        alice.startForAuthenticatedUser("alice-id");
        bob.startForAuthenticatedUser("bob-id");
        textReceived = new CountDownLatch(1);
        fileReceived = new CountDownLatch(3);
        aliceTextReceived = new CountDownLatch(1);
        aliceFileReceived = new CountDownLatch(1);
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

            @Override
            public void onPrivateTextReceived(javax.net.ssl.SSLSocket socket, String senderId, String text) {
                aliceReceivedSender.set(senderId);
                aliceReceivedText.set(text);
                aliceTextReceived.countDown();
            }

            @Override
            public void onPrivateFileReceived(
                    javax.net.ssl.SSLSocket socket,
                    PrivateChatService.ReceivedFileSummary summary) {
                aliceReceivedFiles.add(summary);
                aliceFileReceived.countDown();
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
    void verifiesAndPinsPeerIdentityWithoutSendingPrivateData() throws Exception {
        assertThat(alice.hasPinnedPeerIdentity("bob-id")).isFalse();

        alice.verifyPeerIdentity("bob-id").get(10, TimeUnit.SECONDS);

        assertThat(alice.hasPinnedPeerIdentity("bob-id")).isTrue();
        assertThat(aliceTrust.findFingerprint("bob-id")).isPresent();
        assertThat(bobTrust.findFingerprint("alice-id")).isEmpty();
        assertThat(lookupCalls).hasValue(1);
        assertThat(textReceived.getCount()).isEqualTo(1);
    }

    @Test
    void twoPeersExchangeTextFileEmptyFileAndDuplicateFilename() throws Exception {
        assertThat(alice.getPort()).isPositive();
        assertThat(bob.getPort()).isPositive();

        PrivateChatService.TransferResult textResult = alice.sendPrivateText(
                "alice-id", "bob-id", "Hello from Alice")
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
                "alice-id", "bob-id", normal)
                .get(10, TimeUnit.SECONDS);
        assertThat(normalResult.acknowledged()).isTrue();

        PrivateChatService.TransferResult duplicateResult = alice.sendPrivateFile(
                "alice-id", "bob-id", normal)
                .get(10, TimeUnit.SECONDS);
        assertThat(duplicateResult.acknowledged()).isTrue();

        Path empty = Files.createFile(tempDir.resolve("empty.txt"));
        PrivateChatService.TransferResult emptyResult = alice.sendPrivateFile(
                "alice-id", "bob-id", empty)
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

        PrivateChatService.TransferResult replyText = bob.sendPrivateText(
                "bob-id", "alice-id", "Hello from Bob").get(10, TimeUnit.SECONDS);
        assertThat(replyText.acknowledged()).isTrue();
        assertThat(aliceTextReceived.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(aliceReceivedSender.get()).isEqualTo("bob-id");
        assertThat(aliceReceivedText.get()).isEqualTo("Hello from Bob");

        Path replyFile = tempDir.resolve("reply.txt");
        Files.writeString(replyFile, "verified reply from Bob");
        PrivateChatService.TransferResult replyFileResult = bob.sendPrivateFile(
                "bob-id", "alice-id", replyFile).get(10, TimeUnit.SECONDS);
        assertThat(replyFileResult.acknowledged()).isTrue();
        assertThat(aliceFileReceived.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(aliceReceivedFiles).hasSize(1);
        assertThat(Files.readString(aliceReceivedFiles.get(0).publishedPath()))
                .isEqualTo("verified reply from Bob");

        assertThat(lookupCalls).hasValue(4);
        assertThat(bobLookupCalls).hasValue(2);
        assertThat(lookedUpRecipient).hasValue("bob-id");
    }

    @Test
    void roomHostSeesLookupMetadataButNotPrivateTextOrFilePayload() throws Exception {
        NioControlServer roomHost = new NioControlServer(0);
        CountDownLatch lookupReceived = new CountDownLatch(2);
        List<MessageType> hostFrameTypes = new CopyOnWriteArrayList<>();
        List<String> hostPayloads = new CopyOnWriteArrayList<>();
        AtomicReference<ControlPayloads.PeerLookupPayload> lookupRequest = new AtomicReference<>();

        for (MessageType type : MessageType.values()) {
            roomHost.registerHandler(type, (session, frame) -> {
                hostFrameTypes.add(frame.type());
                hostPayloads.add(frame.payloadAsUtf8());
                if (frame.type() == MessageType.PEER_LOOKUP) {
                    ControlPayloads.PeerLookupPayload request = ControlPayloads.fromJsonBytes(
                            frame.payload(), ControlPayloads.PeerLookupPayload.class);
                    lookupRequest.set(request);
                    ControlPayloads.PeerLookupPayload response =
                            ControlPayloads.PeerLookupPayload.responseFound(
                                    request.correlationId(), request.roomId(), request.targetUserId(),
                                    "127.0.0.1", bob.getPort());
                    roomHost.sendToSession(session, MessageType.PEER_LOOKUP,
                            ControlPayloads.toJsonBytes(response));
                    lookupReceived.countDown();
                }
            });
        }

        roomHost.start();
        try (NioControlClient lookupClient = new NioControlClient()) {
            TcpPeerLookupGateway hostLookup = new TcpPeerLookupGateway(lookupClient);
            lookupClient.connect("127.0.0.1", roomHost.getBoundPort());
            aliceLookup.set(hostLookup);

            String privateText = "text-that-must-not-reach-room-host";
            PrivateChatService.TransferResult textResult = alice.sendPrivateText(
                    "alice-id", "bob-id", privateText).get(10, TimeUnit.SECONDS);
            assertThat(textResult.acknowledged()).isTrue();
            assertThat(textReceived.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(receivedText.get()).isEqualTo(privateText);

            String privateFileContents = "file-content-that-must-not-reach-room-host";
            Path privateFile = tempDir.resolve("private-host-blind.txt");
            Files.writeString(privateFile, privateFileContents);
            PrivateChatService.TransferResult fileResult = alice.sendPrivateFile(
                    "alice-id", "bob-id", privateFile).get(10, TimeUnit.SECONDS);
            assertThat(fileResult.acknowledged()).isTrue();
            waitUntil(() -> receivedFiles.size() == 1);
            assertThat(Files.readString(receivedFiles.get(0).publishedPath()))
                    .isEqualTo(privateFileContents);
            assertThat(lookupReceived.await(5, TimeUnit.SECONDS)).isTrue();

            assertThat(lookupRequest.get().requesterUserId()).isEqualTo("alice-id");
            assertThat(lookupRequest.get().targetUserId()).isEqualTo("bob-id");
            assertThat(hostFrameTypes).hasSize(2);
            assertThat(hostFrameTypes).containsOnly(MessageType.PEER_LOOKUP);
            assertThat(hostPayloads).hasSize(2);
            assertThat(hostPayloads)
                    .noneMatch(payload -> payload.contains(privateText)
                            || payload.contains(privateFileContents));
        } finally {
            roomHost.stop();
        }
    }

    @Test
    void lookupFailureDoesNotOpenAConnection() {
        aliceLookup.set(userId -> {
            lookedUpRecipient.set(userId);
            lookupCalls.incrementAndGet();
            return CompletableFuture.failedFuture(
                    new IllegalStateException("Target peer not found in room"));
        });

        assertThatThrownBy(() -> alice.sendPrivateText(
                "alice-id", "missing-peer", "not delivered").get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(IllegalStateException.class)
                .hasRootCauseMessage("Target peer not found in room");
        assertThat(alice.activeConnectionCount()).isZero();
        assertThat(lookedUpRecipient).hasValue("missing-peer");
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
        });

        PrivateChatService.TransferResult result = alice.sendPrivateText(
                "127.0.0.1", bob.getPort(), "alice-id", "bob-id", "must not arrive")
                .get(10, TimeUnit.SECONDS);

        assertThat(result.status()).isEqualTo(PrivateFrame.AckStatus.FAILED_SECURITY);
        assertThat(receivedText.get()).isNull();
        assertThat(bobTrust.findFingerprint("alice-id")).isEmpty();
    }

    @Test
    void trustApprovalTimeoutRejectsConnectionAndCancelsPendingApproval() throws Exception {
        bob.stop();
        bob = createService("bob-timeout", 0, bobTrust, userId -> {
            bobLookupCalls.incrementAndGet();
            return CompletableFuture.completedFuture(
                    new PeerEndpoint("127.0.0.1", alice.getPort()));
        }, 150);
        bob.startForAuthenticatedUser("bob-id");
        CompletableFuture<Boolean> pendingApproval = new CompletableFuture<>();
        CountDownLatch approvalRequested = new CountDownLatch(1);
        bob.setStatusListener(new PrivateChatService.StatusListener() {
            @Override
            public CompletableFuture<Boolean> requestPeerTrust(
                    String claimedUserId, String fingerprint, String previousFingerprint) {
                approvalRequested.countDown();
                return pendingApproval;
            }
        });

        PrivateChatService.TransferResult result = alice.sendPrivateText(
                "127.0.0.1", bob.getPort(), "alice-id", "bob-id", "must not arrive")
                .get(10, TimeUnit.SECONDS);

        assertThat(approvalRequested.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(result.status()).isEqualTo(PrivateFrame.AckStatus.FAILED_SECURITY);
        assertThat(pendingApproval).isCancelled();
        assertThat(bobTrust.findFingerprint("alice-id")).isEmpty();
    }

    @Test
    void cancellingIdentityVerificationCancelsPendingTrustApproval() throws Exception {
        CompletableFuture<Boolean> pendingApproval = new CompletableFuture<>();
        CountDownLatch approvalRequested = new CountDownLatch(1);
        alice.setStatusListener(new PrivateChatService.StatusListener() {
            @Override
            public CompletableFuture<Boolean> requestPeerTrust(
                    String claimedUserId, String fingerprint, String previousFingerprint) {
                approvalRequested.countDown();
                return pendingApproval;
            }
        });

        CompletableFuture<Void> verification = alice.verifyPeerIdentity("bob-id");

        assertThat(approvalRequested.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(verification.cancel(false)).isTrue();
        waitUntil(pendingApproval::isCancelled);
    }

    @Test
    void refusesToSendWhenCallerSenderIdDoesNotMatchAuthenticatedSession() {
        assertThatThrownBy(() -> alice.sendPrivateText(
                "127.0.0.1", bob.getPort(), "forged-id", "bob-id", "must not send")
                .join())
                .hasCauseInstanceOf(SecurityException.class);
        assertThat(receivedText.get()).isNull();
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
            String name, int port, PeerTrustStore trustStore, PeerLookupGateway lookupGateway) throws Exception {
        return createService(name, port, trustStore, lookupGateway,
                TimeUnit.SECONDS.toMillis(120));
    }

    private PrivateChatService createService(
            String name, int port, PeerTrustStore trustStore,
            PeerLookupGateway lookupGateway, long trustApprovalTimeoutMillis) throws Exception {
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
        return new PrivateChatService(
                peer, properties, trustStore, lookupGateway, null, trustApprovalTimeoutMillis);
    }

    @Test
    void roomlessDirectChatUsesPresenceAndDeliversTextWithoutPeerLookup() throws Exception {
        // Presence advertises bob's real endpoint; the gateway must NOT be called.
        PresenceService presence = new PresenceService(new AppProperties());
        presence.recordBeacon(new com.sharewithus.discovery.model.BeaconPayload(
                com.sharewithus.discovery.model.BeaconPayload.TYPE_BEACON,
                "bob-id", "Bob", 5000, bob.getPort(), 8080, List.of(), System.currentTimeMillis()),
                "127.0.0.1");
        PrivateChatService roomlessAlice = createServiceWithPresence(
                "alice-roomless", 0, PeerTrustStore.inMemory(), userId -> {
                    lookupCalls.incrementAndGet();
                    return CompletableFuture.failedFuture(
                            new IllegalStateException("PEER_LOOKUP must not be used"));
                }, presence);
        roomlessAlice.startForAuthenticatedUser("alice-id");
        roomlessAlice.setStatusListener(new PrivateChatService.StatusListener() {
            @Override public java.util.concurrent.CompletableFuture<Boolean> requestPeerTrust(
                    String claimedUserId, String fingerprint, String previousFingerprint) {
                return java.util.concurrent.CompletableFuture.completedFuture(true);
            }
        });
        try {
            roomlessAlice.verifyPeerIdentity(
                    "bob-id", PrivateChatInitiationContext.ROOMLESS_DIRECT_CHAT)
                    .get(10, TimeUnit.SECONDS);
            PrivateChatService.TransferResult result = roomlessAlice
                    .sendPrivateText("alice-id", "bob-id", "room-less hello",
                            PrivateChatInitiationContext.ROOMLESS_DIRECT_CHAT)
                    .get(10, TimeUnit.SECONDS);
            assertThat(result).isNotNull();
            assertThat(result.acknowledged()).isTrue();
            assertThat(textReceived.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(receivedSender.get()).isEqualTo("alice-id");
            assertThat(receivedText.get()).isEqualTo("room-less hello");
            assertThat(lookupCalls).hasValue(0);
        } finally {
            roomlessAlice.stop();
        }
    }

    @Test
    void roomlessDirectChatDoesNotFallBackToPeerLookup() throws Exception {
        // A missing presence endpoint is a room-less resolution failure, not a reason
        // to silently switch to the room-member lookup protocol.
        PresenceService presence = new PresenceService(new AppProperties());
        PrivateChatService fallbackAlice = createServiceWithPresence(
                "alice-fallback", 0, PeerTrustStore.inMemory(), userId -> {
                    lookupCalls.incrementAndGet();
                    if (!"bob-id".equals(userId)) {
                        return CompletableFuture.failedFuture(
                                new IllegalStateException("unknown peer"));
                    }
                    return CompletableFuture.completedFuture(
                            new PeerEndpoint("127.0.0.1", bob.getPort()));
                }, presence);
        fallbackAlice.startForAuthenticatedUser("alice-id");
        fallbackAlice.setStatusListener(new PrivateChatService.StatusListener() {
            @Override public java.util.concurrent.CompletableFuture<Boolean> requestPeerTrust(
                    String claimedUserId, String fingerprint, String previousFingerprint) {
                return java.util.concurrent.CompletableFuture.completedFuture(true);
            }
        });
        try {
            assertThatThrownBy(() -> fallbackAlice
                    .sendPrivateText("alice-id", "bob-id", "no fallback",
                            PrivateChatInitiationContext.ROOMLESS_DIRECT_CHAT)
                    .get(10, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IllegalStateException.class);
            assertThat(lookupCalls).hasValue(0);
        } finally {
            fallbackAlice.stop();
        }
    }

    @Test
    void roomPrivateDmUsesPeerLookupEvenWhenPresenceHasEndpoint() throws Exception {
        PresenceService presence = new PresenceService(new AppProperties());
        presence.recordBeacon(new com.sharewithus.discovery.model.BeaconPayload(
                com.sharewithus.discovery.model.BeaconPayload.TYPE_BEACON,
                "bob-id", "Bob", 5000, bob.getPort(), 8080, List.of(), System.currentTimeMillis()),
                "127.0.0.1");
        PrivateChatService roomAlice = createServiceWithPresence(
                "alice-room", 0, PeerTrustStore.inMemory(), userId -> {
                    lookupCalls.incrementAndGet();
                    return CompletableFuture.completedFuture(
                            new PeerEndpoint("127.0.0.1", bob.getPort()));
                }, presence);
        roomAlice.startForAuthenticatedUser("alice-id");
        roomAlice.setStatusListener(new PrivateChatService.StatusListener() {
            @Override public CompletableFuture<Boolean> requestPeerTrust(
                    String claimedUserId, String fingerprint, String previousFingerprint) {
                return CompletableFuture.completedFuture(true);
            }
        });
        try {
            PrivateChatService.TransferResult result = roomAlice.sendPrivateText(
                            "alice-id", "bob-id", "room private hello",
                            PrivateChatInitiationContext.ROOM_PRIVATE_DM)
                    .get(10, TimeUnit.SECONDS);
            assertThat(result.acknowledged()).isTrue();
            assertThat(textReceived.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(receivedText.get()).isEqualTo("room private hello");
            assertThat(lookupCalls).hasValue(1);
        } finally {
            roomAlice.stop();
        }
    }

    @Test
    void offlinePeerFailsWithoutConnecting() throws Exception {
        PresenceService presence = new PresenceService(new AppProperties());
        // Bob is offline (no beacon recorded) and gateway has no endpoint either.
        PrivateChatService isolated = createServiceWithPresence(
                "alice-isolated", 0, PeerTrustStore.inMemory(), userId ->
                        CompletableFuture.failedFuture(
                                new IllegalStateException("Target peer not found")),
                presence);
        isolated.startForAuthenticatedUser("alice-id");
        try {
            assertThatThrownBy(() -> isolated
                    .sendPrivateText("alice-id", "ghost-id", "hi").get(10, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(Exception.class);
            assertThat(isolated.activeConnectionCount()).isZero();
        } finally {
            isolated.stop();
        }
    }

    private PrivateChatService createServiceWithPresence(String name, int port,
            PeerTrustStore trustStore, PeerLookupGateway gateway,
            PresenceService presence) throws Exception {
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
        return new PrivateChatService(peer, properties, trustStore, gateway, presence);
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

    private static final class TcpPeerLookupGateway implements PeerLookupGateway {
        private final NioControlClient client;
        private final Map<String, CompletableFuture<PeerEndpoint>> pending = new ConcurrentHashMap<>();

        private TcpPeerLookupGateway(NioControlClient client) {
            this.client = client;
            client.registerHandler(MessageType.PEER_LOOKUP, (session, frame) -> {
                ControlPayloads.PeerLookupPayload response = ControlPayloads.fromJsonBytes(
                        frame.payload(), ControlPayloads.PeerLookupPayload.class);
                CompletableFuture<PeerEndpoint> future = pending.remove(response.correlationId());
                if (future == null) {
                    return;
                }
                if (response.found()) {
                    future.complete(new PeerEndpoint(response.targetIp(), response.targetTlsPort()));
                } else {
                    future.completeExceptionally(new IllegalStateException(response.error()));
                }
            });
        }

        @Override
        public CompletableFuture<PeerEndpoint> lookup(String userId) {
            String correlationId = UUID.randomUUID().toString();
            CompletableFuture<PeerEndpoint> result = new CompletableFuture<>();
            pending.put(correlationId, result);
            try {
                client.send(MessageType.PEER_LOOKUP, ControlPayloads.toJsonBytes(
                        ControlPayloads.PeerLookupPayload.request(
                                correlationId, "room-1", "alice-id", userId)));
            } catch (RuntimeException e) {
                pending.remove(correlationId);
                result.completeExceptionally(e);
            }
            return result;
        }
    }
}
