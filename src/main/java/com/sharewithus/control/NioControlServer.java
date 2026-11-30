package com.sharewithus.control;

import com.sharewithus.common.MessageType;
import com.sharewithus.config.AppProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Single-Selector Java NIO server for TCP 5000 control, group chat, and file streaming.
 * Dispatches all decoded frames to a worker thread pool so the Selector never blocks.
 */
@Service
public class NioControlServer {

    private static final Logger log = LoggerFactory.getLogger(NioControlServer.class);

    private final int configuredPort;
    private final Map<MessageType, FrameHandler> handlers = new ConcurrentHashMap<>();
    private final Map<SocketChannel, PeerSession> sessions = new ConcurrentHashMap<>();
    private final Queue<SelectionKey> pendingWriteOps = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean running = new AtomicBoolean(false);

    private Selector selector;
    private ServerSocketChannel serverChannel;
    private Thread selectorThread;
    private ExecutorService workerPool;

    private final List<java.util.function.Consumer<PeerSession>> disconnectListeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    @Autowired
    public NioControlServer(AppProperties appProperties) {
        this(appProperties.getPorts().getControl());
    }

    public NioControlServer(int port) {
        this.configuredPort = port;
    }

    public void registerHandler(MessageType type, FrameHandler handler) {
        handlers.put(type, handler);
    }

    public void addDisconnectListener(java.util.function.Consumer<PeerSession> listener) {
        if (listener != null) {
            disconnectListeners.add(listener);
        }
    }

    public void removeDisconnectListener(java.util.function.Consumer<PeerSession> listener) {
        disconnectListeners.remove(listener);
    }

    public synchronized void start() throws IOException {
        if (running.get()) {
            return;
        }
        selector = Selector.open();
        serverChannel = ServerSocketChannel.open();
        serverChannel.configureBlocking(false);
        serverChannel.bind(new InetSocketAddress(configuredPort));
        serverChannel.register(selector, SelectionKey.OP_ACCEPT);

        int poolSize = Math.max(4, Runtime.getRuntime().availableProcessors());
        workerPool = Executors.newFixedThreadPool(poolSize, r -> {
            Thread t = new Thread(r, "nio-control-worker");
            t.setDaemon(true);
            return t;
        });

        running.set(true);
        selectorThread = new Thread(this::runSelectorLoop, "nio-control-selector");
        selectorThread.setDaemon(true);
        selectorThread.start();
        log.info("NioControlServer listening on TCP port {}", getBoundPort());
    }

    public int getBoundPort() {
        if (serverChannel == null) {
            return configuredPort;
        }
        try {
            return ((InetSocketAddress) serverChannel.getLocalAddress()).getPort();
        } catch (IOException e) {
            return configuredPort;
        }
    }

    public boolean isRunning() {
        return running.get();
    }

    public PeerSession getSessionById(String sessionId) {
        if (sessionId == null) {
            return null;
        }
        for (PeerSession session : sessions.values()) {
            if (sessionId.equals(session.getSessionId())) {
                return session;
            }
        }
        return null;
    }

    public java.util.Collection<PeerSession> getActiveSessions() {
        return List.copyOf(sessions.values());
    }

    public void sendToSession(PeerSession session, MessageType type, byte[] payload) {
        if (session == null || !session.getChannel().isOpen()) {
            return;
        }
        session.enqueue(FrameCodec.encode(type, payload));
        SelectionKey key = session.getChannel().keyFor(selector);
        if (key != null && key.isValid()) {
            pendingWriteOps.offer(key);
            selector.wakeup();
        }
    }

    public void sendToSessionId(String sessionId, MessageType type, byte[] payload) {
        PeerSession session = getSessionById(sessionId);
        if (session != null) {
            sendToSession(session, type, payload);
        }
    }

    public void sendToUser(String userId, MessageType type, byte[] payload) {
        if (userId == null) {
            return;
        }
        for (PeerSession session : sessions.values()) {
            if (userId.equals(session.getUserId())) {
                sendToSession(session, type, payload);
            }
        }
    }

    public void sendToUserInRoom(String roomId, String userId, MessageType type, byte[] payload) {
        if (roomId == null || userId == null) {
            return;
        }
        for (PeerSession session : sessions.values()) {
            if (roomId.equals(session.getRoomId()) && userId.equals(session.getUserId())) {
                sendToSession(session, type, payload);
            }
        }
    }

