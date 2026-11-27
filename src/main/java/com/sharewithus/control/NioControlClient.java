package com.sharewithus.control;

import com.sharewithus.common.MessageType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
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
 * Non-blocking Java NIO client for connecting to a Room Host on TCP 5000.
 */
public class NioControlClient implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(NioControlClient.class);

    private final Map<MessageType, FrameHandler> handlers = new ConcurrentHashMap<>();
    private final Queue<ByteBuffer> writeQueue = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean running = new AtomicBoolean(false);

    private Selector selector;
    private SocketChannel channel;
    private PeerSession session;
    private SelectionKey key;
    private Thread selectorThread;
    private ExecutorService workerPool;

    public void registerHandler(MessageType type, FrameHandler handler) {
        handlers.put(type, handler);
    }

    public synchronized void connect(String host, int port) throws IOException {
        if (running.get()) {
            return;
        }
        selector = Selector.open();
        channel = SocketChannel.open();
        channel.configureBlocking(true);
        channel.connect(new InetSocketAddress(host, port));
        channel.configureBlocking(false);

        session = new PeerSession(channel);
        key = channel.register(selector, SelectionKey.OP_READ, session);

        workerPool = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "nio-client-worker");
            t.setDaemon(true);
            return t;
        });

        running.set(true);
        selectorThread = new Thread(this::runLoop, "nio-client-selector");
        selectorThread.setDaemon(true);
        selectorThread.start();
    }

    public void send(MessageType type, byte[] payload) {
        if (!running.get() || key == null || !key.isValid()) {
            throw new IllegalStateException("Client is not connected");
        }
        writeQueue.offer(FrameCodec.encode(type, payload));
        key.interestOpsOr(SelectionKey.OP_WRITE);
        selector.wakeup();
    }

    public boolean isConnected() {
        return running.get() && channel != null && channel.isConnected();
    }

    private void runLoop() {
        while (running.get()) {
            try {
                selector.select(500);
                Iterator<SelectionKey> keys = selector.selectedKeys().iterator();
                while (keys.hasNext()) {
                    SelectionKey selected = keys.next();
                    keys.remove();
                    if (!selected.isValid()) {
                        continue;
                    }
                    if (selected.isReadable()) {
                        readFrames();
                    } else if (selected.isWritable()) {
                        flushWrites();
                    }
                }
            } catch (IOException e) {
                if (running.get()) {
                    log.debug("Client selector error: {}", e.getMessage());
                    close();
                }
            }
        }
    }

    private void readFrames() throws IOException {
        int read = channel.read(session.getReadBuffer());
        if (read == -1) {
            close();
            return;
        }
        if (read == 0) {
            return;
        }
        List<Frame> frames = FrameCodec.decodeAll(session.getReadBuffer());
        for (Frame frame : frames) {
            FrameHandler handler = handlers.get(frame.type());
            if (handler != null) {
                workerPool.submit(() -> handler.handle(session, frame));
            }
        }
    }

    private void flushWrites() throws IOException {
        while (!writeQueue.isEmpty()) {
            ByteBuffer buf = writeQueue.peek();
            channel.write(buf);
            if (buf.hasRemaining()) {
                return;
            }
            writeQueue.poll();
        }
        if (key != null && key.isValid()) {
            key.interestOpsAnd(~SelectionKey.OP_WRITE);
        }
    }

    @Override
    public synchronized void close() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (selector != null) {
            selector.wakeup();
        }
        try {
            if (channel != null) {
                channel.close();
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
