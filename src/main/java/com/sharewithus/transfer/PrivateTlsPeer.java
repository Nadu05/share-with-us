package com.sharewithus.transfer;

import com.sharewithus.config.AppProperties;
import com.sharewithus.crypto.TlsKeyStoreManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.io.InputStream;
import java.security.GeneralSecurityException;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Direct P2P TLS 1.3 Peer for TCP 5001 private transfers (Member 4).
 *
 * Provides:
 * - Server: {@link SSLServerSocket} listener bound to the configured TLS port.
 * - Client: Outbound {@link SSLSocket} connections to remote peers.
 * - Worker thread management for concurrent incoming transfers.
 * - Integration with {@link PrivateFrameCodec} for protocol framing.
 * - Clean start and graceful shutdown.
 *
 * <p><b>Unresolved integration requirement:</b> peer certificate authentication for
 * self-signed certificates is not yet defined by the project. This class performs the
 * TLS 1.3 handshake but does not by itself authenticate a peer's identity; the trust
 * policy must be decided by the team leader and supplied via the {@link SSLContext}
 * used to construct this peer.</p>
 */
public class PrivateTlsPeer {

    private static final Logger log = LoggerFactory.getLogger(PrivateTlsPeer.class);

    public static final String TLS_PROTOCOL_VERSION = "TLSv1.3";
    private static final String[] ENABLED_PROTOCOLS = new String[]{TLS_PROTOCOL_VERSION};

    /**
     * Read timeout applied while a TLS handshake is in progress. Reset to 0
     * (infinite) after a successful handshake so frame transfers are not bounded
     * by this timeout.
     */
    private static final int HANDSHAKE_TIMEOUT_MS = 10_000;

    @FunctionalInterface
    public interface FrameHandler {
        void handleFrame(PrivateFrame frame, SSLSocket socket) throws IOException;
    }

    /**
     * Lifecycle callbacks for accepted TLS sockets. A completed TLS handshake
     * does not establish a verified peer identity.
     */
    public interface ConnectionListener {
        default void onConnectionOpened(SSLSocket socket) { }
        default void onConnectionClosed(SSLSocket socket) { }
    }

    private final int port;
    private final PrivateFrameCodec codec;
    private final SSLContext sslContext;
    private final AppProperties appProperties;

    private SSLServerSocket serverSocket;
    private ExecutorService listenerExecutor;
    private ExecutorService workerExecutor;
    private final Set<SSLSocket> activeSockets = ConcurrentHashMap.newKeySet();
    private volatile boolean running = false;
    private volatile FrameHandler frameHandler;
    private volatile ConnectionListener connectionListener;

    public PrivateTlsPeer(AppProperties appProperties, PrivateFrameCodec codec, SSLContext sslContext) {
        this(
                Objects.requireNonNull(appProperties, "AppProperties must not be null").getPorts().getTls(),
                codec,
                sslContext,
                appProperties
        );
    }

    public PrivateTlsPeer(AppProperties appProperties, PrivateFrameCodec codec, TlsKeyStoreManager keyStoreManager) throws GeneralSecurityException, IOException {
        this(
                Objects.requireNonNull(appProperties, "AppProperties must not be null").getPorts().getTls(),
                codec,
                Objects.requireNonNull(keyStoreManager, "TlsKeyStoreManager must not be null").createSslContext(),
                appProperties
        );
    }

    public PrivateTlsPeer(int port, PrivateFrameCodec codec, SSLContext sslContext) {
        this(port, codec, sslContext, null);
    }

    public PrivateTlsPeer(int port, PrivateFrameCodec codec, TlsKeyStoreManager keyStoreManager) throws GeneralSecurityException, IOException {
        this(
                port,
                codec,
                Objects.requireNonNull(keyStoreManager, "TlsKeyStoreManager must not be null").createSslContext(),
                null
        );
    }

