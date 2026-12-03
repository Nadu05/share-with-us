package com.sharewithus.discovery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharewithus.common.NetworkLifecycleListener;
import com.sharewithus.common.UserSession;
import com.sharewithus.config.AppProperties;
import com.sharewithus.control.NioControlServer;
import com.sharewithus.discovery.model.BeaconPayload;
import com.sharewithus.discovery.model.HostedRoomInfo;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hand-built UDP 5002 discovery broadcaster (every 2000 ms) and listener using {@link DatagramSocket}.
 * Binds post-authentication via {@link NetworkLifecycleListener} and shuts down cleanly on sign-out.
 */
@Service
public class DiscoveryService implements NetworkLifecycleListener {

    private static final Logger log = LoggerFactory.getLogger(DiscoveryService.class);

    public static final int MAX_BEACON_BYTES = 1024;
    private static final String BROADCAST_FALLBACK = "255.255.255.255";

    private final AppProperties appProperties;
    private final PresenceService presenceService;
    private final ObjectMapper objectMapper;
    private final NioControlServer nioControlServer;

    private final ConcurrentHashMap<String, HostedRoomInfo> hostedRooms = new ConcurrentHashMap<>();
    private final Set<Integer> localTargetPorts = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean running = new AtomicBoolean(false);

    private volatile UserSession localSession;
    private volatile AppProperties activeProperties;
    private volatile DatagramSocket socket;
    private volatile ScheduledExecutorService scheduler;
    private volatile Thread listenerThread;
    private volatile boolean broadcastLanEnabled = true;

    @Autowired
    public DiscoveryService(
            AppProperties appProperties,
            PresenceService presenceService,
            @Autowired(required = false) NioControlServer nioControlServer) {
        this(appProperties, presenceService, new ObjectMapper(), nioControlServer);
    }

    public DiscoveryService(AppProperties appProperties, PresenceService presenceService) {
        this(appProperties, presenceService, new ObjectMapper(), null);
    }

    DiscoveryService(AppProperties appProperties, PresenceService presenceService, ObjectMapper objectMapper) {
        this(appProperties, presenceService, objectMapper, null);
    }

    DiscoveryService(
            AppProperties appProperties,
            PresenceService presenceService,
            ObjectMapper objectMapper,
            NioControlServer nioControlServer) {
        this.appProperties = appProperties;
        this.presenceService = presenceService;
        this.objectMapper = objectMapper;
        this.nioControlServer = nioControlServer;
        this.activeProperties = appProperties;
        loadPeerPortsFromSystemProperty();
    }

    @Override
    public synchronized void onAuthenticated(UserSession session, AppProperties properties) {
        start(session, properties != null ? properties : appProperties);
    }

    @Override
    public synchronized void onSignOut() {
        stop();
        presenceService.clear();
    }

    /**
     * Starts UDP discovery broadcaster, listener thread, and presence timeout sweeper.
     */
    public synchronized void start(UserSession session, AppProperties properties) {
        if (session == null || session.userId() == null || session.userId().isBlank()) {
            throw new IllegalArgumentException("Authenticated UserSession is required to start DiscoveryService");
        }
        if (running.get()) {
            stop();
        }

        this.localSession = session;
        this.activeProperties = properties != null ? properties : appProperties;
        loadPeerPortsFromCsv(this.activeProperties.getDiscovery().getPeerPorts());

        int discoveryPort = this.activeProperties.getPorts().getDiscovery();
        long intervalMs = Math.max(50L, this.activeProperties.getDiscovery().getIntervalMs());
        long timeoutMs = Math.max(100L, this.activeProperties.getDiscovery().getTimeoutMs());

        try {
            DatagramSocket boundSocket = new DatagramSocket(null);
            boundSocket.setReuseAddress(true);
            boundSocket.setBroadcast(true);
            boundSocket.bind(new InetSocketAddress(discoveryPort));
            this.socket = boundSocket;
        } catch (SocketException ex) {
            throw new IllegalStateException("Failed to bind UDP discovery socket on port " + discoveryPort, ex);
        }

        running.set(true);

        Thread receiver = new Thread(this::listenLoop, "udp-discovery-listener-" + discoveryPort);
        receiver.setDaemon(true);
        receiver.start();
        this.listenerThread = receiver;

        ScheduledExecutorService exec = Executors.newScheduledThreadPool(2, runnable -> {
            Thread t = new Thread(runnable, "udp-discovery-scheduler-" + discoveryPort);
            t.setDaemon(true);
            return t;
        });
        this.scheduler = exec;

        exec.scheduleAtFixedRate(this::safeBroadcastBeacon, 0L, intervalMs, TimeUnit.MILLISECONDS);
        long sweepIntervalMs = Math.min(1000L, Math.max(50L, timeoutMs / 4L));
        exec.scheduleAtFixedRate(this::safeSweepExpired, sweepIntervalMs, sweepIntervalMs, TimeUnit.MILLISECONDS);

        log.info("UDP DiscoveryService started on port {} (interval={}ms, timeout={}ms)",
                discoveryPort, intervalMs, timeoutMs);
    }

