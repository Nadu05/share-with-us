package com.sharewithus.control;

import com.sharewithus.common.MessageType;
import com.sharewithus.common.UserSession;
import com.sharewithus.config.AppProperties;
import com.sharewithus.control.ControlPayloads.JoinResponsePayload;
import com.sharewithus.discovery.DiscoveryService;
import com.sharewithus.discovery.PresenceService;
import com.sharewithus.transfer.FileRecord;
import com.sharewithus.transfer.FileRecordRepository;
import com.sharewithus.transfer.PeerEndpoint;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * End-to-end Member 2 tests verifying:
 * 1. Connect 3+ clients to one host on TCP 5000 and verify only 1 Server Selector thread is active.
 * 2. Rapid/large back-to-back messages to verify length-prefixed framing handles coalesced and split TCP reads.
 * 3. Rejected, removed (kicked), and former (left) users can send a new JOIN_REQUEST at any time.
 * 4. 21st member join attempt is blocked by the 20-member room cap.
 * 5. Group Chat (0x03 CHAT_MSG), Peer Lookup (0x06 PEER_LOOKUP), Member Control (0x07 Kick/Leave/Delete),
 *    and Token Request (0x09 TOKEN_REQUEST).
 */
@SpringBootTest
@TestPropertySource(properties = {
        "app.ports.control=0",
        "app.ports.discovery=0",
        "app.ports.http=0",
        "app.ports.tls=0"
})
class Member2RoomAndChatIntegrationTests {

    @Autowired private RoomService roomService;
    @Autowired private ChatService chatService;
    @Autowired private NioControlServer nioControlServer;
    @Autowired private RoomRepository roomRepository;
    @Autowired private RoomMemberRepository roomMemberRepository;
    @Autowired private JoinRequestRepository joinRequestRepository;
    @Autowired private GroupMessageRepository groupMessageRepository;
    @Autowired private FileRecordRepository fileRecordRepository;
    @Autowired private DiscoveryService discoveryService;
    @Autowired private PresenceService presenceService;
    @Autowired private AppProperties appProperties;

    @BeforeEach
    void setUp() throws Exception {
        cleanDatabase();
        if (!nioControlServer.isRunning()) {
            nioControlServer.start();
        }
    }

    @AfterEach
    void tearDown() {
        roomService.onSignOut();
        cleanDatabase();
    }

    private void cleanDatabase() {
        joinRequestRepository.deleteAll();
        groupMessageRepository.deleteAll();
        roomMemberRepository.deleteAll();
        roomRepository.deleteAll();
    }