    public PrivateTlsPeer(int port, PrivateFrameCodec codec, SSLContext sslContext, AppProperties appProperties) {
        this.port = port;
        this.codec = Objects.requireNonNull(codec, "PrivateFrameCodec must not be null");
        this.sslContext = Objects.requireNonNull(sslContext, "SSLContext must not be null");
        this.appProperties = appProperties;
    }

    /**
     * Registers a callback handler for incoming frames received on this peer's listener.
     */
    public void setFrameHandler(FrameHandler frameHandler) {
        this.frameHandler = frameHandler;
    }

    public void setConnectionListener(ConnectionListener connectionListener) {
        this.connectionListener = connectionListener;
    }

    /**
     * Starts the SSLServerSocket listener on a background thread.
     */
    public synchronized void start() throws IOException {
        if (running) {
            return;
        }

        SSLServerSocketFactory ssf = sslContext.getServerSocketFactory();
        serverSocket = (SSLServerSocket) ssf.createServerSocket(port);
        try {
            serverSocket.setEnabledProtocols(ENABLED_PROTOCOLS);
            running = true;

            int boundPort = serverSocket.getLocalPort();
            listenerExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "PrivateTlsPeer-Listener-" + boundPort);
                t.setDaemon(true);
                return t;
            });

            workerExecutor = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "PrivateTlsPeer-Worker");
                t.setDaemon(true);
                return t;
            });

            listenerExecutor.submit(this::acceptLoop);
        } catch (RuntimeException e) {
            // start() failed after binding or creating executors: release everything.
            running = false;
            closeQuietly(serverSocket);
            serverSocket = null;
            shutdownExecutorsNow();
            throw e;
        }
    }

    private void shutdownExecutorsNow() {
        if (listenerExecutor != null) {
            listenerExecutor.shutdownNow();
        }
        if (workerExecutor != null) {
            workerExecutor.shutdownNow();
        }
    }

    private void acceptLoop() {
        while (running && serverSocket != null && !serverSocket.isClosed()) {
            try {
                SSLSocket clientSocket = (SSLSocket) serverSocket.accept();
                if (!running) {
                    // Shutdown raced with accept(): do not hand the socket to workers.
                    closeQuietly(clientSocket);
                    break;
                }
                // Bound the handshake so stalled peers cannot hold worker threads forever.
                clientSocket.setSoTimeout(handshakeTimeoutMs());
                clientSocket.setEnabledProtocols(ENABLED_PROTOCOLS);
                activeSockets.add(clientSocket);
                try {
                    workerExecutor.submit(() -> handleIncomingConnection(clientSocket));
                } catch (RejectedExecutionException e) {
                    // Worker pool was shut down concurrently; close the accepted socket.
                    activeSockets.remove(clientSocket);
                    closeQuietly(clientSocket);
                    if (!running) {
                        break;
                    }
                }
            } catch (IOException e) {
                if (!running || (serverSocket != null && serverSocket.isClosed())) {
                    break; // Clean shutdown
                }
                log.debug("TLS accept loop encountered an I/O error", e);
            }
        }
    }

    private int handshakeTimeoutMs() {
        return appProperties != null
                ? (int) Math.max(1L, appProperties.getSecurity().getHandshakeTimeoutMs())
                : HANDSHAKE_TIMEOUT_MS;
    }

    private int connectTimeoutMs() {
        return appProperties != null
                ? (int) Math.max(1L, appProperties.getSecurity().getConnectTimeoutMs())
                : HANDSHAKE_TIMEOUT_MS;
    }

    private void handleIncomingConnection(SSLSocket socket) {
        ConnectionListener activeConnectionListener = null;
        boolean connectionOpened = false;
        try {
            socket.startHandshake();
            // Handshake succeeded: lift the handshake timeout so frame transfers
            // are not bounded by it.
            socket.setSoTimeout(0);
            activeConnectionListener = connectionListener;
            if (activeConnectionListener != null) {
                connectionOpened = true;
                activeConnectionListener.onConnectionOpened(socket);
            }
            InputStream in = socket.getInputStream();
            while (running && !socket.isClosed()) {
                PrivateFrame frame = codec.decode(in);
                if (frame == null) {
                    break; // Clean EOF
                }
                if (frameHandler != null) {
                    frameHandler.handleFrame(frame, socket);
                }
            }
        } catch (IOException e) {
            // Safe handling of remote peer disconnects, TLS resets, or socket closure.
            log.debug("Incoming TLS connection closed: {}", e.toString());
        } catch (Exception e) {
            // Unexpected failure (e.g. frame handler or codec bug). Log without frame
            // contents or key material; the connection is closed in finally.
            log.warn("Unexpected error while handling incoming TLS connection", e);
        } finally {
            activeSockets.remove(socket);
            try {
                if (connectionOpened) {
                    activeConnectionListener.onConnectionClosed(socket);
                }
            } catch (RuntimeException e) {
                log.warn("Inbound TLS connection-close callback failed", e);
            } finally {
                closeQuietly(socket);
            }
        }
    }

    private static void closeQuietly(java.io.Closeable socket) {
        try {
            if (socket != null) {
                socket.close();
            }
        } catch (IOException ignored) {
        }
    }

    /**
     * Gracefully stops the listener, closes active sockets, and terminates thread pools.
     */
    public synchronized void stop() {
        if (!running) {
            return;
        }
        running = false;

        if (serverSocket != null) {
            closeQuietly(serverSocket);
        }

        for (SSLSocket socket : activeSockets) {
            closeQuietly(socket);
        }
        activeSockets.clear();

        if (listenerExecutor != null) {
            listenerExecutor.shutdownNow();
            try {
                if (!listenerExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                    log.warn("TLS listener thread did not terminate within 2 seconds");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (workerExecutor != null) {
            workerExecutor.shutdown();
            try {
                if (!workerExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                    workerExecutor.shutdownNow();
                }
            } catch (InterruptedException e) {
                workerExecutor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Establishes an outbound direct P2P TLS 1.3 connection to a remote peer.
     *
     * <p>The TLS handshake only encrypts the channel; it does not by itself
     * authenticate the remote peer's identity. Peer certificate trust for
     * self-signed certificates is an unresolved integration requirement (see class
     * documentation), so the {@link SSLContext} supplied at construction determines
     * whether the remote certificate is accepted.</p>
     *
     * @param host recipient LAN IP
     * @param port recipient TLS port
     * @return a handshaked {@link SSLSocket}
     * @throws IOException if connection or TLS handshake fails
     */
    public SSLSocket connect(String host, int port) throws IOException {
        SSLSocket socket = null;

        try {
            SSLSocketFactory sf = sslContext.getSocketFactory();
            socket = (SSLSocket) sf.createSocket();
            socket.setEnabledProtocols(ENABLED_PROTOCOLS);
            // Finite, configurable TCP connect timeout instead of relying on
            // the OS-level blocking connect.
            socket.connect(new java.net.InetSocketAddress(host, port), connectTimeoutMs());
            // Bound the handshake; lifted on success so frame I/O is unbounded.
            socket.setSoTimeout(handshakeTimeoutMs());
            socket.startHandshake();
            socket.setSoTimeout(0);

            return socket;
        } catch (IOException e) {
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException closeException) {
                    e.addSuppressed(closeException);
                }
            }
            throw e;
        }
    }
    /**
     * Encodes and transmits a PrivateFrame over an open SSLSocket.
     */
    public void sendFrame(SSLSocket socket, PrivateFrame frame) throws IOException {
        codec.encode(frame, socket.getOutputStream());
        socket.getOutputStream().flush();
    }

    /**
     * Reads a PrivateFrame from an open SSLSocket.
     */
    public PrivateFrame receiveFrame(SSLSocket socket) throws IOException {
        return codec.decode(socket.getInputStream());
    }

    public boolean isRunning() {
        return running;
    }

    public int getPort() {
        if (serverSocket != null && !serverSocket.isClosed()) {
            return serverSocket.getLocalPort();
        }
        return port;
    }

    public AppProperties getAppProperties() {
        return appProperties;
    }
}
