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
 *       per-socket worker is the single reader for accepted sockets).</li>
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
 * <p><b>Explicitly NOT implemented (pending team-leader confirmation):</b>
 * session-key generation/wrapping/exchange, payload encryption or decryption,
 * PEER_LOOKUP (Member 2), certificate trust policy, private text/file payload
 * semantics, and persistence. No raw key material is ever placed in
 * {@code encryptedSessionKey} by this class.</p>
 */
public class PrivateChatService {

    /**
     * Callbacks for connection and transfer events. All methods are optional;
     * default implementations do nothing. Invoked on peer worker threads
     * (inbound), outbound reader threads, or the caller of send methods —
     * never while holding internal locks.
     */
    public interface Listener {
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
        /** Reason strings never contain payloads, keys, or other secrets. */
        default void onProtocolError(SSLSocket socket, String reason) { }
    }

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

    public PrivateChatService(PrivateTlsPeer peer, AppProperties appProperties) {
        this.peer = Objects.requireNonNull(peer, "PrivateTlsPeer must not be null");
        this.appProperties = Objects.requireNonNull(appProperties, "AppProperties must not be null");
        this.maxFileSizeBytes = appProperties.getFiles().getMaxSizeBytes();
    }

    public synchronized void setListener(Listener listener) {
        this.listener = listener;
    }