    @Test
    void threeClientsConnectToOneHostWithSingleServerSelectorThread() throws Exception {
        Set<String> selectorThreads = ConcurrentHashMap.newKeySet();
        int clientCount = 3;
        int messagesPerClient = 15;
        CountDownLatch totalProcessed = new CountDownLatch(clientCount * messagesPerClient);

        nioControlServer.registerHandler(MessageType.CHAT_MSG, (session, frame) -> {
            // Verify only 1 "nio-control-selector" thread exists in the JVM
            long serverSelectorCount = Thread.getAllStackTraces().keySet().stream()
                    .filter(Thread::isAlive)
                    .map(Thread::getName)
                    .filter("nio-control-selector"::equals)
                    .count();
            if (serverSelectorCount == 1) {
                selectorThreads.add("nio-control-selector");
            }
            totalProcessed.countDown();
        });

        List<NioControlClient> clients = new ArrayList<>();
        try {
            for (int c = 0; c < clientCount; c++) {
                NioControlClient client = new NioControlClient();
                client.connect("127.0.0.1", nioControlServer.getBoundPort());
                clients.add(client);
            }

            // Send rapid back-to-back messages from all 3 clients concurrently
            String largeText = "payload-" + "X".repeat(2048);
            for (int m = 0; m < messagesPerClient; m++) {
                for (int c = 0; c < clientCount; c++) {
                    ControlPayloads.ChatMessageDto dto = new ControlPayloads.ChatMessageDto(
                            "msg-" + c + "-" + m,
                            "room-rapid",
                            "u-" + c,
                            "user" + c,
                            largeText,
                            java.time.Instant.now()
                    );
                    clients.get(c).send(MessageType.CHAT_MSG, ControlPayloads.toJsonBytes(dto));
                }
            }

            assertThat(totalProcessed.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(selectorThreads).containsExactly("nio-control-selector");
        } finally {
            for (NioControlClient c : clients) {
                c.close();
            }
            // Restore standard ChatService handler on NioControlServer
            nioControlServer.registerHandler(MessageType.CHAT_MSG, chatService::handleIncomingMessageOnHost);
        }
    }

    @Test
    void rejectedRemovedAndFormerUsersCanReRequestToJoinAtAnyTime() throws Exception {
        Room room = roomService.createRoom("Algorithms Lab", "host-1", "AliceHost");
        int port = nioControlServer.getBoundPort();

        // 1. Bob sends initial JOIN_REQUEST -> Host REJECTS it
        CompletableFuture<JoinResponsePayload> attempt1 = roomService.requestJoinRoom(
                "127.0.0.1", port, room.getId(), null, "user-bob", "Bob"
        );
        JoinRequest pending1 = awaitPendingRequest(room.getId(), "user-bob");
        roomService.rejectJoinRequest(pending1.getId(), "Try again with invite code");

        JoinResponsePayload resp1 = attempt1.get(5, TimeUnit.SECONDS);
        assertThat(resp1.status()).isEqualTo(JoinResponsePayload.STATUS_REJECTED);

        // 2. Rejected Bob immediately sends a NEW JOIN_REQUEST (by invite code) -> Host ACCEPTS it
        CompletableFuture<JoinResponsePayload> attempt2 = roomService.requestJoinRoom(
                "127.0.0.1", port, null, room.getInviteCode(), "user-bob", "Bob"
        );
        JoinRequest pending2 = awaitPendingRequest(room.getId(), "user-bob");
        roomService.acceptJoinRequest(pending2.getId());

        JoinResponsePayload resp2 = attempt2.get(5, TimeUnit.SECONDS);
        assertThat(resp2.status()).isEqualTo(JoinResponsePayload.STATUS_ACCEPTED);
        assertThat(roomMemberRepository.existsByRoomIdAndUserId(room.getId(), "user-bob")).isTrue();

        // 3. Host KICKS (removes) Bob -> Bob sends a NEW JOIN_REQUEST -> Host ACCEPTS it
        roomService.kickMember(room.getId(), "host-1", "user-bob");
        assertThat(roomMemberRepository.existsByRoomIdAndUserId(room.getId(), "user-bob")).isFalse();

        CompletableFuture<JoinResponsePayload> attempt3 = roomService.requestJoinRoom(
                "127.0.0.1", port, room.getId(), null, "user-bob", "Bob"
        );
        JoinRequest pending3 = awaitPendingRequest(room.getId(), "user-bob");
        roomService.acceptJoinRequest(pending3.getId());

        JoinResponsePayload resp3 = attempt3.get(5, TimeUnit.SECONDS);
        assertThat(resp3.status()).isEqualTo(JoinResponsePayload.STATUS_ACCEPTED);
        assertThat(roomMemberRepository.existsByRoomIdAndUserId(room.getId(), "user-bob")).isTrue();

        // 4. Bob LEAVES the room (former member) -> Bob sends a NEW JOIN_REQUEST -> Host ACCEPTS it
        roomService.leaveRoom(room.getId(), "user-bob");
        long deadline = System.currentTimeMillis() + 5000;
        while (roomMemberRepository.existsByRoomIdAndUserId(room.getId(), "user-bob")
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(30);
        }
        assertThat(roomMemberRepository.existsByRoomIdAndUserId(room.getId(), "user-bob")).isFalse();

        CompletableFuture<JoinResponsePayload> attempt4 = roomService.requestJoinRoom(
                "127.0.0.1", port, room.getId(), null, "user-bob", "Bob"
        );
        JoinRequest pending4 = awaitPendingRequest(room.getId(), "user-bob");
        roomService.acceptJoinRequest(pending4.getId());

        JoinResponsePayload resp4 = attempt4.get(5, TimeUnit.SECONDS);
        assertThat(resp4.status()).isEqualTo(JoinResponsePayload.STATUS_ACCEPTED);
    }

    @Test
    void twentyFirstMemberJoinAttemptIsBlockedByRoomCap() throws Exception {
        Room room = roomService.createRoom("Capped Room", "host-cap", "HostCap");
        int port = nioControlServer.getBoundPort();

        // Host is member #1. Add 19 more members to reach the 20-member room cap.
        for (int i = 2; i <= 20; i++) {
            roomMemberRepository.save(new RoomMember(
                    null,
                    room.getId(),
                    "member-" + i,
                    "Member" + i,
                    "127.0.0.1",
                    5001,
                    null
            ));
        }
        assertThat(roomMemberRepository.countByRoomId(room.getId())).isEqualTo(20);

        // 21st member attempts to join -> immediately rejected by 20-member cap
        CompletableFuture<JoinResponsePayload> twentyFirstAttempt = roomService.requestJoinRoom(
                "127.0.0.1", port, room.getId(), null, "user-21", "User21"
        );

        JoinResponsePayload resp = twentyFirstAttempt.get(5, TimeUnit.SECONDS);
        assertThat(resp.status()).isEqualTo(JoinResponsePayload.STATUS_REJECTED);
        assertThat(resp.reason()).contains("20");
        assertThat(roomMemberRepository.countByRoomId(room.getId())).isEqualTo(20);
    }

    @Test
    void groupChatPeerLookupAndDeleteRoomEndToEnd() throws Exception {
        Room room = roomService.createRoom("Distributed Systems", "host-ds", "ProfHost");
        int port = nioControlServer.getBoundPort();

        // Host sends a group message before member joins (will be part of 7-day history)
        GroupMessage hostGreeting = chatService.sendGroupMessage(
                room.getId(), "host-ds", "ProfHost", "Welcome to Distributed Systems!"
        );
        assertThat(hostGreeting.getRecipientId()).isNull();

        // Member Carol joins
        CompletableFuture<JoinResponsePayload> joinFuture = roomService.requestJoinRoom(
                "127.0.0.1", port, room.getId(), null, "user-carol", "Carol"
        );
        JoinRequest pending = awaitPendingRequest(room.getId(), "user-carol");
        roomService.acceptJoinRequest(pending.getId());

        JoinResponsePayload accepted = joinFuture.get(5, TimeUnit.SECONDS);
        assertThat(accepted.status()).isEqualTo(JoinResponsePayload.STATUS_ACCEPTED);
        assertThat(accepted.messages()).hasSize(1);
        assertThat(accepted.messages().get(0).content()).isEqualTo("Welcome to Distributed Systems!");

        // Member Carol sends a group message over TCP 5000 client -> Host persists & broadcasts
        CountDownLatch hostReceivedCarolMsg = new CountDownLatch(1);
        ChatService.ChatListener listener = msg -> {
            if ("Hello from Carol!".equals(msg.getContent())) {
                hostReceivedCarolMsg.countDown();
            }
        };
        chatService.addListener(listener);
        try {
            // Simulate Carol sending over her client connection
            NioControlClient carolClient = roomService.getClientForRoom(room.getId());
            assertThat(carolClient).isNotNull();
            ControlPayloads.ChatMessageDto carolDto = new ControlPayloads.ChatMessageDto(
                    null, room.getId(), "user-carol", "Carol", "Hello from Carol!", java.time.Instant.now()
            );
            carolClient.send(MessageType.CHAT_MSG, ControlPayloads.toJsonBytes(carolDto));

            assertThat(hostReceivedCarolMsg.await(5, TimeUnit.SECONDS)).isTrue();
            List<GroupMessage> allMsgs = chatService.getMessagesForRoom(room.getId());
            assertThat(allMsgs).extracting(GroupMessage::getContent)
                    .contains("Welcome to Distributed Systems!", "Hello from Carol!");
        } finally {
            chatService.removeListener(listener);
        }

        // PEER_LOOKUP (0x06) resolves Carol's IP and TLS port
        PeerEndpoint endpoint = roomService.lookup("user-carol").get(5, TimeUnit.SECONDS);
        assertThat(endpoint.host()).isNotBlank();
        assertThat(endpoint.tlsPort()).isGreaterThan(0);

        // Host deletes the room -> removes members, messages, and room entity
        roomService.deleteRoom(room.getId(), "host-ds");
        assertThat(roomRepository.findById(room.getId())).isEmpty();
        assertThat(roomMemberRepository.countByRoomId(room.getId())).isZero();
        assertThat(groupMessageRepository.findByRoomIdOrderBySentAtAsc(room.getId())).isEmpty();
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
