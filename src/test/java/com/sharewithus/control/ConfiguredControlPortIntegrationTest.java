package com.sharewithus.control;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharewithus.common.UserSession;
import com.sharewithus.config.AppProperties;
import com.sharewithus.control.ControlPayloads.JoinResponsePayload;
import com.sharewithus.discovery.DiscoveryService;
import com.sharewithus.discovery.PresenceService;
import com.sharewithus.discovery.model.BeaconPayload;
import com.sharewithus.discovery.model.DiscoveredRoom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

import java.net.ServerSocket;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies that RoomService, NioControlServer, DiscoveryService, and joining clients
 * respect runtime changes to AppProperties.Ports.control (e.g. TCP 5055 set on Auth screen)
 * rather than binding to the bean-construction-time default TCP 5000.
 */
@SpringBootTest
@TestPropertySource(properties = {
        "app.ports.control=5000",
        "app.ports.discovery=0",
        "app.ports.http=0",
        "app.ports.tls=0"
})
class ConfiguredControlPortIntegrationTest {

    private static final int TEST_CONTROL_PORT = 5055;

    @Autowired private RoomService roomService;
    @Autowired private NioControlServer nioControlServer;
    @Autowired private DiscoveryService discoveryService;
    @Autowired private PresenceService presenceService;
    @Autowired private AppProperties appProperties;
    @Autowired private RoomRepository roomRepository;
    @Autowired private RoomMemberRepository roomMemberRepository;
    @Autowired private JoinRequestRepository joinRequestRepository;
    @Autowired private GroupMessageRepository groupMessageRepository;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        roomService.onSignOut();
        discoveryService.onSignOut();
        cleanDatabase();
        appProperties.getPorts().setControl(5000);
    }

    @AfterEach
    void tearDown() {
        roomService.onSignOut();
        discoveryService.onSignOut();
        cleanDatabase();
        appProperties.getPorts().setControl(5000);
    }

    private void cleanDatabase() {
        joinRequestRepository.deleteAll();
        groupMessageRepository.deleteAll();
        roomMemberRepository.deleteAll();
        roomRepository.deleteAll();
    }

    @Test
    void roomCreationUsesConfiguredControlPort5055EvenWhenPort5000IsInUse() throws Exception {
        // Ensure TCP 5000 is occupied (either by OS e.g. macOS AirPlay or by a blocker socket)
        ServerSocket optionalBlockerOn5000 = null;
        try {
            optionalBlockerOn5000 = new ServerSocket(5000);
        } catch (java.net.BindException alreadyInUse) {
            // Port 5000 is already occupied on this host, which reproduces the exact conflict
        }
        try (ServerSocket ignored = optionalBlockerOn5000) {
            appProperties.getPorts().setControl(TEST_CONTROL_PORT);
            UserSession hostSession = new UserSession("host-5055", "Host5055", "host5055");

            discoveryService.onAuthenticated(hostSession, appProperties);
            roomService.onAuthenticated(hostSession, appProperties);

            assertThat(nioControlServer.isRunning()).isTrue();
            assertThat(nioControlServer.getBoundPort()).isEqualTo(TEST_CONTROL_PORT);

            // Calling start() again while running on 5055 must not attempt duplicate binding
            nioControlServer.start();
            assertThat(nioControlServer.getBoundPort()).isEqualTo(TEST_CONTROL_PORT);

            Room room = roomService.createRoom("Port 5055 Room", hostSession.userId(), hostSession.displayName());
            assertThat(room.getControlPort()).isEqualTo(TEST_CONTROL_PORT);

            // Verify UDP discovery beacon advertises TCP 5055
            String beaconJson = captureBeaconJson();
            BeaconPayload payload = objectMapper.readValue(beaconJson, BeaconPayload.class);
            assertThat(payload.controlPort()).isEqualTo(TEST_CONTROL_PORT);
            assertThat(payload.hostedRooms()).anyMatch(r -> r.roomId().equals(room.getId()));

            // Verify PresenceService records the room with controlPort 5055 and joining client connects to 5055
            presenceService.recordBeacon(payload, "127.0.0.1");
            DiscoveredRoom discovered = presenceService.getDiscoveredRooms().stream()
                    .filter(r -> r.roomId().equals(room.getId()))
                    .findFirst()
                    .orElseThrow();
            assertThat(discovered.controlPort()).isEqualTo(TEST_CONTROL_PORT);

            CompletableFuture<JoinResponsePayload> joinFuture = roomService.requestJoinRoom(
                    discovered.hostIp(),
                    discovered.controlPort(),
                    discovered.roomId(),
                    null,
                    "joiner-1",
                    "JoinerOne"
            );

            JoinRequest pending = awaitPendingRequest(room.getId(), "joiner-1");
            roomService.acceptJoinRequest(pending.getId());

            JoinResponsePayload accepted = joinFuture.get(5, TimeUnit.SECONDS);
            assertThat(accepted.status()).isEqualTo(JoinResponsePayload.STATUS_ACCEPTED);
            assertThat(accepted.room().controlPort()).isEqualTo(TEST_CONTROL_PORT);
        }
    }

    @Test
    void createRoomErrorMessageReferencesConfiguredPort5055WhenPortIsOccupied() throws Exception {
        appProperties.getPorts().setControl(TEST_CONTROL_PORT);

        try (ServerSocket blockerOn5055 = new ServerSocket(TEST_CONTROL_PORT)) {
            assertThat(blockerOn5055.getLocalPort()).isEqualTo(TEST_CONTROL_PORT);

            assertThatThrownBy(() -> roomService.createRoom("Blocked Room", "host-1", "HostOne"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Failed to start TCP " + TEST_CONTROL_PORT + " server")
                    .hasMessageNotContaining("TCP 5000");
        }

        // After blocker is released, room creation on 5055 succeeds cleanly
        Room created = roomService.createRoom("Recovered Room", "host-1", "HostOne");
        assertThat(created.getControlPort()).isEqualTo(TEST_CONTROL_PORT);
        assertThat(nioControlServer.getBoundPort()).isEqualTo(TEST_CONTROL_PORT);

        // Shutdown releases 5055 cleanly for subsequent rebind
        roomService.onSignOut();
        assertThat(nioControlServer.isRunning()).isFalse();
        nioControlServer.start(TEST_CONTROL_PORT);
        assertThat(nioControlServer.isRunning()).isTrue();
        assertThat(nioControlServer.getBoundPort()).isEqualTo(TEST_CONTROL_PORT);
    }

    private String captureBeaconJson() throws Exception {
        java.lang.reflect.Method method = DiscoveryService.class.getDeclaredMethod("serializeCurrentBeacon");
        method.setAccessible(true);
        byte[] bytes = (byte[]) method.invoke(discoveryService);
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }

    private JoinRequest awaitPendingRequest(String roomId, String requesterId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            List<JoinRequest> pending = roomService.getPendingJoinRequests(roomId);
            for (JoinRequest req : pending) {
                if (requesterId.equals(req.getRequesterUserId())) {
                    return req;
                }
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Timed out waiting for pending JoinRequest for user " + requesterId);
    }
}