    @PreDestroy
    public synchronized void stop() {
        running.set(false);

        ScheduledExecutorService exec = this.scheduler;
        this.scheduler = null;
        if (exec != null) {
            exec.shutdownNow();
        }

        DatagramSocket sock = this.socket;
        this.socket = null;
        if (sock != null && !sock.isClosed()) {
            sock.close();
        }

        Thread receiver = this.listenerThread;
        this.listenerThread = null;
        if (receiver != null) {
            receiver.interrupt();
        }
    }

    public boolean isRunning() {
        return running.get();
    }

    /**
     * Called by Member 2 when the local user starts hosting a room.
     */
    public void registerHostedRoom(HostedRoomInfo room) {
        if (room == null || room.roomId() == null || room.roomId().isBlank()) {
            return;
        }
        hostedRooms.put(room.roomId().trim(), room);
        triggerImmediateBroadcast();
    }

    /**
     * Called by Member 2 when member count or metadata of a hosted room changes.
     */
    public void updateHostedRoom(HostedRoomInfo room) {
        registerHostedRoom(room);
    }

    /**
     * Called by Member 2 when the local user stops hosting or deletes a room.
     */
    public void unregisterHostedRoom(String roomId) {
        if (roomId == null || roomId.isBlank()) {
            return;
        }
        if (hostedRooms.remove(roomId.trim()) != null) {
            triggerImmediateBroadcast();
        }
    }

    public List<HostedRoomInfo> getHostedRooms() {
        return List.copyOf(hostedRooms.values());
    }

    public int getHostedRoomCount() {
        return hostedRooms.size();
    }

    /**
     * Adds an extra localhost UDP target port for multi-instance single-machine testing.
     */
    public void addLocalTargetPort(int port) {
        if (port >= 1024 && port <= 65535) {
            localTargetPorts.add(port);
        }
    }

    public void setLocalTargetPorts(Collection<Integer> ports) {
        localTargetPorts.clear();
        if (ports != null) {
            for (Integer port : ports) {
                if (port != null) {
                    addLocalTargetPort(port);
                }
            }
        }
    }

    void setBroadcastLanEnabled(boolean enabled) {
        this.broadcastLanEnabled = enabled;
    }

    /**
     * Builds and serializes the current {@link BeaconPayload} to UTF-8 JSON within {@value #MAX_BEACON_BYTES} bytes.
     */
    byte[] serializeCurrentBeacon() throws IOException {
        UserSession session = this.localSession;
        AppProperties props = this.activeProperties != null ? this.activeProperties : this.appProperties;
        if (session == null) {
            throw new IllegalStateException("Cannot serialize beacon without an authenticated user session");
        }

        int controlPort = props.getPorts().getControl();
        if (nioControlServer != null && nioControlServer.isRunning()) {
            int boundPort = nioControlServer.getBoundPort();
            if (boundPort > 0) {
                controlPort = boundPort;
            }
        }

        List<HostedRoomInfo> roomsSnapshot = new ArrayList<>(hostedRooms.values());
        while (true) {
            BeaconPayload payload = new BeaconPayload(
                    BeaconPayload.TYPE_BEACON,
                    session.userId(),
                    session.displayName(),
                    controlPort,
                    props.getPorts().getTls(),
                    props.getPorts().getHttp(),
                    roomsSnapshot,
                    System.currentTimeMillis()
            );
            byte[] bytes = objectMapper.writeValueAsBytes(payload);
            if (bytes.length <= MAX_BEACON_BYTES) {
                return bytes;
            }
            if (roomsSnapshot.isEmpty()) {
                throw new IllegalStateException("Beacon payload exceeds " + MAX_BEACON_BYTES + " bytes");
            }
            roomsSnapshot.remove(roomsSnapshot.size() - 1);
        }
    }

