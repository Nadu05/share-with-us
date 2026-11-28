package com.sharewithus.discovery;

import com.sharewithus.config.AppProperties;
import com.sharewithus.discovery.model.BeaconPayload;
import com.sharewithus.discovery.model.DiscoveredRoom;
import com.sharewithus.discovery.model.HostedRoomInfo;
import com.sharewithus.discovery.model.PeerStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Tracks live LAN peers and discovered rooms using an 8000 ms heartbeat timeout state machine.
 */
@Service
public class PresenceService {

    private static final Comparator<DiscoveredRoom> ROOM_ORDER = Comparator
            .comparing(DiscoveredRoom::online).reversed()
            .thenComparing(room -> room.roomName() == null ? "" : room.roomName(), String.CASE_INSENSITIVE_ORDER)
            .thenComparing(DiscoveredRoom::roomId);

    private final AppProperties appProperties;
    private final Clock clock;

    private final ConcurrentHashMap<String, PeerStatus> peers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, DiscoveredRoom> rooms = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Runnable> presenceListeners = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Consumer<PeerStatus>> peerIpUpdateListeners = new CopyOnWriteArrayList<>();
    private final AtomicLong lastScanTimeMs = new AtomicLong(0L);

    @Autowired
    public PresenceService(AppProperties appProperties) {
        this(appProperties, Clock.systemUTC());
    }

    PresenceService(AppProperties appProperties, Clock clock) {
        this.appProperties = appProperties;
        this.clock = clock;
    }

    /**
     * Records an incoming UDP 5002 beacon, marking the sender and its advertised rooms online.
     */
    public void recordBeacon(BeaconPayload payload, String senderIp) {
        if (payload == null
                || !BeaconPayload.TYPE_BEACON.equalsIgnoreCase(payload.type())
                || payload.userId() == null || payload.userId().isBlank()
                || senderIp == null || senderIp.isBlank()) {
            return;
        }

        long now = clock.millis();
        lastScanTimeMs.set(now);

        String displayName = (payload.username() == null || payload.username().isBlank())
                ? payload.userId()
                : payload.username().trim();

        PeerStatus peerStatus = new PeerStatus(
                payload.userId().trim(),
                displayName,
                senderIp.trim(),
                payload.controlPort(),
                payload.tlsPort(),
                payload.httpPort(),
                true,
                now
        );
        peers.put(peerStatus.userId(), peerStatus);

        Set<String> advertisedRoomIds = new HashSet<>();
        List<HostedRoomInfo> hostedRooms = payload.hostedRooms();
        if (hostedRooms != null) {
            int defaultMax = appProperties.getRooms().getMaxMembers();
            for (HostedRoomInfo roomInfo : hostedRooms) {
                if (roomInfo == null || roomInfo.roomId() == null || roomInfo.roomId().isBlank()) {
                    continue;
                }
                String roomId = roomInfo.roomId().trim();
                String roomName = (roomInfo.roomName() == null || roomInfo.roomName().isBlank())
                        ? roomId
                        : roomInfo.roomName().trim();
                int maxMembers = roomInfo.maxMembers() > 0 ? roomInfo.maxMembers() : defaultMax;
                int memberCount = Math.max(0, roomInfo.memberCount());

                advertisedRoomIds.add(roomId);
                rooms.put(roomId, new DiscoveredRoom(
                        roomId,
                        roomName,
                        peerStatus.userId(),
                        peerStatus.username(),
                        peerStatus.ip(),
                        payload.controlPort(),
                        memberCount,
                        maxMembers,
                        true,
                        now
                ));
            }
        }

        // Any room previously hosted by this peer that is no longer advertised becomes offline.
        for (Map.Entry<String, DiscoveredRoom> entry : rooms.entrySet()) {
            DiscoveredRoom existing = entry.getValue();
            if (existing.online()
                    && peerStatus.userId().equals(existing.hostUserId())
                    && !advertisedRoomIds.contains(existing.roomId())) {
                rooms.replace(entry.getKey(), existing, existing.asOffline());
            }
        }

        notifyPeerIpListeners(peerStatus);
        notifyPresenceListeners();
    }

    /**
     * Evaluates all tracked peers and rooms against {@code app.discovery.timeout-ms} (default 8000 ms),
     * flipping silent entries from online to offline.
     *
     * @return {@code true} if at least one peer or room transitioned to offline.
     */
    public boolean sweepExpired() {
        long now = clock.millis();
        long timeoutMs = appProperties.getDiscovery().getTimeoutMs();
        boolean changed = false;

        for (Map.Entry<String, PeerStatus> entry : peers.entrySet()) {
            PeerStatus status = entry.getValue();
            if (status.online() && (now - status.lastSeenMs() > timeoutMs)) {
                if (peers.replace(entry.getKey(), status, status.asOffline())) {
                    changed = true;
                }
            }
        }

        for (Map.Entry<String, DiscoveredRoom> entry : rooms.entrySet()) {
            DiscoveredRoom room = entry.getValue();
            if (room.online() && (now - room.lastSeenMs() > timeoutMs)) {
                if (rooms.replace(entry.getKey(), room, room.asOffline())) {
                    changed = true;
                }
            }
        }

        if (changed) {
            notifyPresenceListeners();
        }
        return changed;
    }

    public List<DiscoveredRoom> getDiscoveredRooms() {
        return rooms.values().stream()
                .sorted(ROOM_ORDER)
                .toList();
    }

    public List<DiscoveredRoom> getOnlineRooms() {
        return rooms.values().stream()
                .filter(DiscoveredRoom::online)
                .sorted(ROOM_ORDER)
                .toList();
    }

    public Optional<PeerStatus> getPeerStatus(String userId) {
        if (userId == null || userId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(peers.get(userId.trim()));
    }

    public boolean isPeerOnline(String userId) {
        return getPeerStatus(userId).map(PeerStatus::online).orElse(false);
    }

    public List<PeerStatus> getOnlinePeers() {
        return peers.values().stream()
                .filter(PeerStatus::online)
                .sorted(Comparator.comparing(PeerStatus::username, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    public long getOnlinePeerCount() {
        return peers.values().stream().filter(PeerStatus::online).count();
    }

    public long getLastScanTimeMs() {
        return lastScanTimeMs.get();
    }

    public void markScanHeartbeat() {
        lastScanTimeMs.set(clock.millis());
    }

    public void addPresenceListener(Runnable listener) {
        if (listener != null) {
            presenceListeners.addIfAbsent(listener);
        }
    }

    public void removePresenceListener(Runnable listener) {
        presenceListeners.remove(listener);
    }

    public void addPeerIpUpdateListener(Consumer<PeerStatus> listener) {
        if (listener != null) {
            peerIpUpdateListeners.addIfAbsent(listener);
        }
    }

    public void removePeerIpUpdateListener(Consumer<PeerStatus> listener) {
        peerIpUpdateListeners.remove(listener);
    }

    public void clear() {
        peers.clear();
        rooms.clear();
        lastScanTimeMs.set(0L);
        notifyPresenceListeners();
    }

    private void notifyPresenceListeners() {
        for (Runnable listener : presenceListeners) {
            listener.run();
        }
    }

    private void notifyPeerIpListeners(PeerStatus peerStatus) {
        for (Consumer<PeerStatus> listener : peerIpUpdateListeners) {
            listener.accept(peerStatus);
        }
    }
}
