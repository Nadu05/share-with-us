package com.sharewithus.discovery;

import com.sharewithus.config.AppProperties;
import com.sharewithus.discovery.model.BeaconPayload;
import com.sharewithus.discovery.model.DiscoveredRoom;
import com.sharewithus.discovery.model.HostedRoomInfo;
import com.sharewithus.discovery.model.PeerStatus;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class PresenceServiceTest {

    @Test
    void recordBeaconTracksOnlinePeerAndRoomsAndNotifiesListeners() {
        MutableClock clock = new MutableClock(10_000L);
        AppProperties props = new AppProperties();
        PresenceService service = new PresenceService(props, clock);

        AtomicInteger presenceEvents = new AtomicInteger();
        AtomicReference<PeerStatus> lastIpEvent = new AtomicReference<>();
        service.addPresenceListener(presenceEvents::incrementAndGet);
        service.addPeerIpUpdateListener(lastIpEvent::set);

        BeaconPayload beacon = new BeaconPayload(
                BeaconPayload.TYPE_BEACON,
                "u-104",
                "alice",
                5000,
                5001,
                8080,
                List.of(new HostedRoomInfo("r-99", "Study Group", 4, 20)),
                10_000L
        );

        service.recordBeacon(beacon, "192.168.1.14");

        assertThat(service.isPeerOnline("u-104")).isTrue();
        assertThat(service.getOnlinePeerCount()).isEqualTo(1);
        assertThat(lastIpEvent.get()).isNotNull();
        assertThat(lastIpEvent.get().ip()).isEqualTo("192.168.1.14");
        assertThat(lastIpEvent.get().tlsPort()).isEqualTo(5001);

        List<DiscoveredRoom> rooms = service.getDiscoveredRooms();
        assertThat(rooms).hasSize(1);
        assertThat(rooms.get(0).roomName()).isEqualTo("Study Group");
        assertThat(rooms.get(0).memberCount()).isEqualTo(4);
        assertThat(rooms.get(0).maxMembers()).isEqualTo(20);
        assertThat(rooms.get(0).online()).isTrue();
        assertThat(presenceEvents.get()).isEqualTo(1);
    }

    @Test
    void sweepExpiredMarksPeerAndRoomOfflineAfter8000MsSilence() {
        MutableClock clock = new MutableClock(1_000L);
        AppProperties props = new AppProperties();
        props.getDiscovery().setTimeoutMs(8000L);
        PresenceService service = new PresenceService(props, clock);

        service.recordBeacon(new BeaconPayload(
                BeaconPayload.TYPE_BEACON,
                "u-200",
                "bob",
                5000,
                5001,
                8080,
                List.of(new HostedRoomInfo("r-1", "Design Team", 8, 20)),
                1_000L
        ), "192.168.1.22");

        // At exactly 8000 ms elapsed, peer is still within timeout boundary
        clock.advance(8000L);
        assertThat(service.sweepExpired()).isFalse();
        assertThat(service.isPeerOnline("u-200")).isTrue();
        assertThat(service.getOnlineRooms()).hasSize(1);

        // At 8001 ms elapsed, peer and room flip to offline
        clock.advance(1L);
        assertThat(service.sweepExpired()).isTrue();
        assertThat(service.isPeerOnline("u-200")).isFalse();
        assertThat(service.getOnlinePeerCount()).isZero();
        assertThat(service.getOnlineRooms()).isEmpty();
        assertThat(service.getDiscoveredRooms()).hasSize(1);
        assertThat(service.getDiscoveredRooms().get(0).online()).isFalse();
    }

    @Test
    void droppedHostedRoomBecomesOfflineWhenNextBeaconOmitsIt() {
        MutableClock clock = new MutableClock(5_000L);
        PresenceService service = new PresenceService(new AppProperties(), clock);

        service.recordBeacon(new BeaconPayload(
                BeaconPayload.TYPE_BEACON, "u-1", "alice", 5000, 5001, 8080,
                List.of(new HostedRoomInfo("r-1", "Study Group", 4, 20)),
                5_000L
        ), "192.168.1.14");

        clock.advance(2_000L);
        service.recordBeacon(new BeaconPayload(
                BeaconPayload.TYPE_BEACON, "u-1", "alice", 5000, 5001, 8080,
                List.of(),
                7_000L
        ), "192.168.1.14");

        assertThat(service.isPeerOnline("u-1")).isTrue();
        assertThat(service.getOnlineRooms()).isEmpty();
        assertThat(service.getDiscoveredRooms().get(0).online()).isFalse();
    }

    private static final class MutableClock extends Clock {
        private long millis;

        MutableClock(long initialMillis) {
            this.millis = initialMillis;
        }

        void advance(long deltaMs) {
            this.millis += deltaMs;
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }

        @Override
        public long millis() {
            return millis;
        }
    }
}
