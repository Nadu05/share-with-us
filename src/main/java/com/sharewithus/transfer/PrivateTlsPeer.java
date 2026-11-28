package com.sharewithus.transfer;

import com.sharewithus.config.AppProperties;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
 */
public class PrivateTlsPeer {

    public static final String TLS_PROTOCOL_VERSION = "TLSv1.3";
    private static final String[] ENABLED_PROTOCOLS = new String[]{TLS_PROTOCOL_VERSION};

    @FunctionalInterface
    public interface FrameHandler {
        void handleFrame(PrivateFrame frame, SSLSocket socket) throws IOException;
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

    public PrivateTlsPeer(AppProperties appProperties, PrivateFrameCodec codec, SSLContext sslContext) {
        this(
                Objects.requireNonNull(appProperties, "AppProperties must not be null").getPorts().getTls(),
                codec,
                sslContext,
                appProperties
        );
    }

    public PrivateTlsPeer(int port, PrivateFrameCodec codec, SSLContext sslContext) {
        this(port, codec, sslContext, null);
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

    /**
     * Starts the SSLServerSocket listener on a background thread.
     */
    public synchronized void start() throws IOException {
        if (running) {
            return;
        }

        SSLServerSocketFactory ssf = sslContext.getServerSocketFactory();
        serverSocket = (SSLServerSocket) ssf.createServerSocket(port);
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
    }

    private void acceptLoop() {
        while (running && serverSocket != null && !serverSocket.isClosed()) {
            try {
                SSLSocket clientSocket = (SSLSocket) serverSocket.accept();
                clientSocket.setEnabledProtocols(ENABLED_PROTOCOLS);
                activeSockets.add(clientSocket);
                workerExecutor.submit(() -> handleIncomingConnection(clientSocket));
            } catch (IOException e) {
                if (!running || (serverSocket != null && serverSocket.isClosed())) {
                    break; // Clean shutdown
                }
            }
        }
    }

    private void handleIncomingConnection(SSLSocket socket) {
        try {
            socket.startHandshake();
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
        } catch (IOException ignored) {
            // Safe handling of remote peer disconnects or network resets
        } finally {
            activeSockets.remove(socket);
            try {
                if (!socket.isClosed()) {
                    socket.close();
                }
            } catch (IOException ignored) {
            }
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
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
        }

        for (SSLSocket socket : activeSockets) {
            try {
                if (!socket.isClosed()) {
                    socket.close();
                }
            } catch (IOException ignored) {
            }
        }
        activeSockets.clear();

        if (listenerExecutor != null) {
            listenerExecutor.shutdownNow();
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
     * @param host recipient LAN IP
     * @param port recipient TLS port
     * @return an authenticated and handshaked {@link SSLSocket}
     * @throws IOException if connection or TLS handshake fails
     */
    public SSLSocket connect(String host, int port) throws IOException {
        SSLSocket socket = null;

        try {
            SSLSocketFactory sf = sslContext.getSocketFactory();
            socket = (SSLSocket) sf.createSocket(host, port);
            socket.setEnabledProtocols(ENABLED_PROTOCOLS);
            socket.startHandshake();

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