    /**
     * Removes {@code listener} only if it is still the registered one.
     * Identity-checked so disposing an older controller can never remove a
     * newer controller's listener. The service itself keeps running —
     * listener removal does not stop sockets or the TLS listener.
     */
    public synchronized boolean removeListener(Listener listener) {
        if (this.listener == listener) {
            this.listener = null;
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
    public synchronized void start() throws IOException {
        if (running) {
            return;
        }
        peer.setFrameHandler(this::onPeerFrame);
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
    public SSLSocket connectToPeer(String host, int port) throws IOException {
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

        Listener l = listener;
        if (l != null) {
            l.onConnectionOpened(socket);
        }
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
    public void sendFrame(SSLSocket socket, PrivateFrame frame) throws IOException {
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
    public void sendTransferAck(SSLSocket socket, PrivateFrame.AckStatus status, String message)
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
    public void sendEncryptedChunk(SSLSocket socket, PrivateTransferSession session,
                                   int sequenceNumber, byte[] plaintextChunk)
            throws IOException, GeneralSecurityException {
        Objects.requireNonNull(session, "PrivateTransferSession must not be null");
        PrivateTransferSession.EncryptedPayload encrypted = session.encryptChunk(plaintextChunk);
        sendFrame(socket, PrivateFrame.chunk(sequenceNumber, encrypted.iv(), encrypted.ciphertext()));
    }

    /**
     * Decrypts and authenticates an inbound {@code DATA_CHUNK} frame's payload
     * using the caller-supplied session key. Returns plaintext only after the
     * GCM tag verifies; tampered ciphertext or a wrong key throw
     * {@link GeneralSecurityException} and no plaintext is exposed.
     */
    public byte[] decryptChunk(PrivateFrame frame, PrivateTransferSession session)
            throws GeneralSecurityException {
        Objects.requireNonNull(frame, "frame must not be null");
        Objects.requireNonNull(session, "PrivateTransferSession must not be null");
        if (frame.getType() != PrivateFrame.Type.DATA_CHUNK) {
            throw new IllegalArgumentException("frame must be DATA_CHUNK");
        }
        return session.decryptChunk(frame.getIv(), frame.getEncryptedPayload());
    }

    /**
     * Sends a whole file as an encrypted private transfer: the caller-built
     * {@code TRANSFER_INIT} frame first (wire-format decisions stay with the
     * caller), then every plaintext chunk from {@link PrivateFileTransfer}
     * encrypted via {@link #sendEncryptedChunk}. Chunk sequence numbers are
     * assigned in file order; the existing per-socket write serialization and
     * outbound transfer-state rules apply unchanged.
     */
    public void sendEncryptedFile(SSLSocket socket, PrivateTransferSession session,
                                  PrivateFrame initFrame, Path file)
            throws IOException, GeneralSecurityException {
        Objects.requireNonNull(initFrame, "initFrame must not be null");
        Objects.requireNonNull(file, "file must not be null");
        if (initFrame.getType() != PrivateFrame.Type.TRANSFER_INIT) {
            throw new IllegalArgumentException("initFrame must be TRANSFER_INIT");
        }
        sendFrame(socket, initFrame);
        PrivateFileTransfer.forEachChunk(file, PrivateFileTransfer.CHUNK_SIZE_BYTES,
                (chunk, sequence, length) -> sendEncryptedChunk(socket, session, sequence, chunk));
    }

    /**
     * Decrypts an inbound {@code DATA_CHUNK} and feeds the plaintext to the
     * caller-managed {@link PrivateFileTransfer.Reassembler}, preserving the
     * existing sequence/size/hash enforcement. The reassembler's lifecycle
     * (created on TRANSFER_INIT, completed/aborted by the caller) is unchanged.
     */
    public void acceptEncryptedChunk(PrivateFrame frame, PrivateTransferSession session,
                                     PrivateFileTransfer.Reassembler reassembler)
            throws IOException, GeneralSecurityException {
        Objects.requireNonNull(reassembler, "reassembler must not be null");
        byte[] plaintext = decryptChunk(frame, session);
        reassembler.acceptChunk(frame.getSequenceNumber(), plaintext);
    }

    /**
     * Shared serialized path for outbound ACK frames: writes the frame and
     * concludes any received inbound transfer atomically under
     * {@code writeLock -> synchronized(state)}. If the write fails, inbound
     * state is preserved so the ACK can be retried.
     */
    private void sendAckFrame(ConnectionState state, PrivateFrame ackFrame) throws IOException {
        PrivateFrame completed = null;
        long totalCipherBytes = 0;

        state.writeLock.lock();
        try {
            synchronized (state) {
                peer.sendFrame(state.socket, ackFrame);
                if (state.receivedInit != null) {
                    completed = state.receivedInit;
                    // Capture the count BEFORE resetting state.
                    totalCipherBytes = state.receivedCipherBytes;
                    state.receivedInit = null;
                    state.inboundNextSequence = 0;
                    state.receivedCipherBytes = 0;
                }
            }
        } finally {
            state.writeLock.unlock();
        }

        Listener l = listener;
        if (l != null && completed != null) {
            l.onTransferComplete(state.socket, completed, totalCipherBytes);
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
        connections.remove(state.socket);
        readerThreads.remove(Thread.currentThread());
        closeQuietly(state.socket);
        Listener l = listener;
        if (l != null) {
            l.onConnectionClosed(state.socket);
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
        Listener l = listener;
        if (l != null) {
            l.onTransferInit(state.socket, frame);
        }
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
        Listener l = listener;
        if (l != null) {
            l.onDataChunk(state.socket, frame);
        }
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
            }
        }
        Listener l = listener;
        if (l != null) {
            if (completed != null) {
                l.onTransferComplete(state.socket, completed, totalCipherBytes);
            }
            l.onTransferAck(state.socket, frame);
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

                try {
                    peer.sendFrame(state.socket, frame);
                } catch (IOException | RuntimeException e) {
                    // Roll back the pending transfer so state stays consistent.
                    if (state.outboundInit == frame) {
                        state.outboundInit = null;
                        state.outboundNextSequence = 0;
                        state.sentCipherBytes = 0;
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
        connections.remove(state.socket);
        try {
            Listener l = listener;
            if (l != null) {
                l.onProtocolError(state.socket, reason);
            }
        } finally {
            // The socket must close even if the listener throws; the
            // exception propagates to the caller's error handling.
            closeQuietly(state.socket);
        }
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