    public void broadcastToRoom(String roomId, MessageType type, byte[] payload, String excludeSessionId) {
        if (roomId == null) {
            return;
        }
        for (PeerSession session : sessions.values()) {
            if (roomId.equals(session.getRoomId())
                    && (excludeSessionId == null || !excludeSessionId.equals(session.getSessionId()))) {
                sendToSession(session, type, payload);
            }
        }
    }

    private void runSelectorLoop() {
        while (running.get()) {
            try {
                enablePendingWriteInterests();
                selector.select(500);

                Iterator<SelectionKey> keys = selector.selectedKeys().iterator();
                while (keys.hasNext()) {
                    SelectionKey key = keys.next();
                    keys.remove();
                    if (!key.isValid()) {
                        continue;
                    }
                    if (key.isAcceptable()) {
                        handleAccept();
                    } else if (key.isReadable()) {
                        handleRead(key);
                    } else if (key.isWritable()) {
                        handleWrite(key);
                    }
                }
            } catch (java.nio.channels.ClosedSelectorException ignored) {
                break;
            } catch (IOException e) {
                if (running.get()) {
                    log.warn("Selector loop error: {}", e.getMessage());
                }
            }
        }
    }

    private void enablePendingWriteInterests() {
        SelectionKey key;
        while ((key = pendingWriteOps.poll()) != null) {
            if (key.isValid()) {
                key.interestOpsOr(SelectionKey.OP_WRITE);
            }
        }
    }

    private void handleAccept() throws IOException {
        SocketChannel client = serverChannel.accept();
        if (client == null) {
            return;
        }
        client.configureBlocking(false);
        PeerSession session = new PeerSession(client);
        sessions.put(client, session);
        client.register(selector, SelectionKey.OP_READ, session);
    }

    private void handleRead(SelectionKey key) {
        PeerSession session = (PeerSession) key.attachment();
        SocketChannel channel = (SocketChannel) key.channel();
        try {
            int bytesRead = channel.read(session.getReadBuffer());
            if (bytesRead == -1) {
                closeSession(key, channel);
                return;
            }
            if (bytesRead == 0) {
                return;
            }

            List<Frame> frames = FrameCodec.decodeAll(session.getReadBuffer());
            for (Frame frame : frames) {
                FrameHandler handler = handlers.get(frame.type());
                if (handler != null) {
                    workerPool.submit(() -> {
                        try {
                            handler.handle(session, frame);
                        } catch (Exception ex) {
                            log.error("Error handling frame {}: {}", frame.type(), ex.getMessage(), ex);
                        }
                    });
                } else {
                    log.debug("No handler registered for {}", frame.type());
                }
            }
        } catch (Exception e) {
            log.debug("Closing session due to read error: {}", e.getMessage());
            closeSession(key, channel);
        }
    }

    private void handleWrite(SelectionKey key) {
        PeerSession session = (PeerSession) key.attachment();
        SocketChannel channel = (SocketChannel) key.channel();
        try {
            Queue<ByteBuffer> queue = session.getWriteQueue();
            while (!queue.isEmpty()) {
                ByteBuffer buf = queue.peek();
                channel.write(buf);
                if (buf.hasRemaining()) {
                    return; // Socket send buffer full; wait for next OP_WRITE
                }
                queue.poll();
            }
            key.interestOpsAnd(~SelectionKey.OP_WRITE);
        } catch (IOException e) {
            closeSession(key, channel);
        }
    }

    private void closeSession(SelectionKey key, SocketChannel channel) {
        PeerSession removed = sessions.remove(channel);
        key.cancel();
        try {
            channel.close();
        } catch (IOException ignored) {
        }
        if (removed != null && workerPool != null && !workerPool.isShutdown()) {
            for (java.util.function.Consumer<PeerSession> listener : disconnectListeners) {
                workerPool.submit(() -> {
                    try {
                        listener.accept(removed);
                    } catch (Exception ignored) {
                    }
                });
            }
        }
    }

    @PreDestroy
    public synchronized void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (selector != null) {
            selector.wakeup();
        }
        for (SocketChannel channel : sessions.keySet()) {
            try {
                channel.close();
            } catch (IOException ignored) {
            }
        }
        sessions.clear();
        try {
            if (serverChannel != null) {
                serverChannel.close();
            }
            if (selector != null) {
                selector.close();
            }
        } catch (IOException ignored) {
        }
        if (workerPool != null) {
            workerPool.shutdownNow();
        }
    }
}
