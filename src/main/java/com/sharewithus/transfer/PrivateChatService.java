package com.sharewithus.transfer;

import com.sharewithus.config.AppProperties;
import com.sharewithus.crypto.CryptoHelper;
import com.sharewithus.discovery.PresenceService;
import com.sharewithus.discovery.model.PeerStatus;

import javax.net.ssl.SSLSocket;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Member 4 transport/orchestration skeleton for direct P2P private transfers
 * on TCP 5001.
 *
 * <p>Responsibilities in this iteration (protocol-safe plumbing only):
 * <ul>
 *   <li>Lifecycle delegation to an injected {@link PrivateTlsPeer}.</li>
 *   <li>Outbound connections via {@link #connectToPeer(String, int)}: one TLS
 *       socket, one registered connection state, exactly one reader thread.</li>
 *   <li>Inbound frames delivered by the peer's {@code FrameHandler} (the peer's
 *       per-socket worker is the single reader for accepted sockets); accepted
 *       socket lifecycle is tracked separately.</li>
 *   <li>Per-socket write serialization via a {@link ReentrantLock}; reads are
 *       never guarded by it.</li>
 *   <li>Frame dispatch for {@code TRANSFER_INIT}, {@code DATA_CHUNK} and
 *       {@code TRANSFER_ACK} with direction-aware transfer state, sequence
 *       validation, and a one-active-transfer-per-connection rule (the frame
 *       model carries no transfer ID).</li>
 *   <li>Documented 25 MB FILE-transfer size validation via
 *       {@link AppProperties#getFiles()}.</li>
 * </ul>
 *
 * <p><b>Concurrency model:</b> the lock order is always
 * {@code writeLock -> synchronized(state)} on send paths. Reader/dispatch
 * threads acquire only {@code synchronized(state)} (never {@code writeLock}),
 * and blocking socket writes that must be atomic with respect to ACK handling
 * are performed while holding {@code synchronized(state)} inside
 * {@code writeLock}. Listener callbacks are always invoked outside both
 * locks.</p>
 *
 * <p><b>Transfer direction tracking:</b> each connection may hold at most one
 * transfer, in one of two directions:
 * <ul>
 *   <li>{@code receivedInit} — a {@code TRANSFER_INIT} received from the peer;
 *       completed when this side sends {@code TRANSFER_ACK} (via
 *       {@link #sendTransferAck} or {@link #sendFrame} with an ACK frame —
 *       both share the same serialized path).</li>
 *   <li>{@code outboundInit} — a {@code TRANSFER_INIT} sent by this side through
 *       {@link #sendFrame}; completed when the peer's {@code TRANSFER_ACK} is
 *       received. Exactly one {@code onTransferComplete} fires per transfer.</li>
 * </ul>
 *
 * <p><b>Byte counts:</b> {@link Listener#onTransferComplete} reports the number
 * of <em>encrypted payload bytes</em> observed on the wire (AES-GCM ciphertext
 * including authentication tags). Payload decryption is not implemented, so
 * these counts must not be interpreted as plaintext sizes.</p>
 *
 * <p><b>Security boundary:</b> the application send methods verify the
 * recipient's TLS certificate against a locally approved user-ID fingerprint
 * before sending payloads. First use requires explicit user approval; a
 * fingerprint change also requires approval. The locally random AES key is
 * carried inside the TLS-protected connection. This trust-on-first-use model
 * requires users to compare the displayed fingerprint through a separate
 * trusted channel on first contact.</p>
 *
 * <p>The peer-to-user mapping is a locally confirmed certificate pin, not a
 * centrally authenticated account mapping. The existing local TCP 5001 frame
 * implementation remains unversioned; one active transfer is allowed per
 * connection because frames do not carry a transfer ID.</p>
 */
public class PrivateChatService {

    private static final int MAX_PRIVATE_TEXT_BYTES = 64 * 1024;
    private static final int SESSION_KEY_BYTES = 32;
    private static final long PEER_TRUST_APPROVAL_TIMEOUT_SECONDS = 120;
    private static final long DEFAULT_PEER_TRUST_APPROVAL_TIMEOUT_MILLIS =
            TimeUnit.SECONDS.toMillis(PEER_TRUST_APPROVAL_TIMEOUT_SECONDS);
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    /** Package-scoped raw protocol callbacks used by transport tests only. */
    interface Listener {
        default void onConnectionOpened(SSLSocket socket) { }
        default void onConnectionClosed(SSLSocket socket) { }
        default void onTransferInit(SSLSocket socket, PrivateFrame frame) { }
        default void onDataChunk(SSLSocket socket, PrivateFrame frame) { }
        default void onTransferAck(SSLSocket socket, PrivateFrame frame) { }
        /**
         * Fired exactly once when a transfer concludes:
         * <ul>
         *   <li>outbound transfer: peer's {@code TRANSFER_ACK} received, or</li>
         *   <li>inbound transfer: this side's {@code TRANSFER_ACK} sent.</li>
         * </ul>
         * {@code totalBytes} counts encrypted payload bytes, not plaintext.
         */
        default void onTransferComplete(SSLSocket socket, PrivateFrame initFrame, long totalBytes) { }
        /**
         * Fired after an inbound FILE has been verified, published, and its
         * SUCCESS ACK has been sent. The transfer id is local and is not a
         * protocol field; it remains stable for retries using the same reassembler.
         * Callers must establish peer authorization and the session key before
         * invoking the receive/decryption APIs; this service does not do either.
         */
        default void onPrivateFileReceived(SSLSocket socket, PrivateFrame initFrame,
                                           Path publishedPath, String transferId) { }
        /** Reason strings never contain payloads, keys, or other secrets. */
        default void onProtocolError(SSLSocket socket, String reason) { }
    }

    /** Application-facing events expose status only, never raw private frames or ciphertext. */
    public interface StatusListener {
        default void onConnectionOpened(SSLSocket socket) { }
        default void onConnectionClosed(SSLSocket socket) { }
        default CompletableFuture<Boolean> requestPeerTrust(
                String claimedUserId, String fingerprint, String previousFingerprint) {
            return CompletableFuture.completedFuture(false);
        }
        default void onPeerIdentityVerified(
                SSLSocket socket, String userId, String fingerprint) { }
        default void onTransferInit(SSLSocket socket, TransferSummary summary) { }
        default void onDataChunk(SSLSocket socket, int sequenceNumber) { }
        default void onTransferAck(SSLSocket socket, PrivateFrame.AckStatus status) { }
        default void onTransferComplete(SSLSocket socket,
                                        PrivateFrame.TransferType type,
                                        long encryptedBytes) { }
        default void onTransferProgress(SSLSocket socket, TransferProgress progress) { }
        default void onPrivateTextReceived(SSLSocket socket, String senderId, String text) { }
        default void onPrivateTextHistoryFailure(
                SSLSocket socket, String senderId, String reason) { }
        default void onPrivateFileReceived(SSLSocket socket, ReceivedFileSummary summary) { }
        default void onProtocolError(SSLSocket socket, String reason) { }
    }

    public enum TransferDirection { INBOUND, OUTBOUND }

    public record TransferProgress(TransferDirection direction,
                                   PrivateFrame.TransferType type,
                                   String fileName,
                                   long transferredBytes,
                                   long totalBytes) { }

    public record TransferResult(PrivateFrame.AckStatus status,
                                long transferredBytes,
                                String message) {
        public boolean acknowledged() {
            return status == PrivateFrame.AckStatus.SUCCESS;
        }
    }

    public record TransferSummary(PrivateFrame.TransferType type, long declaredSizeBytes,
                                  String fileName) { }

    public record ReceivedFileSummary(Path publishedPath, String fileName,
                                     String sha256Hex, String transferId) { }

    /** Per-socket connection state. One active transfer at a time. */
    private static final class ConnectionState {
        final SSLSocket socket;
        final boolean outbound;
        final ReentrantLock writeLock = new ReentrantLock();

        // Inbound transfer: INIT received from peer, awaiting our ACK.
        volatile PrivateFrame receivedInit;
        volatile int inboundNextSequence;
        volatile long receivedCipherBytes;

        // Outbound transfer: INIT sent by us, awaiting peer's ACK.
        volatile PrivateFrame outboundInit;
        volatile int outboundNextSequence;
        volatile long sentCipherBytes;
        volatile CompletableFuture<TransferResult> outboundCompletion;
        volatile PrivateFrame.TransferType outboundType;
        volatile String outboundFileName;
        volatile long outboundTotalBytes;
        volatile long outboundPlainBytes;
        volatile InboundPayload inboundPayload;
        final AtomicBoolean closeNotified = new AtomicBoolean();

        ConnectionState(SSLSocket socket, boolean outbound) {
            this.socket = socket;
            this.outbound = outbound;
        }

        boolean hasActiveTransfer() {
            return receivedInit != null || outboundInit != null;
        }
    }

    private static final class InboundPayload {
        final PrivateFrame init;
        final PrivateTransferSession session;
        final PrivateFileTransfer.Reassembler reassembler;
        final ByteArrayOutputStream text = new ByteArrayOutputStream();
        long receivedBytes;

        InboundPayload(PrivateFrame init,
                       PrivateTransferSession session,
                       PrivateFileTransfer.Reassembler reassembler) {
            this.init = init;
            this.session = session;
            this.reassembler = reassembler;
        }
    }

    private final PrivateTlsPeer peer;
    private final AppProperties appProperties;
    private final long maxFileSizeBytes;
    private final PeerTrustStore peerTrustStore;
    private final PeerLookupGateway peerLookupGateway;
    private final PresenceService presenceService;
    private final long peerTrustApprovalTimeoutMillis;

    private final Map<SSLSocket, ConnectionState> connections = new ConcurrentHashMap<>();
    private final Map<SSLSocket, CompletableFuture<Boolean>> pendingPeerApprovals =
            new ConcurrentHashMap<>();
    private final Map<CompletableFuture<?>, SSLSocket> outboundOperationSockets =
            new ConcurrentHashMap<>();
    private final Set<Thread> readerThreads = ConcurrentHashMap.newKeySet();
    private volatile boolean running = false;
    private volatile Listener listener;
    private volatile StatusListener statusListener;
    private volatile ExecutorService outboundExecutor;
    private volatile String authenticatedUserId;

    public PrivateChatService(PrivateTlsPeer peer, AppProperties appProperties) {
        this(peer, appProperties, PeerTrustStore.inMemory(), null);
    }

    public PrivateChatService(PrivateTlsPeer peer,
                              AppProperties appProperties,
                              PeerTrustStore peerTrustStore) {
        this(peer, appProperties, peerTrustStore, null);
    }

    public PrivateChatService(PrivateTlsPeer peer,
                              AppProperties appProperties,
                              PeerTrustStore peerTrustStore,
                              PeerLookupGateway peerLookupGateway) {
        this(peer, appProperties, peerTrustStore, peerLookupGateway, null);
    }

    public PrivateChatService(PrivateTlsPeer peer,
                              AppProperties appProperties,
                              PeerTrustStore peerTrustStore,
                              PeerLookupGateway peerLookupGateway,
                              PresenceService presenceService) {
        this(peer, appProperties, peerTrustStore, peerLookupGateway, presenceService,
                DEFAULT_PEER_TRUST_APPROVAL_TIMEOUT_MILLIS);
    }

    PrivateChatService(PrivateTlsPeer peer,
                       AppProperties appProperties,
                       PeerTrustStore peerTrustStore,
                       PeerLookupGateway peerLookupGateway,
                       PresenceService presenceService,
                       long peerTrustApprovalTimeoutMillis) {
        this.peer = Objects.requireNonNull(peer, "PrivateTlsPeer must not be null");
        this.appProperties = Objects.requireNonNull(appProperties, "AppProperties must not be null");
        this.peerTrustStore = Objects.requireNonNull(peerTrustStore, "PeerTrustStore must not be null");
        if (peerTrustApprovalTimeoutMillis <= 0) {
            throw new IllegalArgumentException("Peer trust approval timeout must be positive");
        }
        this.peerLookupGateway = peerLookupGateway;
        this.presenceService = presenceService;
        this.peerTrustApprovalTimeoutMillis = peerTrustApprovalTimeoutMillis;
        this.maxFileSizeBytes = Math.min(
                PrivateFileTransfer.MAX_FILE_SIZE_BYTES,
                appProperties.getFiles().getMaxSizeBytes());
    }

    /** Configured idle timeout (ms) applied while a transfer is active; 0 disables. */
    private int transferTimeoutMs() {
        return (int) Math.max(0L, appProperties.getSecurity().getTransferTimeoutMs());
    }

    /** Bounds socket reads while a transfer is active so a stalled peer cannot block forever. */
    private void armTransferTimeout(SSLSocket socket) {
        try {
            socket.setSoTimeout(transferTimeoutMs());
        } catch (java.net.SocketException ignored) {
            // Socket already closing; the transfer will fail via I/O error.
        }
    }

    /** Restores unbounded reads once no transfer is active on the socket. */
    private void disarmTransferTimeout(SSLSocket socket) {
        try {
            socket.setSoTimeout(0);
        } catch (java.net.SocketException ignored) {
            // Socket already closing.
        }
    }

    synchronized void setListener(Listener listener) {
        this.listener = listener;
    }

    public synchronized void setStatusListener(StatusListener listener) {
        this.statusListener = listener;
    }

    /**
     * Removes {@code listener} only if it is still the registered one.
     * Identity-checked so disposing an older controller can never remove a
     * newer controller's listener. The service itself keeps running —
     * listener removal does not stop sockets or the TLS listener.
     */
    synchronized boolean removeListener(Listener listener) {
        if (this.listener == listener) {
            this.listener = null;
            return true;
        }
        return false;
    }

    public synchronized boolean removeStatusListener(StatusListener listener) {
        if (this.statusListener == listener) {
            this.statusListener = null;
            return true;
        }
        return false;
    }

    /**
     * Starts the underlying TLS listener and installs this service's frame
     * dispatcher. Idempotent.
     *
     * <p>{@code running} is set before {@link PrivateTlsPeer#start()} binds the
     * socket so inbound frames arriving during startup are dispatched rather
     * than silently discarded. If the peer fails to start, the stopped state
     * is restored.</p>
     */
    synchronized void start() throws IOException {
        if (running) {
            return;
        }
        outboundExecutor = Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, "PrivateChatService-Outbound");
            thread.setDaemon(true);
            return thread;
        });
        peer.setFrameHandler(this::onPeerFrame);
        peer.setConnectionListener(new PrivateTlsPeer.ConnectionListener() {
            @Override
            public void onConnectionOpened(SSLSocket socket) {
                onInboundConnectionOpened(socket);
            }

            @Override
            public void onConnectionClosed(SSLSocket socket) {
                onInboundConnectionClosed(socket);
            }
        });
        running = true;
        try {
            peer.start();
        } catch (IOException | RuntimeException e) {
            running = false;
            outboundExecutor.shutdownNow();
            outboundExecutor = null;
            throw e;
        }
    }

    synchronized void startForAuthenticatedUser(String userId) throws IOException {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("Authenticated user ID is required");
        }
        String normalizedUserId = userId.trim();
        if (running) {
            if (!normalizedUserId.equals(authenticatedUserId)) {
                throw new IllegalStateException(
                        "PrivateChatService is already running for another authenticated user");
            }
            return;
        }
        authenticatedUserId = normalizedUserId;
        try {
            start();
        } catch (IOException | RuntimeException e) {
            authenticatedUserId = null;
            throw e;
        }
    }

    /**
     * Stops the peer, closes all tracked outbound sockets (which terminates
     * their reader threads), waits briefly for readers, and clears state.
     * Idempotent.
     */
    public synchronized void stop() {
        if (!running) {
            authenticatedUserId = null;
            return;
        }
        running = false;

        for (ConnectionState state : connections.values()) {
            if (state.outbound) {
                closeQuietly(state.socket);
            }
        }
        pendingPeerApprovals.values().forEach(approval -> approval.cancel(false));
        peer.stop();

        for (Thread thread : readerThreads) {
            try {
                thread.join(TimeUnit.SECONDS.toMillis(2));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        readerThreads.clear();
        connections.clear();
        ExecutorService executor = outboundExecutor;
        outboundExecutor = null;
        if (executor != null) {
            executor.shutdownNow();
        }
        authenticatedUserId = null;
    }

    public boolean isRunning() {
        return running;
    }

    /** Local TLS port the underlying peer is bound to. */
    public int getPort() {
        return peer.getPort();
    }

    /**
     * Returns whether a certificate fingerprint is already pinned for the
     * specified peer. This does not imply that a TLS connection is open.
     */
    public boolean hasPinnedPeerIdentity(String userId) {
        return userId != null && !userId.isBlank()
                && peerTrustStore.findFingerprint(userId).isPresent();
    }

    /**
     * Resolves the peer and performs TLS certificate verification without
     * sending a message, file, or session key.
     */
    public CompletableFuture<Void> verifyPeerIdentity(String recipientUserId) {
        return verifyPeerIdentity(recipientUserId,
                PrivateChatInitiationContext.ROOM_PRIVATE_DM);
    }

    public CompletableFuture<Void> verifyPeerIdentity(
            String recipientUserId, PrivateChatInitiationContext context) {
        if (!running) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("PrivateChatService is not running"));
        }
        if (recipientUserId == null || recipientUserId.isBlank()
                || recipientUserId.getBytes(StandardCharsets.UTF_8).length
                        > PrivateFrameCodec.MAX_SENDER_ID_BYTES) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid recipient user ID"));
        }
        try {
            requireResolver(context);
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }

        ExecutorService executor = outboundExecutor;
        if (executor == null || executor.isShutdown()) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("PrivateChatService outbound worker is unavailable"));
        }

        String normalizedRecipient = recipientUserId.trim();
        CompletableFuture<Void> completion = new CompletableFuture<>();
        completion.whenComplete((ignored, error) -> {
            if (completion.isCancelled()) {
                closeCancelledOutboundOperation(completion);
            }
        });
        try {
            executor.execute(() -> {
                SSLSocket socket = null;
                Throwable failure = null;
                try {
                    PeerEndpoint endpoint = resolvePeerEndpoint(normalizedRecipient, context);
                    if (completion.isCancelled()) {
                        return;
                    }
                    if (endpoint == null || !endpoint.isPlausible()) {
                        throw new IllegalStateException("Peer endpoint could not be resolved");
                    }
                    socket = connectToPeer(endpoint.host().trim(), endpoint.tlsPort());
                    trackOutboundOperation(completion, socket);
                    if (completion.isCancelled()) {
                        return;
                    }
                    verifyPeerIdentity(socket, normalizedRecipient);
                } catch (IOException | RuntimeException e) {
                    failure = e;
                } finally {
                    if (socket != null) {
                        ConnectionState state = connections.get(socket);
                        if (state != null) {
                            cleanupConnection(state);
                        } else {
                            closeQuietly(socket);
                        }
                    }
                }

                if (failure == null) {
                    completion.complete(null);
                } else {
                    completion.completeExceptionally(failure);
                }
            });
        } catch (RejectedExecutionException e) {
            completion.completeExceptionally(e);
        }
        return completion;
    }

    /** Number of tracked connection states (visible for tests/diagnostics). */
    int activeConnectionCount() {
        return connections.size();
    }

    /** Test hook: whether the socket has an outbound transfer awaiting ACK. */
    boolean hasPendingOutboundTransfer(SSLSocket socket) {
        ConnectionState state = connections.get(socket);
        return state != null && state.outboundInit != null;
    }

    /** Test hook: whether the socket has an inbound transfer awaiting our ACK. */
    boolean hasPendingInboundTransfer(SSLSocket socket) {
        ConnectionState state = connections.get(socket);
        return state != null && state.receivedInit != null;
    }

    /**
     * Opens an outbound direct P2P TLS connection to {@code host:port},
     * registers its connection state, and starts exactly one reader thread
     * that dispatches inbound frames until the socket closes.
     *
     * @return the handshaked {@link SSLSocket}; send frames via
     *         {@link #sendFrame(SSLSocket, PrivateFrame)} so writes stay serialized
     *         and transfer state stays consistent.
     */
    SSLSocket connectToPeer(String host, int port) throws IOException {
        if (!running) {
            throw new IllegalStateException("PrivateChatService is not running");
        }
        SSLSocket socket = peer.connect(host, port);
        synchronized (this) {
            if (!running) {
                // Lost the race with stop(): never register a connection on a
                // stopped service; close the socket so no reader is leaked.
                closeQuietly(socket);
                throw new IOException("PrivateChatService stopped during connect");
            }
            ConnectionState state = new ConnectionState(socket, true);
            connections.put(socket, state);

            Thread reader = new Thread(() -> outboundReadLoop(state),
                    "PrivateChatService-Reader-" + socket.getPort());
            reader.setDaemon(true);
            readerThreads.add(reader);
            reader.start();
        }

        notifyConnectionOpened(socket);
        return socket;
    }

    /** Resolves the recipient through Member 2 before opening the direct TLS connection. */
    public CompletableFuture<TransferResult> sendPrivateText(
            String senderId, String recipientUserId, String text) {
        return sendPrivateText(senderId, recipientUserId, text,
                PrivateChatInitiationContext.ROOM_PRIVATE_DM);
    }

    public CompletableFuture<TransferResult> sendPrivateText(
            String senderId, String recipientUserId, String text,
            PrivateChatInitiationContext context) {
        if (text == null || text.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Message must not be blank"));
        }
        byte[] content = text.getBytes(StandardCharsets.UTF_8);
        if (content.length > MAX_PRIVATE_TEXT_BYTES) {
            return CompletableFuture.failedFuture(new IllegalArgumentException(
                    "Private text exceeds the 64 KiB limit"));
        }
        return submitPrivateTransferUsingEndpointStrategy(senderId, recipientUserId,
                PrivateFrame.TransferType.TEXT, null, content, context);
    }

    /** Resolves the recipient through Member 2 before opening the direct TLS connection. */
    public CompletableFuture<TransferResult> sendPrivateFile(
            String senderId, String recipientUserId, Path sourceFile) {
        return sendPrivateFile(senderId, recipientUserId, sourceFile,
                PrivateChatInitiationContext.ROOM_PRIVATE_DM);
    }

    public CompletableFuture<TransferResult> sendPrivateFile(
            String senderId, String recipientUserId, Path sourceFile,
            PrivateChatInitiationContext context) {
        if (sourceFile == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("File must not be null"));
        }
        return submitPrivateTransferUsingEndpointStrategy(senderId, recipientUserId,
                PrivateFrame.TransferType.FILE, sourceFile, null, context);
    }

    /** Direct-endpoint overload retained for package-level transport tests. */
    CompletableFuture<TransferResult> sendPrivateText(
            String host, int port, String senderId, String recipientUserId, String text) {
        if (text == null || text.isBlank()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Message must not be blank"));
        }
        byte[] content = text.getBytes(StandardCharsets.UTF_8);
        if (content.length > MAX_PRIVATE_TEXT_BYTES) {
            return CompletableFuture.failedFuture(new IllegalArgumentException(
                    "Private text exceeds the 64 KiB limit"));
        }
        return submitPrivateTransfer(host, port, senderId, recipientUserId,
                PrivateFrame.TransferType.TEXT, null, content);
    }

    /** Direct-endpoint overload retained for package-level transport tests. */
    CompletableFuture<TransferResult> sendPrivateFile(
            String host, int port, String senderId, String recipientUserId, Path sourceFile) {
        if (sourceFile == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("File must not be null"));
        }
        return submitPrivateTransfer(host, port, senderId, recipientUserId,
                PrivateFrame.TransferType.FILE, sourceFile, null);
    }

    private CompletableFuture<TransferResult> submitPrivateTransferUsingEndpointStrategy(
            String senderId, String recipientUserId, PrivateFrame.TransferType type,
            Path sourceFile, byte[] textBytes, PrivateChatInitiationContext context) {
        if (!running) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("PrivateChatService is not running"));
        }
        if (senderId == null || senderId.isBlank()
                || senderId.getBytes(StandardCharsets.UTF_8).length > PrivateFrameCodec.MAX_SENDER_ID_BYTES) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid sender ID"));
        }
        if (!senderId.trim().equals(authenticatedUserId)) {
            return CompletableFuture.failedFuture(new SecurityException(
                    "Sender ID does not match the authenticated local session"));
        }
        if (recipientUserId == null || recipientUserId.isBlank()
                || recipientUserId.getBytes(StandardCharsets.UTF_8).length
                        > PrivateFrameCodec.MAX_SENDER_ID_BYTES) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid recipient user ID"));
        }
        try {
            requireResolver(context);
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }

        ExecutorService executor = outboundExecutor;
        if (executor == null || executor.isShutdown()) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("PrivateChatService outbound worker is unavailable"));
        }

        CompletableFuture<TransferResult> completion = new CompletableFuture<>();
        completion.whenComplete((result, error) -> {
            if (completion.isCancelled()) {
                closeCancelledOutboundOperation(completion);
            }
        });
        try {
            executor.execute(() -> {
                try {
                    PeerEndpoint endpoint = resolvePeerEndpoint(recipientUserId.trim(), context);
                    if (completion.isCancelled()) {
                        return;
                    }
                    if (endpoint == null || !endpoint.isPlausible()) {
                        throw new IllegalStateException("Peer endpoint could not be resolved");
                    }
                    runPrivateTransfer(endpoint.host().trim(), endpoint.tlsPort(),
                            senderId.trim(), recipientUserId.trim(), type,
                            sourceFile, textBytes, completion);
                } catch (RuntimeException e) {
                    completion.completeExceptionally(e);
                }
            });
        } catch (RejectedExecutionException e) {
            completion.completeExceptionally(e);
        }
        return completion;
    }

    private CompletableFuture<TransferResult> submitPrivateTransfer(
            String host, int port, String senderId, String recipientUserId,
            PrivateFrame.TransferType type,
            Path sourceFile, byte[] textBytes) {
        if (!running) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("PrivateChatService is not running"));
        }
        if (host == null || host.isBlank() || port < 1 || port > 65535) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid peer endpoint"));
        }
        if (senderId == null || senderId.isBlank()
                || senderId.getBytes(StandardCharsets.UTF_8).length > PrivateFrameCodec.MAX_SENDER_ID_BYTES) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid sender ID"));
        }
        if (!senderId.trim().equals(authenticatedUserId)) {
            return CompletableFuture.failedFuture(new SecurityException(
                    "Sender ID does not match the authenticated local session"));
        }
        if (recipientUserId == null || recipientUserId.isBlank()
                || recipientUserId.getBytes(StandardCharsets.UTF_8).length
                        > PrivateFrameCodec.MAX_SENDER_ID_BYTES) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid recipient user ID"));
        }

        CompletableFuture<TransferResult> completion = new CompletableFuture<>();
        completion.whenComplete((result, error) -> {
            if (completion.isCancelled()) {
                closeCancelledOutboundOperation(completion);
            }
        });
        ExecutorService executor = outboundExecutor;
        if (executor == null || executor.isShutdown()) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("PrivateChatService outbound worker is unavailable"));
        }
        try {
            executor.execute(() -> runPrivateTransfer(
                    host.trim(), port, senderId.trim(), recipientUserId.trim(),
                    type, sourceFile, textBytes, completion));
        } catch (RejectedExecutionException e) {
            completion.completeExceptionally(e);
        }
        return completion;
    }

    /** Resolves strictly through the endpoint source associated with the selected entry point. */
    private void requireResolver(PrivateChatInitiationContext context) {
        if (context == null) {
            throw new IllegalArgumentException("Private chat initiation context is required");
        }
        if (context == PrivateChatInitiationContext.ROOM_PRIVATE_DM
                && peerLookupGateway == null) {
            throw new IllegalStateException("Room-based peer lookup service is unavailable");
        }
        if (context == PrivateChatInitiationContext.ROOMLESS_DIRECT_CHAT
                && presenceService == null) {
            throw new IllegalStateException("LAN peer presence is unavailable");
        }
    }

    private PeerEndpoint resolvePeerEndpoint(
            String userId, PrivateChatInitiationContext context) {
        requireResolver(context);
        if (context == PrivateChatInitiationContext.ROOMLESS_DIRECT_CHAT) {
            PeerStatus peer = presenceService.getPeerStatus(userId).orElse(null);
            if (peer == null || !peer.online()) {
                throw new IllegalStateException("Peer is not currently online in LAN presence");
            }
            PeerEndpoint endpoint = new PeerEndpoint(peer.ip(), peer.tlsPort());
            if (!endpoint.isPlausible()) {
                throw new IllegalStateException("LAN presence returned an invalid peer endpoint");
            }
            return endpoint;
        }
        try {
            CompletableFuture<PeerEndpoint> lookup = peerLookupGateway.lookup(userId);
            if (lookup == null) {
                throw new IllegalStateException("Peer lookup returned no result");
            }
            PeerEndpoint endpoint = lookup.get(5, TimeUnit.SECONDS);
            if (endpoint == null || !endpoint.isPlausible()) {
                throw new IllegalStateException("Peer lookup returned an invalid endpoint");
            }
            return endpoint;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Peer lookup interrupted", e);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException("Peer lookup failed", cause);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new IllegalStateException("Peer lookup timed out", e);
        }
    }

    private void runPrivateTransfer(
            String host, int port, String senderId, String recipientUserId,
            PrivateFrame.TransferType type,
            Path sourceFile, byte[] textBytes, CompletableFuture<TransferResult> completion) {
        SSLSocket socket = null;
        ConnectionState state = null;
        try {
            PrivateFileTransfer.PreparedFile prepared = type == PrivateFrame.TransferType.FILE
                    ? PrivateFileTransfer.preflightOutbound(sourceFile, maxFileSizeBytes)
                    : null;
            byte[] content = type == PrivateFrame.TransferType.TEXT
                    ? textBytes.clone() : null;
            long totalBytes = type == PrivateFrame.TransferType.FILE
                    ? prepared.sizeBytes() : content.length;
            String fileName = type == PrivateFrame.TransferType.FILE ? prepared.fileName() : null;
            String sha256 = type == PrivateFrame.TransferType.FILE
                    ? prepared.sha256Hex() : new CryptoHelper().computeSha256(content);

            byte[] keyBytes = new byte[SESSION_KEY_BYTES];
            SECURE_RANDOM.nextBytes(keyBytes);
            PrivateTransferSession session = new PrivateTransferSession(
                    new CryptoHelper(), new SecretKeySpec(keyBytes, "AES"));

            socket = connectToPeer(host, port);
            trackOutboundOperation(completion, socket);
            if (completion.isCancelled()) {
                return;
            }
            verifyPeerIdentity(socket, recipientUserId);
            state = requireState(socket);
            state.outboundCompletion = completion;
            state.outboundType = type;
            state.outboundFileName = fileName;
            state.outboundTotalBytes = totalBytes;
            state.outboundPlainBytes = 0;
            SSLSocket managedSocket = socket;
            ConnectionState managedState = state;
            completion.whenComplete((result, error) -> cleanupConnection(managedState));

            PrivateFrame init = PrivateFrame.init(type, senderId, fileName, totalBytes,
                    sha256, keyBytes);
            java.util.Arrays.fill(keyBytes, (byte) 0);
            sendFrame(socket, init);
            if (type == PrivateFrame.TransferType.TEXT) {
                PrivateTransferSession.EncryptedPayload encrypted = session.encryptChunk(content);
                sendFrame(socket, PrivateFrame.chunk(0, encrypted.iv(), encrypted.ciphertext()));
                state.outboundPlainBytes = content.length;
                notifyTransferProgress(socket, new TransferProgress(
                        TransferDirection.OUTBOUND, type, null, content.length, totalBytes));
            } else {
                PrivateFileTransfer.verifyUnchanged(prepared);
                PrivateFileTransfer.forEachChunk(prepared, PrivateFileTransfer.CHUNK_SIZE_BYTES,
                        (chunk, sequence, length) -> {
                            sendEncryptedChunk(managedSocket, session, sequence, chunk);
                            managedState.outboundPlainBytes += length;
                            notifyTransferProgress(managedSocket, new TransferProgress(
                                    TransferDirection.OUTBOUND, type, fileName,
                                    managedState.outboundPlainBytes, totalBytes));
                        });
            }
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            if (state != null) {
                cleanupConnection(state);
            } else if (socket != null) {
                closeQuietly(socket);
            }
            completion.completeExceptionally(e);
        }
    }

    /**
     * Sends a frame on a managed socket, serialized against all other writers
     * on the same socket.
     *
     * <p>Transfer-aware behavior:</p>
     * <ul>
     *   <li>{@code TRANSFER_INIT}: validated (one active transfer per
     *       connection; FILE size within the documented 25 MB limit) and
     *       tracked as the outbound transfer pending the peer's
     *       {@code TRANSFER_ACK}. State marking and the wire write are atomic
     *       under {@code writeLock}; a failed send rolls the state back.</li>
     *   <li>{@code DATA_CHUNK}: requires an active outbound transfer; the
     *       sequence number must be contiguous. Validation, the socket write,
     *       and counter updates all happen atomically under
     *       {@code synchronized(state)} so an inbound ACK cannot complete the
     *       transfer before the final chunk's bytes are counted.</li>
     *   <li>{@code TRANSFER_ACK}: routed through the same serialized
     *       send-and-complete path as {@link #sendTransferAck}, so direct ACK
     *       frames cannot bypass inbound transfer-state cleanup.</li>
     * </ul>
     *
     * <p>Lock ordering is always {@code writeLock -> synchronized(state)};
     * reader threads never acquire {@code writeLock}, so no deadlock cycle
     * exists.</p>
     */
    void sendFrame(SSLSocket socket, PrivateFrame frame) throws IOException {
        ConnectionState state = requireState(socket);
        Objects.requireNonNull(frame, "PrivateFrame must not be null");

        switch (frame.getType()) {
            case TRANSFER_INIT -> {
                sendTransferInit(state, frame);
                return;
            }
            case TRANSFER_ACK -> {
                sendAckFrame(state, frame);
                return;
            }
            default -> { }
        }

        state.writeLock.lock();
        try {
            if (frame.getType() == PrivateFrame.Type.DATA_CHUNK) {
                // Validation, write, and counter update are atomic with respect
                // to ACK handling, which also needs synchronized(state).
                synchronized (state) {
                    if (state.outboundInit == null) {
                        throw new IllegalStateException(
                                "DATA_CHUNK requires an active outbound transfer; send TRANSFER_INIT first");
                    }
                    if (frame.getSequenceNumber() != state.outboundNextSequence) {
                        throw new IllegalStateException("outbound DATA_CHUNK sequence "
                                + frame.getSequenceNumber() + " is not contiguous; expected "
                                + state.outboundNextSequence);
                    }
                    peer.sendFrame(state.socket, frame);
                    state.sentCipherBytes += frame.getEncryptedPayload().length;
                    state.outboundNextSequence++;
                }
            } else {
                peer.sendFrame(state.socket, frame);
            }
        } finally {
            state.writeLock.unlock();
        }
    }

    /**
     * Sends a {@code TRANSFER_ACK} on a managed socket. The ACK wire write and
     * the inbound-transfer state cleanup are serialized together: the state is
     * cleared only after the ACK has been successfully sent, so a fast peer's
     * next {@code TRANSFER_INIT} cannot hit stale state. When this side
     * received the active inbound transfer, the preserved <em>encrypted</em>
     * byte count is reported via {@link Listener#onTransferComplete} exactly
     * once, outside all locks.
     */
    void sendTransferAck(SSLSocket socket, PrivateFrame.AckStatus status, String message)
            throws IOException {
        ConnectionState state = requireState(socket);
        sendAckFrame(state, PrivateFrame.ack(status, message));
    }

    /**
     * Encrypts one plaintext file chunk with the caller-supplied session key
     * and sends it as a {@code DATA_CHUNK} frame (sequence number, fresh IV,
     * AES-256-GCM ciphertext — the existing wire format already carries all
     * three fields). Requires an active outbound transfer, exactly like
     * {@link #sendFrame}.
     *
     * <p>This performs encryption only; session-key establishment remains an
     * unresolved team decision, so callers must supply an already-established
     * {@link PrivateTransferSession}.</p>
     */
    void sendEncryptedChunk(SSLSocket socket, PrivateTransferSession session,
                            int sequenceNumber, byte[] plaintextChunk)
            throws IOException, GeneralSecurityException {
        Objects.requireNonNull(session, "PrivateTransferSession must not be null");
        PrivateTransferSession.EncryptedPayload encrypted = session.encryptChunk(plaintextChunk);
        sendFrame(socket, PrivateFrame.chunk(sequenceNumber, encrypted.iv(), encrypted.ciphertext()));
    }

    /** Public decryption is denied until a verified peer session exists. */
    public byte[] decryptChunk(PrivateFrame frame, PrivateTransferSession session)
            throws GeneralSecurityException {
        throw payloadTransferUnavailable();
    }

    /** Low-level primitive; not an authorized application receive path. */
    byte[] decryptChunkUnverified(PrivateFrame frame, PrivateTransferSession session)
            throws GeneralSecurityException {
        Objects.requireNonNull(frame, "frame must not be null");
        Objects.requireNonNull(session, "PrivateTransferSession must not be null");
        if (frame.getType() != PrivateFrame.Type.DATA_CHUNK) {
            throw new IllegalArgumentException("frame must be DATA_CHUNK");
        }
        return session.decryptChunk(frame.getIv(), frame.getEncryptedPayload());
    }

    /** Public file sending is denied until peer identity and key exchange exist. */
    public void sendEncryptedFile(SSLSocket socket, PrivateTransferSession session,
                                  PrivateFrame initFrame, Path file)
            throws IOException, GeneralSecurityException {
        throw payloadTransferUnavailable();
    }

    /** Package-scoped transport primitive; preflights and rechecks source metadata. */
    void sendEncryptedFileUnverified(SSLSocket socket, PrivateTransferSession session,
                                     PrivateFrame initFrame, Path file)
            throws IOException, GeneralSecurityException {
        Objects.requireNonNull(session, "PrivateTransferSession must not be null");
        Objects.requireNonNull(initFrame, "initFrame must not be null");
        Objects.requireNonNull(file, "file must not be null");
        if (initFrame.getType() != PrivateFrame.Type.TRANSFER_INIT) {
            throw new IllegalArgumentException("initFrame must be TRANSFER_INIT");
        }
        if (initFrame.getTransferType() != PrivateFrame.TransferType.FILE) {
            throw new IllegalArgumentException("initFrame must describe a FILE transfer");
        }
        PrivateFileTransfer.PreparedFile prepared =
                PrivateFileTransfer.preflightOutbound(file, maxFileSizeBytes);
        if (!prepared.fileName().equals(initFrame.getFileName())
                || prepared.sizeBytes() != initFrame.getFileSizeBytes()
                || initFrame.getSha256Hex() == null
                || !prepared.sha256Hex().equalsIgnoreCase(initFrame.getSha256Hex())) {
            throw new IllegalArgumentException(
                    "TRANSFER_INIT metadata does not match the measured source file");
        }
        PrivateFileTransfer.verifyUnchanged(prepared);
        sendFrame(socket, initFrame);
        try {
            PrivateFileTransfer.forEachChunk(prepared, PrivateFileTransfer.CHUNK_SIZE_BYTES,
                    (chunk, sequence, length) ->
                            sendEncryptedChunk(socket, session, sequence, chunk));
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            ConnectionState state = connections.get(socket);
            if (state != null) {
                cleanupConnection(state);
            }
            throw e;
        }
    }

    /** Public chunk acceptance is denied and cleans up any caller-owned temp file. */
    public void acceptEncryptedChunk(PrivateFrame frame, PrivateTransferSession session,
                                     PrivateFileTransfer.Reassembler reassembler)
            throws IOException, GeneralSecurityException {
        if (reassembler != null) {
            reassembler.abort();
        }
        throw payloadTransferUnavailable();
    }

    void acceptEncryptedChunkUnverified(PrivateFrame frame, PrivateTransferSession session,
                                        PrivateFileTransfer.Reassembler reassembler)
            throws IOException, GeneralSecurityException {
        Objects.requireNonNull(reassembler, "reassembler must not be null");
        byte[] plaintext = decryptChunkUnverified(frame, session);
        reassembler.acceptChunk(frame.getSequenceNumber(), plaintext);
    }

    /** Public inbound completion is denied until peer authorization is implemented. */
    public Path completeInboundFile(SSLSocket socket,
                                    PrivateFileTransfer.Reassembler reassembler)
            throws IOException {
        if (reassembler != null) {
            reassembler.abort();
        }
        throw payloadTransferUnavailable();
    }

    Path completeInboundFileUnverified(SSLSocket socket,
                                       PrivateFileTransfer.Reassembler reassembler)
            throws IOException {
        Objects.requireNonNull(reassembler, "Reassembler must not be null");
        ConnectionState state = requireState(socket);
        PrivateFrame initFrame = state.receivedInit;
        if (initFrame == null) {
            reassembler.abort();
            throw new IllegalStateException("No active inbound transfer on this socket");
        }

        Path published;
        try {
            validateInboundFileMetadata(initFrame, reassembler);
            published = reassembler.complete();
        } catch (GeneralSecurityException e) {
            reassembler.abort();
            sendFailureAck(socket, isChecksumFailure(e)
                    ? PrivateFrame.AckStatus.FAILED_CHECKSUM
                    : PrivateFrame.AckStatus.FAILED_SECURITY);
            return null;
        } catch (IOException | RuntimeException e) {
            reassembler.abort();
            sendFailureAckQuietly(socket);
            throw e;
        }

        sendAckFrame(state, PrivateFrame.ack(
                PrivateFrame.AckStatus.SUCCESS, "SHA-256 verified"), initFrame);
        notifyPrivateFileReceived(socket, initFrame, published, reassembler.transferId());
        return published;
    }

    private static void validateInboundFileMetadata(
            PrivateFrame initFrame,
            PrivateFileTransfer.Reassembler reassembler) throws GeneralSecurityException {
        String safeInitName = PrivateFileTransfer.sanitizeFileName(initFrame.getFileName());
        if (initFrame.getType() != PrivateFrame.Type.TRANSFER_INIT
                || initFrame.getTransferType() != PrivateFrame.TransferType.FILE
                || safeInitName == null
                || !safeInitName.equals(reassembler.fileName())
                || initFrame.getFileSizeBytes() != reassembler.declaredSize()
                || initFrame.getSha256Hex() == null
                || !initFrame.getSha256Hex().equalsIgnoreCase(reassembler.expectedSha256())) {
            throw new GeneralSecurityException(
                    "Reassembler metadata does not match the active TRANSFER_INIT");
        }
    }

    private static boolean isChecksumFailure(GeneralSecurityException e) {
        String m = e.getMessage();
        return m != null && m.toLowerCase(java.util.Locale.ROOT).contains("sha-256");
    }

    private void sendFailureAck(SSLSocket socket, PrivateFrame.AckStatus status) throws IOException {
        sendTransferAck(socket, status, "transfer failed");
    }

    private void sendFailureAckQuietly(SSLSocket socket) {
        try {
            sendTransferAck(socket, PrivateFrame.AckStatus.FAILED_SECURITY, "transfer failed");
        } catch (IOException ignored) {
            // Socket may already be gone; the transfer still fails locally.
        }
    }

    /** Public text sending is denied until peer identity and key exchange exist. */
    public void sendEncryptedText(SSLSocket socket, PrivateTransferSession session,
                                  String senderId, String text, byte[] encryptedSessionKey)
            throws IOException, GeneralSecurityException {
        throw payloadTransferUnavailable();
    }

    void sendEncryptedTextUnverified(SSLSocket socket, PrivateTransferSession session,
                                     String senderId, String text, byte[] encryptedSessionKey)
            throws IOException, GeneralSecurityException {
        Objects.requireNonNull(session, "PrivateTransferSession must not be null");
        Objects.requireNonNull(senderId, "senderId must not be null");
        Objects.requireNonNull(encryptedSessionKey, "encryptedSessionKey must not be null");
        if (senderId.isBlank()) {
            throw new IllegalArgumentException("senderId must not be blank");
        }
        Objects.requireNonNull(text, "text must not be null");
        byte[] plaintext = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String sha256 = new com.sharewithus.crypto.CryptoHelper().computeSha256(plaintext);
        PrivateFrame init = PrivateFrame.init(PrivateFrame.TransferType.TEXT, senderId,
                null, plaintext.length, sha256, encryptedSessionKey);
        sendFrame(socket, init);
        sendEncryptedChunk(socket, session, 0, plaintext);
    }

    /** Public text decryption is denied until peer identity is verified. */
    public String decryptTextChunk(PrivateFrame frame, PrivateTransferSession session)
            throws GeneralSecurityException {
        throw payloadTransferUnavailable();
    }

    String decryptTextChunkUnverified(PrivateFrame frame, PrivateTransferSession session)
            throws GeneralSecurityException {
        byte[] plaintext = decryptChunkUnverified(frame, session);
        return new String(plaintext, java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * Shared serialized path for outbound ACK frames: writes the frame and
     * concludes any received inbound transfer atomically under
     * {@code writeLock -> synchronized(state)}. If the write fails, inbound
     * state is preserved so the ACK can be retried.
     */
    private void sendAckFrame(ConnectionState state, PrivateFrame ackFrame) throws IOException {
        sendAckFrame(state, ackFrame, null);
    }

    private void sendAckFrame(ConnectionState state, PrivateFrame ackFrame,
                              PrivateFrame expectedInbound) throws IOException {
        PrivateFrame completed = null;
        long totalCipherBytes = 0;

        state.writeLock.lock();
        try {
            synchronized (state) {
                if (expectedInbound != null && state.receivedInit != expectedInbound) {
                    throw new IOException("Inbound transfer is no longer active");
                }
                peer.sendFrame(state.socket, ackFrame);
                if (state.receivedInit != null) {
                    completed = state.receivedInit;
                    // Capture the count BEFORE resetting state.
                    totalCipherBytes = state.receivedCipherBytes;
                    state.receivedInit = null;
                    state.inboundNextSequence = 0;
                    state.receivedCipherBytes = 0;
                    disarmTransferTimeout(state.socket);
                }
            }
        } finally {
            state.writeLock.unlock();
        }

        if (completed != null) {
            notifyTransferComplete(state.socket, completed, totalCipherBytes);
        }
    }

    // ------------------------------------------------------------------
    // Inbound path: the peer's per-socket worker is the only reader.
    // ------------------------------------------------------------------

    private void onPeerFrame(PrivateFrame frame, SSLSocket socket) {
        if (!running) {
            return;
        }
        if (socket.isClosed()) {
            connections.remove(socket);
            return;
        }
        ConnectionState state = connections.computeIfAbsent(socket,
                s -> new ConnectionState(s, false));
        dispatchFrame(state, frame);
    }

    // ------------------------------------------------------------------
    // Outbound path: exactly one reader thread per outbound socket.
    // ------------------------------------------------------------------

    private void outboundReadLoop(ConnectionState state) {
        try {
            while (running && !state.socket.isClosed()) {
                PrivateFrame frame = peer.receiveFrame(state.socket);
                if (frame == null) {
                    break; // Clean EOF
                }
                dispatchFrame(state, frame);
            }
        } catch (IOException e) {
            // Remote close, TLS reset, or socket shutdown: normal teardown path.
        } finally {
            cleanupConnection(state);
        }
    }

    private void cleanupConnection(ConnectionState state) {
        readerThreads.remove(Thread.currentThread());
        connections.remove(state.socket, state);
        CompletableFuture<Boolean> pendingApproval =
                pendingPeerApprovals.remove(state.socket);
        if (pendingApproval != null) {
            pendingApproval.cancel(false);
        }
        if (!state.closeNotified.compareAndSet(false, true)) {
            closeQuietly(state.socket);
            return;
        }
        CompletableFuture<TransferResult> pending;
        InboundPayload inbound;
        synchronized (state) {
            pending = state.outboundCompletion;
            inbound = state.inboundPayload;
            state.outboundCompletion = null;
            state.inboundPayload = null;
            state.receivedInit = null;
            state.inboundNextSequence = 0;
            state.receivedCipherBytes = 0;
            state.outboundInit = null;
            state.outboundNextSequence = 0;
            state.sentCipherBytes = 0;
        }
        if (inbound != null && inbound.reassembler != null) {
            inbound.reassembler.abort();
        }
        disarmTransferTimeout(state.socket);
        closeQuietly(state.socket);
        if (pending != null) {
            pending.completeExceptionally(
                    new IOException("TLS connection closed before transfer acknowledgement"));
        }
        notifyConnectionClosed(state.socket);
    }

    private void onInboundConnectionOpened(SSLSocket socket) {
        if (!running) {
            closeQuietly(socket);
            return;
        }
        ConnectionState state = new ConnectionState(socket, false);
        if (connections.putIfAbsent(socket, state) != null) {
            return;
        }
        notifyConnectionOpened(socket);
    }

    private void onInboundConnectionClosed(SSLSocket socket) {
        ConnectionState state = connections.get(socket);
        if (state != null && !state.outbound) {
            cleanupConnection(state);
        }
    }

    // ------------------------------------------------------------------
    // Frame dispatch (serialized per socket by construction).
    // ------------------------------------------------------------------

    private void dispatchFrame(ConnectionState state, PrivateFrame frame) {
        switch (frame.getType()) {
            case TRANSFER_INIT -> handleTransferInit(state, frame);
            case DATA_CHUNK -> handleDataChunk(state, frame);
            case TRANSFER_ACK -> handleTransferAck(state, frame);
        }
    }

    private void handleTransferInit(ConnectionState state, PrivateFrame frame) {
        String error = null;
        synchronized (state) {
            if (state.hasActiveTransfer()) {
                error = "TRANSFER_INIT received while a transfer is already active";
            } else if (frame.getTransferType() == PrivateFrame.TransferType.FILE
                    && frame.getFileSizeBytes() > maxFileSizeBytes) {
                error = "TRANSFER_INIT fileSizeBytes " + frame.getFileSizeBytes()
                        + " exceeds configured limit of " + maxFileSizeBytes + " bytes";
            }
        }
        if (error != null) {
            protocolError(state, error);
            return;
        }

        boolean applicationSession = authenticatedUserId != null;
        if (applicationSession) {
            try {
                verifyPeerIdentity(state.socket, frame.getSenderId());
            } catch (IOException | RuntimeException e) {
                rejectUnverifiedConnection(state, safeReason(e));
                return;
            }
        }
        synchronized (state) {
            if (!running || state.hasActiveTransfer()) {
                error = "Connection stopped or transfer state changed during peer verification";
            } else {
                state.receivedInit = frame;
                state.inboundNextSequence = 0;
                state.receivedCipherBytes = 0;
            }
        }
        if (error != null) {
            protocolError(state, error);
            return;
        }
        armTransferTimeout(state.socket);
        notifyTransferInit(state.socket, frame);
        if (applicationSession) {
            startPrivateInbound(state, frame);
        }
    }

    private void verifyPeerIdentity(SSLSocket socket, String peerUserId) throws IOException {
        final String fingerprint;
        try {
            java.security.cert.Certificate[] certificates = socket.getSession().getPeerCertificates();
            if (certificates.length == 0
                    || !(certificates[0] instanceof java.security.cert.X509Certificate certificate)) {
                throw new GeneralSecurityException("Peer did not present an X.509 certificate");
            }
            fingerprint = PeerTrustStore.fingerprint(certificate);
        } catch (GeneralSecurityException | javax.net.ssl.SSLPeerUnverifiedException e) {
            throw new IOException("Could not verify the peer TLS certificate", e);
        }

        if (peerTrustStore.matches(peerUserId, fingerprint)) {
            notifyPeerIdentityVerified(socket, peerUserId, fingerprint);
            return;
        }

        StatusListener status = statusListener;
        if (status == null) {
            throw new SecurityException("Peer certificate is not pinned and no approval UI is available");
        }
        String previousFingerprint = peerTrustStore.findFingerprint(peerUserId).orElse(null);
        CompletableFuture<Boolean> approval = status.requestPeerTrust(
                peerUserId, fingerprint, previousFingerprint);
        if (approval == null) {
            throw new IOException("Peer identity approval could not be requested");
        }
        CompletableFuture<Boolean> existing = pendingPeerApprovals.putIfAbsent(socket, approval);
        if (existing != null) {
            approval.cancel(false);
            throw new IOException("A peer identity approval is already pending for this connection");
        }
        final boolean approved;
        try {
            approved = approval.get(peerTrustApprovalTimeoutMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            approval.cancel(false);
            throw new IOException("Peer identity approval was interrupted", e);
        } catch (java.util.concurrent.TimeoutException e) {
            approval.cancel(false);
            throw new IOException("Peer identity approval timed out", e);
        } catch (CancellationException e) {
            throw new IOException("Peer identity approval was cancelled", e);
        } catch (ExecutionException e) {
            throw new IOException("Peer identity approval did not complete", e);
        } finally {
            pendingPeerApprovals.remove(socket, approval);
        }
        if (!running || socket.isClosed()) {
            throw new IOException("Connection ended before peer identity approval completed");
        }
        if (!approved) {
            throw new SecurityException("Peer certificate was not approved for user " + peerUserId);
        }

        peerTrustStore.trust(peerUserId, fingerprint);
        if (!peerTrustStore.matches(peerUserId, fingerprint)) {
            throw new IOException("Approved peer certificate could not be pinned");
        }
        notifyPeerIdentityVerified(socket, peerUserId, fingerprint);
    }

    private void trackOutboundOperation(CompletableFuture<?> completion, SSLSocket socket) {
        outboundOperationSockets.put(completion, socket);
        completion.whenComplete((result, error) -> {
            outboundOperationSockets.remove(completion, socket);
            if (completion.isCancelled()) {
                closeCancelledOutboundOperation(completion, socket);
            }
        });
        if (completion.isCancelled()) {
            closeCancelledOutboundOperation(completion, socket);
        }
    }

    private void closeCancelledOutboundOperation(CompletableFuture<?> completion) {
        SSLSocket socket = outboundOperationSockets.get(completion);
        if (socket != null) {
            closeCancelledOutboundOperation(completion, socket);
        }
    }

    private void closeCancelledOutboundOperation(
            CompletableFuture<?> completion, SSLSocket socket) {
        ConnectionState state = connections.get(socket);
        if (state != null) {
            cleanupConnection(state);
        } else {
            closeQuietly(socket);
        }
        outboundOperationSockets.remove(completion, socket);
    }

    private void rejectUnverifiedConnection(ConnectionState state, String reason) {
        try {
            sendAckFrame(state, PrivateFrame.ack(
                    PrivateFrame.AckStatus.FAILED_SECURITY, "Peer identity verification failed"));
        } catch (IOException e) {
            reason = reason + "; rejection acknowledgement could not be sent";
        }
        notifyProtocolError(state.socket, reason);
        cleanupConnection(state);
    }

    private void handleDataChunk(ConnectionState state, PrivateFrame frame) {
        String error = null;
        synchronized (state) {
            if (state.receivedInit == null) {
                error = "DATA_CHUNK received without an active TRANSFER_INIT";
            } else if (frame.getSequenceNumber() != state.inboundNextSequence) {
                error = "out-of-order DATA_CHUNK sequence " + frame.getSequenceNumber()
                        + ", expected " + state.inboundNextSequence;
            } else {
                state.inboundNextSequence++;
                state.receivedCipherBytes += frame.getEncryptedPayload().length;
            }
        }
        if (error != null) {
            protocolError(state, error);
            return;
        }
        notifyDataChunk(state.socket, frame);
        if (authenticatedUserId != null) {
            processPrivateChunk(state, frame);
        }
    }

    private void startPrivateInbound(ConnectionState state, PrivateFrame init) {
        byte[] keyBytes = init.getEncryptedSessionKey();
        if (keyBytes == null || keyBytes.length != SESSION_KEY_BYTES
                    || init.getSha256Hex() == null
                || !init.getSha256Hex().matches("(?i)[0-9a-f]{64}")) {
            rejectPrivateInbound(state, PrivateFrame.AckStatus.FAILED_SECURITY,
                    "Invalid private transfer initialization");
            return;
        }

        PrivateFileTransfer.Reassembler reassembler = null;
        try {
            if (init.getTransferType() == PrivateFrame.TransferType.TEXT
                    && (init.getFileSizeBytes() <= 0
                    || init.getFileSizeBytes() > MAX_PRIVATE_TEXT_BYTES)) {
                throw new GeneralSecurityException("Private text size is outside the allowed range");
            }
            if (init.getTransferType() == PrivateFrame.TransferType.FILE) {
                String safeName = PrivateFileTransfer.sanitizeFileName(init.getFileName());
                if (safeName == null) {
                    throw new GeneralSecurityException("Unsafe private filename");
                }
                Path inbox = Path.of(appProperties.getStorage().getDir())
                        .toAbsolutePath().normalize().resolve("private-inbox");
                reassembler = PrivateFileTransfer.Reassembler.beginWithUniqueTargetName(
                        inbox, safeName, uniqueInboundName(inbox, safeName),
                        init.getFileSizeBytes(), init.getSha256Hex(), maxFileSizeBytes);
            }
            PrivateTransferSession session = new PrivateTransferSession(
                    new CryptoHelper(), new SecretKeySpec(keyBytes, "AES"));
            InboundPayload inbound = new InboundPayload(init, session, reassembler);
            state.inboundPayload = inbound;

            if (init.getTransferType() == PrivateFrame.TransferType.FILE
                    && init.getFileSizeBytes() == 0) {
                finishPrivateFile(state, inbound);
            }
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            if (reassembler != null) {
                reassembler.abort();
            }
            rejectPrivateInbound(state, PrivateFrame.AckStatus.FAILED_SECURITY, safeReason(e));
        } finally {
            java.util.Arrays.fill(keyBytes, (byte) 0);
        }
    }

    private static String uniqueInboundName(Path directory, String fileName) {
        if (!Files.exists(directory.resolve(fileName))) {
            return fileName;
        }
        int dot = fileName.lastIndexOf('.');
        String stem = dot > 0 ? fileName.substring(0, dot) : fileName;
        String extension = dot > 0 ? fileName.substring(dot) : "";
        int suffix = 1;
        String candidate;
        do {
            candidate = stem + " (" + suffix++ + ")" + extension;
        } while (Files.exists(directory.resolve(candidate)));
        return candidate;
    }

    private void processPrivateChunk(ConnectionState state, PrivateFrame frame) {
        InboundPayload inbound = state.inboundPayload;
        if (inbound == null) {
            rejectPrivateInbound(state, PrivateFrame.AckStatus.FAILED_SECURITY,
                    "No authorized private transfer context");
            return;
        }
        try {
            byte[] plaintext = inbound.session.decryptChunk(
                    frame.getIv(), frame.getEncryptedPayload());
            if (inbound.receivedBytes + plaintext.length > inbound.init.getFileSizeBytes()) {
                throw new GeneralSecurityException("Chunk exceeds declared payload size");
            }
            if (inbound.init.getTransferType() == PrivateFrame.TransferType.FILE) {
                inbound.reassembler.acceptChunk(frame.getSequenceNumber(), plaintext);
            } else {
                inbound.text.write(plaintext);
            }
            inbound.receivedBytes += plaintext.length;
            notifyTransferProgress(state.socket, new TransferProgress(
                    TransferDirection.INBOUND, inbound.init.getTransferType(),
                    inbound.init.getFileName(), inbound.receivedBytes,
                    inbound.init.getFileSizeBytes()));

            if (inbound.receivedBytes == inbound.init.getFileSizeBytes()) {
                if (inbound.init.getTransferType() == PrivateFrame.TransferType.FILE) {
                    finishPrivateFile(state, inbound);
                } else {
                    finishPrivateText(state, inbound);
                }
            }
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            rejectPrivateInbound(state,
                    e.getMessage() != null && e.getMessage().toLowerCase(java.util.Locale.ROOT)
                            .contains("sha-256")
                            ? PrivateFrame.AckStatus.FAILED_CHECKSUM
                            : PrivateFrame.AckStatus.FAILED_SECURITY,
                    safeReason(e));
        }
    }

    private void finishPrivateFile(ConnectionState state, InboundPayload inbound) {
        try {
            state.inboundPayload = null;
            Path published = completeInboundFileUnverified(state.socket, inbound.reassembler);
            if (published == null) {
                notifyProtocolError(state.socket, "Private file SHA-256 verification failed");
            } else {
                notifyTransferProgress(state.socket, new TransferProgress(
                        TransferDirection.INBOUND, PrivateFrame.TransferType.FILE,
                        inbound.reassembler.fileName(), inbound.init.getFileSizeBytes(),
                        inbound.init.getFileSizeBytes()));
            }
        } catch (IOException | RuntimeException e) {
            inbound.reassembler.abort();
            state.inboundPayload = null;
            notifyProtocolError(state.socket, safeReason(e));
        }
    }

    private void finishPrivateText(ConnectionState state, InboundPayload inbound)
            throws IOException, GeneralSecurityException {
        byte[] plaintext = inbound.text.toByteArray();
        if (plaintext.length != inbound.init.getFileSizeBytes()
                || !new CryptoHelper().computeSha256(plaintext)
                        .equalsIgnoreCase(inbound.init.getSha256Hex())) {
            state.inboundPayload = null;
            sendTransferAck(state.socket, PrivateFrame.AckStatus.FAILED_CHECKSUM,
                    "Private text SHA-256 verification failed");
            notifyProtocolError(state.socket, "Private text SHA-256 verification failed");
            return;
        }
        String text = StandardCharsets.UTF_8.newDecoder()
                .decode(java.nio.ByteBuffer.wrap(plaintext)).toString();
        state.inboundPayload = null;
        sendTransferAck(state.socket, PrivateFrame.AckStatus.SUCCESS, "Text verified");
        notifyPrivateTextReceived(state.socket, inbound.init.getSenderId(), text);
    }

    private void rejectPrivateInbound(ConnectionState state,
                                      PrivateFrame.AckStatus status,
                                      String reason) {
        InboundPayload inbound = state.inboundPayload;
        state.inboundPayload = null;
        if (inbound != null && inbound.reassembler != null) {
            inbound.reassembler.abort();
        }
        if (state.receivedInit != null) {
            try {
                sendTransferAck(state.socket, status, "Private transfer rejected");
            } catch (IOException e) {
                cleanupConnection(state);
            }
        }
        notifyProtocolError(state.socket, reason);
    }

    private static String safeReason(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank()
                ? error.getClass().getSimpleName() : message;
    }

    private void handleTransferAck(ConnectionState state, PrivateFrame frame) {
        PrivateFrame completed = null;
        long totalCipherBytes = 0;
        long totalPlainBytes = 0;
        CompletableFuture<TransferResult> completion = null;
        synchronized (state) {
            if (state.outboundInit != null) {
                // Complete the outbound transfer exactly once: the field is
                // cleared before the callback, so duplicate ACKs cannot
                // retrigger completion.
                completed = state.outboundInit;
                totalCipherBytes = state.sentCipherBytes;
                totalPlainBytes = state.outboundPlainBytes;
                completion = state.outboundCompletion;
                state.outboundCompletion = null;
                state.outboundInit = null;
                state.outboundNextSequence = 0;
                state.sentCipherBytes = 0;
                state.outboundType = null;
                state.outboundFileName = null;
                state.outboundTotalBytes = 0;
                state.outboundPlainBytes = 0;
                disarmTransferTimeout(state.socket);
            }
        }
        if (completed != null) {
            notifyTransferComplete(state.socket, completed, totalCipherBytes);
        }
        notifyTransferAck(state.socket, frame);
        if (completion != null) {
            completion.complete(new TransferResult(
                    frame.getStatus(), totalPlainBytes, frame.getMessage()));
        }
    }

    // ------------------------------------------------------------------
    // Outbound send-path transfer tracking.
    // ------------------------------------------------------------------

    private void sendTransferInit(ConnectionState state, PrivateFrame frame) throws IOException {
        // State validation/marking and the wire write both happen under
        // writeLock so no DATA_CHUNK can be written before this INIT.
        state.writeLock.lock();
        try {
            synchronized (state) {
                if (state.hasActiveTransfer()) {
                    throw new IllegalStateException(
                            "Connection already has an active transfer; one transfer per connection");
                }
                // The documented 25 MB limit applies to private FILE transfers;
                // TEXT messages carry no such restriction.
                if (frame.getTransferType() == PrivateFrame.TransferType.FILE
                        && frame.getFileSizeBytes() > maxFileSizeBytes) {
                    throw new IllegalArgumentException("TRANSFER_INIT fileSizeBytes "
                            + frame.getFileSizeBytes() + " exceeds configured limit of "
                            + maxFileSizeBytes + " bytes");
                }
                state.outboundInit = frame;
                state.outboundNextSequence = 0;
                state.sentCipherBytes = 0;
                armTransferTimeout(state.socket);

                try {
                    peer.sendFrame(state.socket, frame);
                } catch (IOException | RuntimeException e) {
                    // Roll back the pending transfer so state stays consistent.
                    if (state.outboundInit == frame) {
                        state.outboundInit = null;
                        state.outboundNextSequence = 0;
                        state.sentCipherBytes = 0;
                        disarmTransferTimeout(state.socket);
                    }
                    throw e;
                }
            }
        } finally {
            state.writeLock.unlock();
        }
    }

    /**
     * Protocol violation on a received frame: notify the listener, then close
     * the connection. Always invoked outside {@code synchronized(state)}.
     * State is removed immediately; socket close terminates whichever reader
     * owns the socket.
     */
    private void protocolError(ConnectionState state, String reason) {
        try {
            notifyProtocolError(state.socket, reason);
        } finally {
            cleanupConnection(state);
        }
    }

    private void notifyConnectionOpened(SSLSocket socket) {
        Listener internal = listener;
        if (internal != null) {
            internal.onConnectionOpened(socket);
        }
        StatusListener status = statusListener;
        if (status != null) {
            status.onConnectionOpened(socket);
        }
    }

    private void notifyConnectionClosed(SSLSocket socket) {
        Listener internal = listener;
        if (internal != null) {
            internal.onConnectionClosed(socket);
        }
        StatusListener status = statusListener;
        if (status != null) {
            status.onConnectionClosed(socket);
        }
    }

    private void notifyPeerIdentityVerified(SSLSocket socket, String userId, String fingerprint) {
        StatusListener status = statusListener;
        if (status != null) {
            status.onPeerIdentityVerified(socket, userId, fingerprint);
        }
    }

    private void notifyTransferInit(SSLSocket socket, PrivateFrame frame) {
        Listener internal = listener;
        if (internal != null) {
            internal.onTransferInit(socket, frame);
        }
        StatusListener status = statusListener;
        if (status != null) {
            status.onTransferInit(socket, new TransferSummary(
                    frame.getTransferType(),
                    frame.getFileSizeBytes(),
                    PrivateFileTransfer.sanitizeFileName(frame.getFileName())));
        }
    }

    private void notifyDataChunk(SSLSocket socket, PrivateFrame frame) {
        Listener internal = listener;
        if (internal != null) {
            internal.onDataChunk(socket, frame);
        }
        StatusListener status = statusListener;
        if (status != null) {
            status.onDataChunk(socket, frame.getSequenceNumber());
        }
    }

    private void notifyTransferAck(SSLSocket socket, PrivateFrame frame) {
        Listener internal = listener;
        if (internal != null) {
            internal.onTransferAck(socket, frame);
        }
        StatusListener status = statusListener;
        if (status != null) {
            status.onTransferAck(socket, frame.getStatus());
        }
    }

    private void notifyTransferComplete(SSLSocket socket, PrivateFrame initFrame, long byteCount) {
        Listener internal = listener;
        if (internal != null) {
            internal.onTransferComplete(socket, initFrame, byteCount);
        }
        StatusListener status = statusListener;
        if (status != null) {
            status.onTransferComplete(socket, initFrame.getTransferType(), byteCount);
        }
    }

    private void notifyTransferProgress(SSLSocket socket, TransferProgress progress) {
        StatusListener status = statusListener;
        if (status != null) {
            status.onTransferProgress(socket, progress);
        }
    }

    private void notifyPrivateTextReceived(SSLSocket socket, String senderId, String text) {
        StatusListener status = statusListener;
        if (status != null) {
            status.onPrivateTextReceived(socket, senderId, text);
        }
    }

    private void notifyPrivateFileReceived(SSLSocket socket, PrivateFrame initFrame,
                                           Path published, String transferId) {
        Listener internal = listener;
        if (internal != null) {
            internal.onPrivateFileReceived(socket, initFrame, published, transferId);
        }
        StatusListener status = statusListener;
        if (status != null) {
            status.onPrivateFileReceived(socket, new ReceivedFileSummary(
                    published,
                    PrivateFileTransfer.sanitizeFileName(initFrame.getFileName()),
                    initFrame.getSha256Hex(),
                    transferId));
        }
    }

    private void notifyProtocolError(SSLSocket socket, String reason) {
        Listener internal = listener;
        if (internal != null) {
            internal.onProtocolError(socket, reason);
        }
        StatusListener status = statusListener;
        if (status != null) {
            status.onProtocolError(socket, reason);
        }
    }

    private static SecurityException payloadTransferUnavailable() {
        return new SecurityException("Private payload operations are disabled until "
                + "peer identity verification and session-key exchange are implemented");
    }

    private ConnectionState requireState(SSLSocket socket) {
        ConnectionState state = connections.get(socket);
        if (state == null) {
            throw new IllegalArgumentException("Socket is not managed by this PrivateChatService");
        }
        return state;
    }

    private static void closeQuietly(java.io.Closeable socket) {
        try {
            if (socket != null) {
                socket.close();
            }
        } catch (IOException ignored) {
        }
    }
}