    private void triggerImmediateBroadcast() {
        ScheduledExecutorService exec = this.scheduler;
        if (running.get() && exec != null && !exec.isShutdown()) {
            exec.execute(this::safeBroadcastBeacon);
        }
    }

    private void safeBroadcastBeacon() {
        DatagramSocket sock = this.socket;
        if (!running.get() || sock == null || sock.isClosed() || localSession == null) {
            return;
        }
        try {
            byte[] data = serializeCurrentBeacon();
            int discoveryPort = activeProperties.getPorts().getDiscovery();

            if (broadcastLanEnabled) {
                for (InetAddress broadcastAddress : resolveBroadcastAddresses()) {
                    sendPacket(sock, data, broadcastAddress, discoveryPort);
                }
            }

            if (!localTargetPorts.isEmpty()) {
                InetAddress loopback = InetAddress.getLoopbackAddress();
                for (Integer targetPort : localTargetPorts) {
                    sendPacket(sock, data, loopback, targetPort);
                }
            }

            presenceService.markScanHeartbeat();
        } catch (Exception ex) {
            log.debug("Failed to broadcast UDP discovery beacon: {}", ex.getMessage());
        }
    }

    private void sendPacket(DatagramSocket sock, byte[] data, InetAddress address, int port) {
        try {
            DatagramPacket packet = new DatagramPacket(data, data.length, address, port);
            sock.send(packet);
        } catch (IOException ex) {
            log.debug("Could not send UDP beacon to {}:{}: {}", address.getHostAddress(), port, ex.getMessage());
        }
    }

    private void listenLoop() {
        byte[] buffer = new byte[MAX_BEACON_BYTES];
        while (running.get()) {
            DatagramSocket sock = this.socket;
            if (sock == null || sock.isClosed()) {
                break;
            }
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                sock.receive(packet);
                handleIncomingPacket(packet);
            } catch (SocketException ex) {
                if (!running.get() || sock.isClosed()) {
                    break;
                }
                log.debug("UDP discovery socket error: {}", ex.getMessage());
            } catch (IOException ex) {
                if (!running.get()) {
                    break;
                }
                log.debug("UDP discovery receive error: {}", ex.getMessage());
            }
        }
    }

    private void handleIncomingPacket(DatagramPacket packet) {
        int length = packet.getLength();
        if (length <= 0 || length > MAX_BEACON_BYTES) {
            return;
        }

        String json = new String(packet.getData(), packet.getOffset(), length, StandardCharsets.UTF_8);
        try {
            BeaconPayload payload = objectMapper.readValue(json, BeaconPayload.class);
            UserSession current = this.localSession;
            if (current != null && current.userId().equals(payload.userId())) {
                return;
            }
            String senderIp = packet.getAddress() != null ? packet.getAddress().getHostAddress() : "";
            presenceService.recordBeacon(payload, senderIp);
        } catch (Exception ex) {
            log.debug("Ignoring malformed UDP discovery packet: {}", ex.getMessage());
        }
    }

    private void safeSweepExpired() {
        if (!running.get()) {
            return;
        }
        try {
            presenceService.sweepExpired();
        } catch (Exception ex) {
            log.debug("Presence sweep error: {}", ex.getMessage());
        }
    }

    private Set<InetAddress> resolveBroadcastAddresses() {
        Set<InetAddress> targets = new LinkedHashSet<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces != null) {
                for (NetworkInterface nif : Collections.list(interfaces)) {
                    if (!nif.isUp() || nif.isLoopback() || nif.isVirtual()) {
                        continue;
                    }
                    for (InterfaceAddress ifAddr : nif.getInterfaceAddresses()) {
                        InetAddress broadcast = ifAddr.getBroadcast();
                        if (broadcast instanceof Inet4Address) {
                            targets.add(broadcast);
                        }
                    }
                }
            }
        } catch (SocketException ex) {
            log.debug("Could not enumerate network interfaces: {}", ex.getMessage());
        }

        try {
            targets.add(InetAddress.getByName(BROADCAST_FALLBACK));
        } catch (IOException ignored) {
            // 255.255.255.255 is always a valid IPv4 literal
        }
        return targets;
    }

    private void loadPeerPortsFromSystemProperty() {
        loadPeerPortsFromCsv(System.getProperty("app.discovery.peer-ports"));
    }

    private void loadPeerPortsFromCsv(String raw) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        for (String token : raw.split(",")) {
            try {
                addLocalTargetPort(Integer.parseInt(token.trim()));
            } catch (NumberFormatException ignored) {
                // Skip invalid port tokens
            }
        }
    }
}
