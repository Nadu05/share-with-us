package com.sharewithus.gateway;

import com.sharewithus.common.NetworkLifecycleListener;
import com.sharewithus.common.UserSession;
import com.sharewithus.config.AppProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Hand-built HTTP/1.1 download gateway directly on java.net.ServerSocket (no Spring Web / Tomcat).
 */
@Service
public class HttpGatewayServer implements NetworkLifecycleListener {

    private static final Logger log = LoggerFactory.getLogger(HttpGatewayServer.class);
    private static final int WORKER_THREADS = 16;
    private static final int CLIENT_SO_TIMEOUT_MS = 10_000;

    private final HttpRouter router = new HttpRouter();

    private volatile boolean running;
    private ServerSocket serverSocket;
    private ExecutorService workerPool;
    private Thread acceptThread;

    public HttpGatewayServer(DownloadRouteHandler downloadRouteHandler) {
        router.registerExact("/download", Set.of("GET", "HEAD"), downloadRouteHandler);
    }

    @Override
    public void onAuthenticated(UserSession session, AppProperties properties) {
        start(properties.getPorts().getHttp());
    }

    @Override
    public void onSignOut() {
        stop();
    }

    public synchronized void start(int port) {
        if (running) {
            return;
        }
        try {
            serverSocket = new ServerSocket(port);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to bind HTTP Gateway ServerSocket on port " + port, ex);
        }

        AtomicInteger threadIds = new AtomicInteger(1);
        workerPool = Executors.newFixedThreadPool(WORKER_THREADS, runnable -> {
            Thread t = new Thread(runnable, "http-gateway-worker-" + threadIds.getAndIncrement());
            t.setDaemon(true);
            return t;
        });

        running = true;
        acceptThread = new Thread(this::acceptLoop, "http-gateway-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        log.info("HttpGatewayServer listening on port {}", serverSocket.getLocalPort());
    }

    @PreDestroy
    public synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            serverSocket = null;
        }
        if (workerPool != null) {
            workerPool.shutdownNow();
            workerPool = null;
        }
        acceptThread = null;
    }

    public boolean isRunning() {
        return running;
    }

    public int getBoundPort() {
        ServerSocket ss = this.serverSocket;
        return ss != null ? ss.getLocalPort() : -1;
    }

    public HttpRouter getRouter() {
        return router;
    }

    private void acceptLoop() {
        while (running) {
            ServerSocket ss = this.serverSocket;
            if (ss == null || ss.isClosed()) {
                break;
            }
            try {
                Socket client = ss.accept();
                ExecutorService pool = this.workerPool;
                if (pool != null && !pool.isShutdown()) {
                    pool.submit(() -> handleClient(client));
                } else {
                    client.close();
                }
            } catch (IOException ex) {
                if (running) {
                    log.warn("HttpGatewayServer accept error: {}", ex.getMessage());
                }
            }
        }
    }

    private void handleClient(Socket client) {
        try (Socket socket = client) {
            socket.setSoTimeout(CLIENT_SO_TIMEOUT_MS);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();

            try {
                HttpRequest request = HttpRequestParser.parse(in);
                router.dispatch(request, out);
            } catch (HttpRequestParser.BadRequestException badReq) {
                HttpResponseWriter.writeText(out, 400, "Bad Request", badReq.getMessage(), null, false);
            } catch (SocketTimeoutException timeout) {
                HttpResponseWriter.writeText(out, 408, "Request Timeout", "Request timed out.", null, false);
            } finally {
                finishGracefully(socket, in);
            }
        } catch (IOException ex) {
            log.debug("HTTP client connection closed: {}", ex.getMessage());
        }
    }

    /**
     * Half-closes the output stream so the client receives EOF after the HTTP response,
     * and drains any unread request bytes (e.g., after an early 400 parse failure) so the
     * OS TCP stack does not emit RST while unread data remains in the receive buffer.
     */
    private static void finishGracefully(Socket socket, InputStream in) {
        try {
            if (!socket.isClosed() && !socket.isOutputShutdown()) {
                socket.shutdownOutput();
            }
            if (!socket.isClosed() && !socket.isInputShutdown()) {
                socket.setSoTimeout(250);
                byte[] discard = new byte[1024];
                int totalDiscarded = 0;
                int read;
                while (totalDiscarded < HttpRequestParser.MAX_HEADER_BYTES
                        && (read = in.read(discard)) != -1) {
                    totalDiscarded += read;
                }
            }
        } catch (IOException ignored) {
            // Peer already closed or timed out waiting for peer FIN
        }
    }
}
