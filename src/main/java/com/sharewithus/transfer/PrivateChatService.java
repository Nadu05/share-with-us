package com.sharewithus.transfer;

import com.sharewithus.config.AppProperties;

import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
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
 * <p><b>Fail-closed production boundary:</b> the public payload send, decrypt,
 * accept, and completion methods reject calls until a verified peer identity
 * and established session-key contract exist. Raw socket/frame helpers and
 * explicitly unverified primitives are package-scoped; application listeners
 * receive status summaries rather than raw frames or ciphertext. No current
 * production coordinator invokes these primitives.</p>
 *
 * <p>Session-key exchange, certificate trust/identity mapping, the approved
 * private frame protocol, and Member 2's concrete lookup gateway remain
 * unavailable. No raw key material is placed in {@code encryptedSessionKey}
 * by this service.</p>
 */
public class PrivateChatService {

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
        default void onTransferInit(SSLSocket socket, TransferSummary summary) { }
        default void onDataChunk(SSLSocket socket, int sequenceNumber) { }
        default void onTransferAck(SSLSocket socket, PrivateFrame.AckStatus status) { }
        default void onTransferComplete(SSLSocket socket,
                                        PrivateFrame.TransferType type,
                                        long encryptedBytes) { }
        default void onPrivateFileReceived(SSLSocket socket, ReceivedFileSummary summary) { }
        default void onProtocolError(SSLSocket socket, String reason) { }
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
        final AtomicBoolean closeNotified = new AtomicBoolean();

        ConnectionState(SSLSocket socket, boolean outbound) {
            this.socket = socket;
            this.outbound = outbound;
        }

        boolean hasActiveTransfer() {
            return receivedInit != null || outboundInit != null;
        }
    }

    private final PrivateTlsPeer peer;
    private final AppProperties appProperties;
    private final long maxFileSizeBytes;

    private final Map<SSLSocket, ConnectionState> connections = new ConcurrentHashMap<>();
    private final Set<Thread> readerThreads = ConcurrentHashMap.newKeySet();
    private volatile boolean running = false;
    private volatile Listener listener;
    private volatile StatusListener statusListener;

    public PrivateChatService(PrivateTlsPeer peer, AppProperties appProperties) {
        this.peer = Objects.requireNonNull(peer, "PrivateTlsPeer must not be null");
        this.appProperties = Objects.requireNonNull(appProperties, "AppProperties must not be null");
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
            return;
        }
        running = false;

        for (ConnectionState state : connections.values()) {
            if (state.outbound) {
                closeQuietly(state.socket);
            }
        }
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
    }

    public boolean isRunning() {
        return running;
    }

    /** Local TLS port the underlying peer is bound to. */
    public int getPort() {
        return peer.getPort();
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
        if (!state.closeNotified.compareAndSet(false, true)) {
            closeQuietly(state.socket);
            return;
        }
        synchronized (state) {
            state.receivedInit = null;
            state.inboundNextSequence = 0;
            state.receivedCipherBytes = 0;
            state.outboundInit = null;
            state.outboundNextSequence = 0;
            state.sentCipherBytes = 0;
        }
        disarmTransferTimeout(state.socket);
        closeQuietly(state.socket);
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
        // Validation under the state lock; the protocol error is raised only
        // after the lock is released so listener callbacks and socket closing
        // can never deadlock against send paths.
        String error = null;
        synchronized (state) {
            if (state.hasActiveTransfer()) {
                error = "TRANSFER_INIT received while a transfer is already active";
            } else if (frame.getTransferType() == PrivateFrame.TransferType.FILE
                    && frame.getFileSizeBytes() > maxFileSizeBytes) {
                error = "TRANSFER_INIT fileSizeBytes " + frame.getFileSizeBytes()
                        + " exceeds configured limit of " + maxFileSizeBytes + " bytes";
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
    }

    private void handleTransferAck(ConnectionState state, PrivateFrame frame) {
        PrivateFrame completed = null;
        long totalCipherBytes = 0;
        synchronized (state) {
            if (state.outboundInit != null) {
                // Complete the outbound transfer exactly once: the field is
                // cleared before the callback, so duplicate ACKs cannot
                // retrigger completion.
                completed = state.outboundInit;
                totalCipherBytes = state.sentCipherBytes;
                state.outboundInit = null;
                state.outboundNextSequence = 0;
                state.sentCipherBytes = 0;
                disarmTransferTimeout(state.socket);
            }
        }
        if (completed != null) {
            notifyTransferComplete(state.socket, completed, totalCipherBytes);
        }
        notifyTransferAck(state.socket, frame);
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
