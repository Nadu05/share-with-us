package com.sharewithus.discovery;

import com.sharewithus.common.UserSession;
import com.sharewithus.config.AppProperties;
import com.sharewithus.discovery.model.DiscoveredRoom;
import com.sharewithus.discovery.model.HostedRoomInfo;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DiscoveryServiceTest {

    @Test
    void twoInstancesDiscoverHostedRoomOverUdpAndDetectOfflineAfterStop() throws Exception {
        AppProperties propsA = createFastProps(15202, 5000, 5001, 8080);
        AppProperties propsB = createFastProps(15212, 5010, 5011, 8081);

        PresenceService presenceA = new PresenceService(propsA);
        PresenceService presenceB = new PresenceService(propsB);

        DiscoveryService serviceA = new DiscoveryService(propsA, presenceA);
        DiscoveryService serviceB = new DiscoveryService(propsB, presenceB);
        serviceA.setBroadcastLanEnabled(false);
        serviceB.setBroadcastLanEnabled(false);
        serviceA.addLocalTargetPort(15212);
        serviceB.addLocalTargetPort(15202);

        UserSession alice = new UserSession("u-alice", "Alice", "alice");
        UserSession bob = new UserSession("u-bob", "Bob", "bob");

        try {
            serviceA.registerHostedRoom(new HostedRoomInfo("r-study", "Study Group", 4, 20));
            serviceA.onAuthenticated(alice, propsA);
            serviceB.onAuthenticated(bob, propsB);

            // Verify serialized beacon stays within 1024-byte protocol cap
            byte[] beaconBytes = serviceA.serializeCurrentBeacon();
            assertThat(beaconBytes.length).isLessThanOrEqualTo(DiscoveryService.MAX_BEACON_BYTES);
            assertThat(new String(beaconBytes, StandardCharsets.UTF_8)).contains("\"type\":\"BEACON\"");

            // Wait up to 2 seconds for Bob to receive Alice's UDP beacon
            waitUntil(() -> !presenceB.getOnlineRooms().isEmpty(), 2000L);

            List<DiscoveredRoom> discoveredByBob = presenceB.getOnlineRooms();
            assertThat(discoveredByBob).hasSize(1);
            assertThat(discoveredByBob.get(0).roomName()).isEqualTo("Study Group");
            assertThat(discoveredByBob.get(0).hostUsername()).isEqualTo("Alice");
            assertThat(discoveredByBob.get(0).controlPort()).isEqualTo(5000);
            assertThat(discoveredByBob.get(0).memberCount()).isEqualTo(4);
            assertThat(discoveredByBob.get(0).maxMembers()).isEqualTo(20);
            assertThat(presenceB.isPeerOnline("u-alice")).isTrue();

            // Self-beacon filtering: Alice must not see herself as a remote peer
            assertThat(presenceA.getPeerStatus("u-alice")).isEmpty();

            // Stop Alice and verify Bob marks Alice and her room offline after timeout
            serviceA.stop();
            waitUntil(() -> !presenceB.isPeerOnline("u-alice"), 2000L);

            assertThat(presenceB.isPeerOnline("u-alice")).isFalse();
            assertThat(presenceB.getOnlineRooms()).isEmpty();
            assertThat(presenceB.getDiscoveredRooms()).hasSize(1);
            assertThat(presenceB.getDiscoveredRooms().get(0).online()).isFalse();
        } finally {
            serviceA.stop();
            serviceB.stop();
        }
    }

    @Test
    void peerPortsPropertyEnablesMultiInstanceLocalhostDiscoveryWithoutCodeHooks() throws Exception {
        AppProperties propsA = createFastProps(15222, 5000, 5001, 8080);
        propsA.getDiscovery().setPeerPorts("15232");
        AppProperties propsB = createFastProps(15232, 5010, 5011, 8081);
        propsB.getDiscovery().setPeerPorts("15222");

        PresenceService presenceA = new PresenceService(propsA);
        PresenceService presenceB = new PresenceService(propsB);
        DiscoveryService serviceA = new DiscoveryService(propsA, presenceA);
        DiscoveryService serviceB = new DiscoveryService(propsB, presenceB);
        serviceA.setBroadcastLanEnabled(false);
        serviceB.setBroadcastLanEnabled(false);

        try {
            serviceA.onAuthenticated(new UserSession("u-a", "Alice", "alice"), propsA);
            serviceB.onAuthenticated(new UserSession("u-b", "Bob", "bob"), propsB);

            waitUntil(() -> presenceB.isPeerOnline("u-a") && presenceA.isPeerOnline("u-b"), 2000L);
            assertThat(presenceB.isPeerOnline("u-a")).isTrue();
            assertThat(presenceA.isPeerOnline("u-b")).isTrue();
        } finally {
            serviceA.stop();
            serviceB.stop();
        }
    }

    private static AppProperties createFastProps(int udpPort, int controlPort, int tlsPort, int httpPort) {
        AppProperties props = new AppProperties();
        props.getPorts().setDiscovery(udpPort);
        props.getPorts().setControl(controlPort);
        props.getPorts().setTls(tlsPort);
        props.getPorts().setHttp(httpPort);
        props.getDiscovery().setIntervalMs(100L);
        props.getDiscovery().setTimeoutMs(450L);
        return props;
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition, long maxWaitMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + maxWaitMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(30L);
        }
    }
}
