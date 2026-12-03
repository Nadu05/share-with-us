package com.sharewithus.control;

import com.sharewithus.common.MessageType;
import com.sharewithus.common.NetworkLifecycleListener;
import com.sharewithus.common.SessionProvider;
import com.sharewithus.common.TokenRequester;
import com.sharewithus.common.UserSession;
import com.sharewithus.config.AppProperties;
import com.sharewithus.control.ControlPayloads.ChatMessageDto;
import com.sharewithus.control.ControlPayloads.FileSummaryDto;
import com.sharewithus.control.ControlPayloads.JoinRequestPayload;
import com.sharewithus.control.ControlPayloads.JoinResponsePayload;
import com.sharewithus.control.ControlPayloads.MemberControlPayload;
import com.sharewithus.control.ControlPayloads.MemberDto;
import com.sharewithus.control.ControlPayloads.PeerLookupPayload;
import com.sharewithus.control.ControlPayloads.RoomDto;
import com.sharewithus.control.ControlPayloads.TokenRequestPayload;
import com.sharewithus.discovery.DiscoveryService;
import com.sharewithus.discovery.PresenceService;
import com.sharewithus.discovery.model.DiscoveredRoom;
import com.sharewithus.discovery.model.HostedRoomInfo;
import com.sharewithus.discovery.model.PeerStatus;
import com.sharewithus.gateway.DownloadToken;
import com.sharewithus.gateway.DownloadTokenService;
import com.sharewithus.gateway.LanAddressResolver;
import com.sharewithus.transfer.FileRecord;
import com.sharewithus.transfer.FileRecordRepository;
import com.sharewithus.transfer.FileStorageService;
import com.sharewithus.transfer.GroupFileService;
import com.sharewithus.transfer.GroupFileTransport;
import com.sharewithus.transfer.OwnershipMessage;
import com.sharewithus.transfer.OwnershipService;
import com.sharewithus.transfer.OwnershipSnapshot;
import com.sharewithus.transfer.PeerEndpoint;
import com.sharewithus.transfer.PeerLookupGateway;
import com.sharewithus.transfer.RetentionCleanupJob;
import com.sharewithus.transfer.RoomPauseService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * Core Member 2 Room & Control Plane Service over TCP 5000 (`NioControlServer` & `NioControlClient`).
 *
 * Implements:
 * - Room creation, unique invite code generation, 20-member room cap enforcement.
 * - `0x01 JOIN_REQUEST` & `0x02 JOIN_RESPONSE` (PENDING -> Host Accept/Reject -> 7-day history sync).
 *   Anyone, including rejected/removed/former members, can send a new join request at any time.
 * - `0x03 CHAT_MSG` delegation to {@link ChatService}.
 * - `0x04 FILE_META` & `0x05 FILE_CHUNK` integration with Member 3's {@link GroupFileService} & {@link GroupFileTransport}.
 * - `0x06 PEER_LOOKUP` implementation of Member 4's {@link PeerLookupGateway}.
 * - `0x07 MEMBER_CONTROL` (Kick member, Leave room, Delete room, Host changed).
 * - `0x08 OWNERSHIP_TRANSFER` wiring with Member 3's {@link OwnershipService}.
 * - `0x09 TOKEN_REQUEST` implementation of Member 5's {@link TokenRequester}.
 * - Host disconnect / reconnect tracking with {@link RoomPauseService} & {@link PresenceService}.
 */
@Service
@Primary
public class RoomService implements
        NetworkLifecycleListener,
        PeerLookupGateway,
        TokenRequester,
        GroupFileTransport {

    private static final Logger log = LoggerFactory.getLogger(RoomService.class);
    private static final String INVITE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    public interface RoomEventListener {
        default void onRoomsChanged() {}
        default void onJoinRequestsChanged(String roomId) {}
        default void onJoinResponseReceived(JoinResponsePayload response) {}
        default void onMemberListChanged(String roomId) {}
        default void onRoomRemovedOrLeft(String roomId, String reason) {}
        default void onRoomFilesChanged(String roomId) {}
    }

    private final RoomRepository roomRepository;
    private final RoomMemberRepository roomMemberRepository;
    private final JoinRequestRepository joinRequestRepository;
    private final GroupMessageRepository groupMessageRepository;
    private final NioControlServer nioControlServer;
    private final ChatService chatService;
    private final AppProperties appProperties;
    private final DiscoveryService discoveryService;
    private final PresenceService presenceService;
    private final GroupFileService groupFileService;
    private final FileRecordRepository fileRecordRepository;
    private final FileStorageService fileStorageService;
    private final OwnershipService ownershipService;
    private final RetentionCleanupJob retentionCleanupJob;
    private final RoomPauseService roomPauseService;
    private final DownloadTokenService downloadTokenService;
    private final LanAddressResolver lanAddressResolver;
    private final SessionProvider sessionProvider;

    // Joined remote rooms & client connections (keyed by roomId)
    private final Map<String, Room> joinedRooms = new ConcurrentHashMap<>();
    private final Map<String, List<RoomMember>> remoteRoomMembers = new ConcurrentHashMap<>();
    private final Map<String, List<FileRecord>> remoteRoomFiles = new ConcurrentHashMap<>();
    private final Map<String, NioControlClient> roomClients = new ConcurrentHashMap<>();
    // Pending join client sockets before roomId is confirmed (keyed by requestId)
    private final Map<String, NioControlClient> pendingJoinClients = new ConcurrentHashMap<>();
    // Pending join request sessions on Host (keyed by requestId)
    private final Map<String, PeerSession> pendingHostJoinSessions = new ConcurrentHashMap<>();

    // Correlation futures for 0x06 PEER_LOOKUP and 0x09 TOKEN_REQUEST
    private final Map<String, CompletableFuture<PeerEndpoint>> pendingPeerLookups = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<String>> pendingTokenRequests = new ConcurrentHashMap<>();

    // Ownership migration staging on New Host
    private final Map<String, OwnershipSnapshot> incomingOwnershipSnapshots = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Path>> incomingOwnershipStagedFiles = new ConcurrentHashMap<>();

    private final CopyOnWriteArrayList<RoomEventListener> listeners = new CopyOnWriteArrayList<>();

    private volatile UserSession currentUser;
    private volatile String activeRoomId;

    @Autowired
    public RoomService(
            RoomRepository roomRepository,
            RoomMemberRepository roomMemberRepository,
            JoinRequestRepository joinRequestRepository,
            GroupMessageRepository groupMessageRepository,
            NioControlServer nioControlServer,
            ChatService chatService,
            AppProperties appProperties,
            @Autowired(required = false) DiscoveryService discoveryService,
            @Autowired(required = false) PresenceService presenceService,
            @Autowired(required = false) GroupFileService groupFileService,
            @Autowired(required = false) FileRecordRepository fileRecordRepository,
            @Autowired(required = false) FileStorageService fileStorageService,
            @Autowired(required = false) OwnershipService ownershipService,
            @Autowired(required = false) RetentionCleanupJob retentionCleanupJob,
            @Autowired(required = false) RoomPauseService roomPauseService,
            @Autowired(required = false) DownloadTokenService downloadTokenService,
            @Autowired(required = false) LanAddressResolver lanAddressResolver,
            @Autowired(required = false) SessionProvider sessionProvider
    ) {
        this.roomRepository = Objects.requireNonNull(roomRepository);
        this.roomMemberRepository = Objects.requireNonNull(roomMemberRepository);
        this.joinRequestRepository = Objects.requireNonNull(joinRequestRepository);
        this.groupMessageRepository = Objects.requireNonNull(groupMessageRepository);
        this.nioControlServer = Objects.requireNonNull(nioControlServer);
        this.chatService = Objects.requireNonNull(chatService);
        this.appProperties = Objects.requireNonNull(appProperties);
        this.discoveryService = discoveryService;
        this.presenceService = presenceService;
        this.groupFileService = groupFileService;
        this.fileRecordRepository = fileRecordRepository;
        this.fileStorageService = fileStorageService;
        this.ownershipService = ownershipService;
        this.retentionCleanupJob = retentionCleanupJob;
        this.roomPauseService = roomPauseService;
        this.downloadTokenService = downloadTokenService;
        this.lanAddressResolver = lanAddressResolver;
        this.sessionProvider = sessionProvider;
    }

    @PostConstruct
    public void initializeHandlers() {
        chatService.setClientLookup(this::getClientForRoom);
        chatService.setHostChecker(this::isHostOfRoom);

        // Register all TCP 5000 server-side handlers
        nioControlServer.registerHandler(MessageType.JOIN_REQUEST, this::handleServerJoinRequest);
        nioControlServer.registerHandler(MessageType.CHAT_MSG, chatService::handleIncomingMessageOnHost);
        nioControlServer.registerHandler(MessageType.PEER_LOOKUP, this::handleServerPeerLookup);
        nioControlServer.registerHandler(MessageType.MEMBER_CONTROL, this::handleServerMemberControl);
        nioControlServer.registerHandler(MessageType.TOKEN_REQUEST, this::handleServerTokenRequest);
        nioControlServer.registerHandler(MessageType.OWNERSHIP_TRANSFER, this::handleServerOwnershipTransfer);

        if (groupFileService != null) {
            groupFileService.setTransport(this);
            groupFileService.setRoomAuthorizationValidator((userId, roomId) ->
                    roomMemberRepository.existsByRoomIdAndUserId(roomId, userId));
            nioControlServer.registerHandler(MessageType.FILE_META,
                    (session, frame) -> groupFileService.handleFileMeta(session.getSessionId(), frame.payload()));
            nioControlServer.registerHandler(MessageType.FILE_CHUNK,
                    (session, frame) -> groupFileService.handleFileChunk(session.getSessionId(), frame.payload()));
            groupFileService.addListener(new GroupFileService.TransferListener() {
                @Override
                public void onTransferCompleted(FileRecord record) {
                    if (record != null && record.getRoomId() != null) {
                        notifyRoomFilesChanged(record.getRoomId());
                    }
                }
            });
        }

        if (ownershipService != null) {
            ownershipService.setGroupMessageRepository(groupMessageRepository);
            ownershipService.setMembershipValidator((userId, roomId) ->
                    roomMemberRepository.existsByRoomIdAndUserId(roomId, userId));
        }

        if (retentionCleanupJob != null) {
            retentionCleanupJob.setGroupMessageRepository(groupMessageRepository);
            if (ownershipService != null) {
                retentionCleanupJob.setMigrationActiveChecker(ownershipService::isMigrationActive);
            }
        }

        if (presenceService != null && roomPauseService != null) {
            presenceService.addPresenceListener(this::checkJoinedRoomHostPresence);
        }
    }

    public void addListener(RoomEventListener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void removeListener(RoomEventListener listener) {
        listeners.remove(listener);
    }

    // =========================================================================
    // NETWORK LIFECYCLE (Post-Auth Startup & Sign-Out Shutdown)
    // =========================================================================

    @Override
    public synchronized void onAuthenticated(UserSession session, AppProperties properties) {
        this.currentUser = session;
        int controlPort = (properties != null ? properties : appProperties).getPorts().getControl();
        try {
            if (!nioControlServer.isRunning()) {
                nioControlServer.start(controlPort);
            }
            // Re-advertise any rooms hosted by this user in H2
            if (session != null && discoveryService != null) {
                List<Room> myRooms = roomRepository.findByHostUserIdOrderByCreatedAtDesc(session.userId());
                for (Room room : myRooms) {
                    int count = (int) Math.max(1, roomMemberRepository.countByRoomId(room.getId()));
                    discoveryService.registerHostedRoom(new HostedRoomInfo(
                            room.getId(),
                            room.getName(),
                            count,
                            room.getMaxMembers()
                    ));
                    if (activeRoomId == null) {
                        activeRoomId = room.getId();
                    }
                }
            }
        } catch (IOException ex) {
            log.error("Failed to start NioControlServer on TCP port {}: {}",
                    controlPort, ex.getMessage(), ex);
        }
    }

    @Override
    public synchronized void onSignOut() {
        for (NioControlClient client : roomClients.values()) {
            client.close();
        }
        roomClients.clear();
        for (NioControlClient client : pendingJoinClients.values()) {
            client.close();
        }
        pendingJoinClients.clear();
        pendingHostJoinSessions.clear();
        joinedRooms.clear();
        remoteRoomMembers.clear();
        remoteRoomFiles.clear();
        activeRoomId = null;
        currentUser = null;
        nioControlServer.stop();
    }

    @PreDestroy
    public void shutdown() {
        onSignOut();
    }

    // =========================================================================
    // ROOM CREATION & HOST MANAGEMENT
    // =========================================================================

    @Transactional
    public Room createRoom(String roomName, String hostUserId, String hostUsername) {
        if (roomName == null || roomName.isBlank()) {
            throw new IllegalArgumentException("Room name must not be empty");
        }
        String cleanName = roomName.trim();
        if (cleanName.length() > 80) {
            throw new IllegalArgumentException("Room name must not exceed 80 characters");
        }
        String cleanHostId = requireNonBlank(hostUserId, "hostUserId");
        String cleanHostName = (hostUsername != null && !hostUsername.isBlank()) ? hostUsername.trim() : cleanHostId;

        int targetPort = appProperties.getPorts().getControl();
        try {
            if (!nioControlServer.isRunning()) {
                nioControlServer.start(targetPort);
            }
        } catch (IOException ex) {
            throw new IllegalStateException(
                    "Failed to start TCP " + targetPort + " server: " + ex.getMessage(), ex);
        }

        String inviteCode = generateUniqueInviteCode(cleanName);
        String hostIp = resolveLocalIp();
        int controlPort = nioControlServer.getBoundPort();
        int maxMembers = appProperties.getRooms() != null ? appProperties.getRooms().getMaxMembers() : 20;

        Room room = new Room(
                UUID.randomUUID().toString(),
                cleanName,
                inviteCode,
                cleanHostId,
                cleanHostName,
                hostIp,
                controlPort,
                maxMembers,
                Instant.now()
        );
        Room savedRoom = roomRepository.save(room);

        int tlsPort = appProperties.getPorts().getTls();
        RoomMember hostMember = new RoomMember(
                UUID.randomUUID().toString(),
                savedRoom.getId(),
                cleanHostId,
                cleanHostName,
                hostIp,
                tlsPort,
                Instant.now()
        );
        roomMemberRepository.save(hostMember);

        if (discoveryService != null) {
            discoveryService.registerHostedRoom(new HostedRoomInfo(
                    savedRoom.getId(),
                    savedRoom.getName(),
                    1,
                    savedRoom.getMaxMembers()
            ));
        }

        this.activeRoomId = savedRoom.getId();
        notifyRoomsChanged();
        notifyMemberListChanged(savedRoom.getId());
        log.info("Created and hosting room '{}' (id={}, inviteCode={}, port={})",
                savedRoom.getName(), savedRoom.getId(), savedRoom.getInviteCode(), controlPort);
        return savedRoom;
    }

    private String generateUniqueInviteCode(String roomName) {
        String prefix = roomName.replaceAll("[^A-Za-z0-9]", "").toUpperCase(Locale.ROOT);
        if (prefix.length() > 4) {
            prefix = prefix.substring(0, 4);
        } else if (prefix.isEmpty()) {
            prefix = "ROOM";
        }
        for (int attempt = 0; attempt < 20; attempt++) {
            StringBuilder sb = new StringBuilder(prefix).append('-');
            for (int i = 0; i < 4; i++) {
                sb.append(INVITE_CHARS.charAt(RANDOM.nextInt(INVITE_CHARS.length())));
            }
            String candidate = sb.toString();
            if (roomRepository.findByInviteCodeIgnoreCase(candidate).isEmpty()) {
                return candidate;
            }
        }
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(Locale.ROOT);
    }

    // =========================================================================
    // JOIN REQUEST WORKFLOW (0x01 JOIN_REQUEST & 0x02 JOIN_RESPONSE)
    // =========================================================================

    /**
     * Sends a `JOIN_REQUEST` (`0x01`) from a client to a discovered room or host IP:Port.
     * Anyone—including rejected, removed, or former members—can send a new join request at any time.
     */
    public CompletableFuture<JoinResponsePayload> requestJoinRoom(
            String hostIp,
            int controlPort,
            String roomId,
            String inviteCode,
            String requesterUserId,
            String requesterUsername
    ) {
        CompletableFuture<JoinResponsePayload> future = new CompletableFuture<>();
        String cleanUserId = requireNonBlank(requesterUserId, "requesterUserId");
        String cleanUsername = (requesterUsername != null && !requesterUsername.isBlank())
                ? requesterUsername.trim() : cleanUserId;
        String targetIp = (hostIp != null && !hostIp.isBlank()) ? hostIp.trim() : "127.0.0.1";
        int targetPort = controlPort > 0 ? controlPort : appProperties.getPorts().getControl();
        String requestId = UUID.randomUUID().toString();

        NioControlClient client = new NioControlClient();
        pendingJoinClients.put(requestId, client);

        configureClientHandlers(client, requestId, targetIp, targetPort, future);

        try {
            client.connect(targetIp, targetPort);
            JoinRequestPayload payload = new JoinRequestPayload(
                    requestId,
                    roomId != null && !roomId.isBlank() ? roomId.trim() : null,
                    inviteCode != null && !inviteCode.isBlank() ? inviteCode.trim().toUpperCase(Locale.ROOT) : null,
                    cleanUserId,
                    cleanUsername,
                    resolveLocalIp(),
                    appProperties.getPorts().getTls()
            );
            client.send(MessageType.JOIN_REQUEST, ControlPayloads.toJsonBytes(payload));
        } catch (Exception ex) {
            pendingJoinClients.remove(requestId);
            client.close();
            future.completeExceptionally(ex);
        }

        return future;
    }

    /**
     * Resolves an invite code across discovered LAN hosts (or an optional explicit host:port)
     * and submits a `JOIN_REQUEST` (`0x01`).
     */
    public CompletableFuture<JoinResponsePayload> requestJoinByInviteCode(
            String inviteCode,
            String optionalHostEndpoint,
            String requesterUserId,
            String requesterUsername
    ) {
        String cleanCode = requireNonBlank(inviteCode, "Invite code").toUpperCase(Locale.ROOT);

        // 1. If explicit host[:port] was provided, connect directly to that host
        if (optionalHostEndpoint != null && !optionalHostEndpoint.isBlank()) {
            String raw = optionalHostEndpoint.trim();
            String host = raw;
            int port = appProperties.getPorts().getControl();
            int colon = raw.lastIndexOf(':');
            if (colon > 0 && colon < raw.length() - 1) {
                host = raw.substring(0, colon).trim();
                try {
                    port = Integer.parseInt(raw.substring(colon + 1).trim());
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("Invalid port in host endpoint: " + raw);
                }
            }
            return requestJoinRoom(host, port, null, cleanCode, requesterUserId, requesterUsername);
        }

        // 2. Check if any discovered room hosts are online on the LAN
        if (presenceService != null) {
            List<DiscoveredRoom> discovered = presenceService.getDiscoveredRooms();
            Map<String, Integer> candidateEndpoints = new LinkedHashMap<>();
            for (DiscoveredRoom dr : discovered) {
                if (dr.online() && dr.hostIp() != null && !dr.hostIp().isBlank()) {
                    candidateEndpoints.putIfAbsent(dr.hostIp() + ":" + dr.controlPort(), dr.controlPort());
                }
            }
            if (!candidateEndpoints.isEmpty()) {
                String firstKey = candidateEndpoints.keySet().iterator().next();
                String host = firstKey.substring(0, firstKey.lastIndexOf(':'));
                int port = candidateEndpoints.get(firstKey);
                return requestJoinRoom(host, port, null, cleanCode, requesterUserId, requesterUsername);
            }
        }

        // 3. Fallback to localhost control port
        return requestJoinRoom("127.0.0.1", nioControlServer.getBoundPort(), null, cleanCode, requesterUserId, requesterUsername);
    }

    private void configureClientHandlers(
            NioControlClient client,
            String requestId,
            String hostIp,
            int controlPort,
            CompletableFuture<JoinResponsePayload> joinFuture
    ) {
        client.registerHandler(MessageType.JOIN_RESPONSE, (session, frame) -> {
            JoinResponsePayload resp = ControlPayloads.fromJsonBytes(frame.payload(), JoinResponsePayload.class);
            if (JoinResponsePayload.STATUS_PENDING.equalsIgnoreCase(resp.status())) {
                notifyJoinResponse(resp);
                return;
            }
            pendingJoinClients.remove(requestId);
            if (JoinResponsePayload.STATUS_ACCEPTED.equalsIgnoreCase(resp.status()) && resp.room() != null) {
                RoomDto rDto = resp.room();
                Room joined = new Room(
                        rDto.roomId(),
                        rDto.roomName(),
                        rDto.inviteCode() != null ? rDto.inviteCode() : "LAN",
                        rDto.hostUserId(),
                        rDto.hostUsername(),
                        hostIp != null && !hostIp.isBlank() ? hostIp : rDto.hostIp(),
                        controlPort > 0 ? controlPort : rDto.controlPort(),
                        rDto.maxMembers(),
                        Instant.now()
                );
                joinedRooms.put(joined.getId(), joined);
                NioControlClient prev = roomClients.put(joined.getId(), client);
                if (prev != null && prev != client) {
                    prev.close();
                }
                client.addDisconnectListener(() -> handleHostDisconnectedForJoinedRoom(joined.getId()));

                if (resp.members() != null) {
                    updateRemoteMemberCache(joined.getId(), resp.members());
                }
                if (resp.messages() != null) {
                    chatService.importRoomHistory(joined.getId(), resp.messages());
                }
                if (resp.files() != null) {
                    updateRemoteFileCache(joined.getId(), resp.files());
                }
                if (roomPauseService != null) {
                    roomPauseService.resumeRoom(joined.getId());
                }
                this.activeRoomId = joined.getId();
                notifyRoomsChanged();
                notifyMemberListChanged(joined.getId());
                notifyRoomFilesChanged(joined.getId());
            } else {
                client.close();
            }
            if (!joinFuture.isDone()) {
                joinFuture.complete(resp);
            }
            notifyJoinResponse(resp);
        });

        client.registerHandler(MessageType.CHAT_MSG, (session, frame) ->
                chatService.handleIncomingMessageOnClient(frame));

        client.registerHandler(MessageType.MEMBER_CONTROL, (session, frame) ->
                handleClientMemberControl(frame));

        client.registerHandler(MessageType.PEER_LOOKUP, (session, frame) ->
                handleClientPeerLookupResponse(frame));

        client.registerHandler(MessageType.TOKEN_REQUEST, (session, frame) ->
                handleClientTokenResponse(frame));

        client.registerHandler(MessageType.OWNERSHIP_TRANSFER, (session, frame) ->
                handleClientOwnershipTransfer(client, frame));

        if (groupFileService != null) {
            client.registerHandler(MessageType.FILE_META, (session, frame) ->
                    handleClientFileMeta(session, frame));
            client.registerHandler(MessageType.FILE_CHUNK, (session, frame) ->
                    groupFileService.handleFileChunk(session.getSessionId(), frame.payload()));
        }
    }

    /**
     * Host handler for `0x01 JOIN_REQUEST`.
     * Enforces 20-member room cap and queues a `PENDING` JoinRequest for Host approval.
     */
    @Transactional
    public void handleServerJoinRequest(PeerSession session, Frame frame) {
        JoinRequestPayload req = ControlPayloads.fromJsonBytes(frame.payload(), JoinRequestPayload.class);
        String requestId = req.requestId() != null ? req.requestId() : UUID.randomUUID().toString();

        Optional<Room> roomOpt = Optional.empty();
        if (req.roomId() != null && !req.roomId().isBlank()) {
            roomOpt = roomRepository.findById(req.roomId().trim());
        }
        if (roomOpt.isEmpty() && req.inviteCode() != null && !req.inviteCode().isBlank()) {
            roomOpt = roomRepository.findByInviteCodeIgnoreCase(req.inviteCode().trim());
        }

        if (roomOpt.isEmpty()) {
            JoinResponsePayload rejected = new JoinResponsePayload(
                    requestId,
                    JoinResponsePayload.STATUS_REJECTED,
                    "Room or invite code not found on this host.",
                    null, null, null, null
            );
            nioControlServer.sendToSession(session, MessageType.JOIN_RESPONSE, ControlPayloads.toJsonBytes(rejected));
            return;
        }

        Room room = roomOpt.get();
        // Verify invite code if one was supplied
        if (req.inviteCode() != null && !req.inviteCode().isBlank()
                && !room.getInviteCode().equalsIgnoreCase(req.inviteCode().trim())) {
            JoinResponsePayload rejected = new JoinResponsePayload(
                    requestId,
                    JoinResponsePayload.STATUS_REJECTED,
                    "Invalid invite code for room '" + room.getName() + "'.",
                    null, null, null, null
            );
            nioControlServer.sendToSession(session, MessageType.JOIN_RESPONSE, ControlPayloads.toJsonBytes(rejected));
            return;
        }

        // Check 20-member room cap before queuing
        long currentMembers = roomMemberRepository.countByRoomId(room.getId());
        boolean alreadyMember = roomMemberRepository.existsByRoomIdAndUserId(room.getId(), req.userId());
        if (!alreadyMember && currentMembers >= room.getMaxMembers()) {
            JoinResponsePayload fullResp = new JoinResponsePayload(
                    requestId,
                    JoinResponsePayload.STATUS_REJECTED,
                    "Room is full (" + currentMembers + " / " + room.getMaxMembers() + " members).",
                    null, null, null, null
            );
            nioControlServer.sendToSession(session, MessageType.JOIN_RESPONSE, ControlPayloads.toJsonBytes(fullResp));
            return;
        }

        String remoteIp = extractRemoteIp(session, req.clientIp());
        int tlsPort = req.tlsPort() > 0 ? req.tlsPort() : appProperties.getPorts().getTls();

        session.setUserId(req.userId());

        // Anyone (including rejected/removed/former members) can submit a new join request at any time.
        // If there is already a PENDING request for this user+room, update its session binding.
        Optional<JoinRequest> existingPending = joinRequestRepository
                .findFirstByRoomIdAndRequesterUserIdAndStatus(room.getId(), req.userId(), JoinRequest.Status.PENDING);

        JoinRequest savedReq;
        if (existingPending.isPresent()) {
            JoinRequest existing = existingPending.get();
            existing.setRequesterUsername(req.username() != null ? req.username() : req.userId());
            existing.setRequesterIp(remoteIp);
            existing.setRequesterTlsPort(tlsPort);
            existing.setRequestedAt(Instant.now());
            savedReq = joinRequestRepository.save(existing);
        } else {
            JoinRequest joinRequest = new JoinRequest(
                    requestId,
                    room.getId(),
                    req.userId(),
                    req.username(),
                    remoteIp,
                    tlsPort,
                    req.inviteCode(),
                    JoinRequest.Status.PENDING,
                    Instant.now(),
                    null
            );
            savedReq = joinRequestRepository.save(joinRequest);
        }

        pendingHostJoinSessions.put(savedReq.getId(), session);

        // Send PENDING acknowledgement so requester knows the host received their request
        JoinResponsePayload pendingAck = new JoinResponsePayload(
                savedReq.getId(),
                JoinResponsePayload.STATUS_PENDING,
                "Waiting for host approval in '" + room.getName() + "'...",
                toRoomDto(room),
                null, null, null
        );
        nioControlServer.sendToSession(session, MessageType.JOIN_RESPONSE, ControlPayloads.toJsonBytes(pendingAck));
        notifyJoinRequestsChanged(room.getId());
    }

    /**
     * Host approves a pending JoinRequest (`0x02 JOIN_RESPONSE ACCEPTED` with 7-day history).
     */
    @Transactional
    public JoinRequest acceptJoinRequest(String requestId) {
        JoinRequest req = joinRequestRepository.findById(requireNonBlank(requestId, "requestId"))
                .orElseThrow(() -> new IllegalArgumentException("Join request not found: " + requestId));

        if (req.getStatus() != JoinRequest.Status.PENDING) {
            return req;
        }

        Room room = roomRepository.findById(req.getRoomId())
                .orElseThrow(() -> new IllegalStateException("Room not found: " + req.getRoomId()));

        long currentCount = roomMemberRepository.countByRoomId(room.getId());
        Optional<RoomMember> existingMember = roomMemberRepository.findByRoomIdAndUserId(room.getId(), req.getRequesterUserId());
        if (existingMember.isEmpty() && currentCount >= room.getMaxMembers()) {
            req.setStatus(JoinRequest.Status.REJECTED);
            req.setDecidedAt(Instant.now());
            joinRequestRepository.save(req);
            PeerSession session = pendingHostJoinSessions.remove(req.getId());
            if (session != null) {
                JoinResponsePayload fullResp = new JoinResponsePayload(
                        req.getId(),
                        JoinResponsePayload.STATUS_REJECTED,
                        "Room reached maximum capacity (" + room.getMaxMembers() + " members).",
                        null, null, null, null
                );
                nioControlServer.sendToSession(session, MessageType.JOIN_RESPONSE, ControlPayloads.toJsonBytes(fullResp));
            }
            notifyJoinRequestsChanged(room.getId());
            throw new IllegalStateException("Room is at maximum capacity (" + room.getMaxMembers() + " members)");
        }

        req.setStatus(JoinRequest.Status.ACCEPTED);
        req.setDecidedAt(Instant.now());
        JoinRequest savedReq = joinRequestRepository.save(req);

        RoomMember member = existingMember.orElseGet(() -> new RoomMember(
                UUID.randomUUID().toString(),
                room.getId(),
                req.getRequesterUserId(),
                req.getRequesterUsername(),
                req.getRequesterIp(),
                req.getRequesterTlsPort(),
                Instant.now()
        ));
        member.setUsername(req.getRequesterUsername());
        member.setLastKnownIp(req.getRequesterIp());
        member.setTlsPort(req.getRequesterTlsPort());
        roomMemberRepository.save(member);

        PeerSession session = pendingHostJoinSessions.remove(req.getId());
        if (session != null) {
            session.setUserId(req.getRequesterUserId());
            session.setRoomId(room.getId());
        }

        List<MemberDto> memberDtos = getRoomMemberDtos(room.getId());
        List<ChatMessageDto> historyMessages = get7DayMessageHistoryDtos(room.getId());
        List<FileSummaryDto> historyFiles = get7DayFileHistoryDtos(room.getId());

        if (session != null) {
            JoinResponsePayload accepted = new JoinResponsePayload(
                    req.getId(),
                    JoinResponsePayload.STATUS_ACCEPTED,
                    "Joined room '" + room.getName() + "'",
                    toRoomDto(room),
                    memberDtos,
                    historyMessages,
                    historyFiles
            );
            nioControlServer.sendToSession(session, MessageType.JOIN_RESPONSE, ControlPayloads.toJsonBytes(accepted));
        }

        // Broadcast updated member list to all members in the room
        MemberControlPayload joinedBroadcast = new MemberControlPayload(
                MemberControlPayload.ACTION_MEMBER_JOINED,
                room.getId(),
                room.getHostUserId(),
                member.getUserId(),
                member.getUsername(),
                null,
                0,
                memberDtos,
                member.getUsername() + " joined the room."
        );
        nioControlServer.broadcastToRoom(
                room.getId(),
                MessageType.MEMBER_CONTROL,
                ControlPayloads.toJsonBytes(joinedBroadcast),
                null
        );

        updateDiscoveryHostedRoomCount(room);
        notifyJoinRequestsChanged(room.getId());
        notifyMemberListChanged(room.getId());
        return savedReq;
    }

    /**
     * Host rejects a pending JoinRequest (`0x02 JOIN_RESPONSE REJECTED`).
     */
    @Transactional
    public JoinRequest rejectJoinRequest(String requestId, String reason) {
        JoinRequest req = joinRequestRepository.findById(requireNonBlank(requestId, "requestId"))
                .orElseThrow(() -> new IllegalArgumentException("Join request not found: " + requestId));

        req.setStatus(JoinRequest.Status.REJECTED);
        req.setDecidedAt(Instant.now());
        JoinRequest saved = joinRequestRepository.save(req);

        PeerSession session = pendingHostJoinSessions.remove(req.getId());
        if (session != null) {
            JoinResponsePayload rejected = new JoinResponsePayload(
                    req.getId(),
                    JoinResponsePayload.STATUS_REJECTED,
                    reason != null && !reason.isBlank() ? reason : "Join request was declined by the room host.",
                    null, null, null, null
            );
            nioControlServer.sendToSession(session, MessageType.JOIN_RESPONSE, ControlPayloads.toJsonBytes(rejected));
        }

        notifyJoinRequestsChanged(req.getRoomId());
        return saved;
    }

    @Transactional(readOnly = true)
    public List<JoinRequest> getPendingJoinRequests(String roomId) {
        if (roomId == null || roomId.isBlank()) {
            return List.of();
        }
        return joinRequestRepository.findByRoomIdAndStatusOrderByRequestedAtAsc(
                roomId.trim(), JoinRequest.Status.PENDING);
    }

    // =========================================================================
    // MEMBER CONTROL (0x07 Kick, Leave, Delete Room)
    // =========================================================================

    /**
     * Host removes (kicks) a member from the room (`0x07 MEMBER_CONTROL ACTION_MEMBER_KICKED`).
     */
    @Transactional
    public void kickMember(String roomId, String hostUserId, String targetUserId) {
        String cleanRoomId = requireNonBlank(roomId, "roomId");
        String cleanHostId = requireNonBlank(hostUserId, "hostUserId");
        String cleanTargetId = requireNonBlank(targetUserId, "targetUserId");

        Room room = roomRepository.findById(cleanRoomId)
                .orElseThrow(() -> new IllegalArgumentException("Room not found: " + cleanRoomId));

        if (!cleanHostId.equals(room.getHostUserId())) {
            throw new SecurityException("Only the room host can remove members");
        }
        if (cleanHostId.equals(cleanTargetId)) {
            throw new IllegalArgumentException("Host cannot kick themselves");
        }

        Optional<RoomMember> targetOpt = roomMemberRepository.findByRoomIdAndUserId(cleanRoomId, cleanTargetId);
        String targetName = targetOpt.map(RoomMember::getUsername).orElse(cleanTargetId);
        roomMemberRepository.deleteByRoomIdAndUserId(cleanRoomId, cleanTargetId);

        List<MemberDto> updatedMembers = getRoomMemberDtos(cleanRoomId);
        MemberControlPayload kickPayload = new MemberControlPayload(
                MemberControlPayload.ACTION_MEMBER_KICKED,
                cleanRoomId,
                cleanHostId,
                cleanTargetId,
                targetName,
                null,
                0,
                updatedMembers,
                targetName + " was removed from the room."
        );
        byte[] bytes = ControlPayloads.toJsonBytes(kickPayload);

        // Notify everyone (including the kicked user) and then disassociate kicked user's room session
        nioControlServer.broadcastToRoom(cleanRoomId, MessageType.MEMBER_CONTROL, bytes, null);
        for (PeerSession s : nioControlServer.getActiveSessions()) {
            if (cleanRoomId.equals(s.getRoomId()) && cleanTargetId.equals(s.getUserId())) {
                s.setRoomId(null);
            }
        }

        updateDiscoveryHostedRoomCount(room);
        notifyMemberListChanged(cleanRoomId);
    }

    /**
     * Member leaves a joined room (`0x07 MEMBER_CONTROL ACTION_MEMBER_LEFT`).
     */
    @Transactional
    public void leaveRoom(String roomId, String userId) {
        String cleanRoomId = requireNonBlank(roomId, "roomId");
        String cleanUserId = requireNonBlank(userId, "userId");

        NioControlClient client = roomClients.remove(cleanRoomId);
        if (client != null) {
            if (client.isConnected()) {
                try {
                    MemberControlPayload leaveMsg = new MemberControlPayload(
                            MemberControlPayload.ACTION_MEMBER_LEFT,
                            cleanRoomId,
                            cleanUserId,
                            cleanUserId,
                            null,
                            null,
                            0,
                            null,
                            "Member left room"
                    );
                    client.send(MessageType.MEMBER_CONTROL, ControlPayloads.toJsonBytes(leaveMsg));
                } catch (Exception ignored) {
                }
            }
            client.close();
        }

        joinedRooms.remove(cleanRoomId);
        remoteRoomMembers.remove(cleanRoomId);
        remoteRoomFiles.remove(cleanRoomId);
        if (cleanRoomId.equals(activeRoomId)) {
            activeRoomId = resolveNextActiveRoomId();
        }
        notifyRoomsChanged();
        notifyRoomRemovedOrLeft(cleanRoomId, "You left the room.");
    }

    /**
     * Host deletes a hosted room (`0x07 MEMBER_CONTROL ACTION_ROOM_DELETED`).
     */
    @Transactional
    public void deleteRoom(String roomId, String hostUserId) {
        String cleanRoomId = requireNonBlank(roomId, "roomId");
        String cleanHostId = requireNonBlank(hostUserId, "hostUserId");

        Room room = roomRepository.findById(cleanRoomId)
                .orElseThrow(() -> new IllegalArgumentException("Room not found: " + cleanRoomId));

        if (!cleanHostId.equals(room.getHostUserId())) {
            throw new SecurityException("Only the room host can delete the room");
        }

        MemberControlPayload deletePayload = new MemberControlPayload(
                MemberControlPayload.ACTION_ROOM_DELETED,
                cleanRoomId,
                cleanHostId,
                null,
                null,
                null,
                0,
                List.of(),
                "Room '" + room.getName() + "' was deleted by the host."
        );
        nioControlServer.broadcastToRoom(
                cleanRoomId,
                MessageType.MEMBER_CONTROL,
                ControlPayloads.toJsonBytes(deletePayload),
                null
        );

        for (PeerSession s : nioControlServer.getActiveSessions()) {
            if (cleanRoomId.equals(s.getRoomId())) {
                s.setRoomId(null);
            }
        }

        if (discoveryService != null) {
            discoveryService.unregisterHostedRoom(cleanRoomId);
        }

        joinRequestRepository.deleteByRoomId(cleanRoomId);
        roomMemberRepository.deleteByRoomId(cleanRoomId);
        groupMessageRepository.deleteByRoomId(cleanRoomId);
        chatService.clearRoomMessages(cleanRoomId);

        if (fileRecordRepository != null) {
            List<FileRecord> roomFiles = fileRecordRepository.findByRoomIdAndRecipientIdIsNullOrderByUploadedAtAsc(cleanRoomId);
            for (FileRecord record : roomFiles) {
                if (fileStorageService != null && record.getStoredPath() != null) {
                    fileStorageService.deleteQuietly(Path.of(record.getStoredPath()));
                }
                fileRecordRepository.delete(record);
            }
        }

        roomRepository.delete(room);
        if (cleanRoomId.equals(activeRoomId)) {
            activeRoomId = resolveNextActiveRoomId();
        }
        notifyRoomsChanged();
        notifyRoomRemovedOrLeft(cleanRoomId, "Room '" + room.getName() + "' deleted.");
    }

    @Transactional
    protected void handleServerMemberControl(PeerSession session, Frame frame) {
        MemberControlPayload payload = ControlPayloads.fromJsonBytes(frame.payload(), MemberControlPayload.class);
        if (payload.roomId() == null) {
            return;
        }
        String roomId = payload.roomId().trim();
        if (MemberControlPayload.ACTION_MEMBER_LEFT.equalsIgnoreCase(payload.action()) && payload.targetUserId() != null) {
            Optional<RoomMember> memberOpt = roomMemberRepository.findByRoomIdAndUserId(roomId, payload.targetUserId());
            String username = memberOpt.map(RoomMember::getUsername).orElse(payload.targetUserId());
            roomMemberRepository.deleteByRoomIdAndUserId(roomId, payload.targetUserId());
            if (session != null) {
                session.setRoomId(null);
            }

            List<MemberDto> updated = getRoomMemberDtos(roomId);
            MemberControlPayload broadcast = new MemberControlPayload(
                    MemberControlPayload.ACTION_MEMBER_LEFT,
                    roomId,
                    payload.targetUserId(),
                    payload.targetUserId(),
                    username,
                    null,
                    0,
                    updated,
                    username + " left the room."
            );
            nioControlServer.broadcastToRoom(roomId, MessageType.MEMBER_CONTROL, ControlPayloads.toJsonBytes(broadcast), null);
            roomRepository.findById(roomId).ifPresent(this::updateDiscoveryHostedRoomCount);
            notifyMemberListChanged(roomId);
        }
    }

    private void handleClientMemberControl(Frame frame) {
        MemberControlPayload payload = ControlPayloads.fromJsonBytes(frame.payload(), MemberControlPayload.class);
        if (payload.roomId() == null) {
            return;
        }
        String roomId = payload.roomId().trim();
        String localUserId = getCurrentUserId();

        if (MemberControlPayload.ACTION_ROOM_DELETED.equalsIgnoreCase(payload.action())) {
            NioControlClient client = roomClients.remove(roomId);
            if (client != null) {
                client.close();
            }
            joinedRooms.remove(roomId);
            remoteRoomMembers.remove(roomId);
            remoteRoomFiles.remove(roomId);
            if (roomId.equals(activeRoomId)) {
                activeRoomId = resolveNextActiveRoomId();
            }
            notifyRoomsChanged();
            notifyRoomRemovedOrLeft(roomId, payload.reason() != null ? payload.reason() : "Room was deleted by host.");
            return;
        }

        if (MemberControlPayload.ACTION_MEMBER_KICKED.equalsIgnoreCase(payload.action())
                && localUserId != null
                && localUserId.equals(payload.targetUserId())) {
            NioControlClient client = roomClients.remove(roomId);
            if (client != null) {
                client.close();
            }
            joinedRooms.remove(roomId);
            remoteRoomMembers.remove(roomId);
            remoteRoomFiles.remove(roomId);
            if (roomId.equals(activeRoomId)) {
                activeRoomId = resolveNextActiveRoomId();
            }
            notifyRoomsChanged();
            notifyRoomRemovedOrLeft(roomId, "You were removed from the room by the host.");
            return;
        }

        if (payload.members() != null) {
            updateRemoteMemberCache(roomId, payload.members());
            notifyMemberListChanged(roomId);
        }
    }

    // =========================================================================
    // PEER LOOKUP (0x06 PEER_LOOKUP - Member 4 Contract)
    // =========================================================================

    @Override
    public CompletableFuture<PeerEndpoint> lookup(String targetUserId) {
        CompletableFuture<PeerEndpoint> future = new CompletableFuture<>();
        if (targetUserId == null || targetUserId.isBlank()) {
            future.completeExceptionally(new IllegalArgumentException("targetUserId must not be blank"));
            return future;
        }
        String cleanTarget = targetUserId.trim();

        // 1. Check local H2 room_members first (if this device hosts a room containing targetUserId)
        for (Room hosted : roomRepository.findAll()) {
            Optional<RoomMember> found = roomMemberRepository.findByRoomIdAndUserId(hosted.getId(), cleanTarget);
            if (found.isPresent()) {
                RoomMember rm = found.get();
                // Prefer fresh UDP 5002 presence IP/tlsPort if online
                if (presenceService != null) {
                    Optional<PeerStatus> ps = presenceService.getPeerStatus(cleanTarget);
                    if (ps.isPresent() && ps.get().online()) {
                        future.complete(new PeerEndpoint(ps.get().ip(), ps.get().tlsPort()));
                        return future;
                    }
                }
                future.complete(new PeerEndpoint(rm.getLastKnownIp(), rm.getTlsPort()));
                return future;
            }
        }

        // 2. If connected to a remote Room Host, send 0x06 PEER_LOOKUP over TCP 5000
        String targetRoomId = activeRoomId;
        NioControlClient client = targetRoomId != null ? roomClients.get(targetRoomId) : null;
        if (client == null && !roomClients.isEmpty()) {
            Map.Entry<String, NioControlClient> first = roomClients.entrySet().iterator().next();
            targetRoomId = first.getKey();
            client = first.getValue();
        }

        if (client != null && client.isConnected()) {
            String correlationId = UUID.randomUUID().toString();
            pendingPeerLookups.put(correlationId, future);
            PeerLookupPayload req = PeerLookupPayload.request(
                    correlationId,
                    targetRoomId,
                    getCurrentUserId(),
                    cleanTarget
            );
            try {
                client.send(MessageType.PEER_LOOKUP, ControlPayloads.toJsonBytes(req));
                future.orTimeout(5, TimeUnit.SECONDS)
                        .whenComplete((res, ex) -> pendingPeerLookups.remove(correlationId));
                return future;
            } catch (Exception ex) {
                pendingPeerLookups.remove(correlationId);
            }
        }

        // 3. Fallback: Check cached remote room members or live PresenceService
        for (List<RoomMember> memberList : remoteRoomMembers.values()) {
            for (RoomMember rm : memberList) {
                if (cleanTarget.equals(rm.getUserId())) {
                    future.complete(new PeerEndpoint(rm.getLastKnownIp(), rm.getTlsPort()));
                    return future;
                }
            }
        }

        if (presenceService != null) {
            Optional<PeerStatus> ps = presenceService.getPeerStatus(cleanTarget);
            if (ps.isPresent() && ps.get().online()) {
                future.complete(new PeerEndpoint(ps.get().ip(), ps.get().tlsPort()));
                return future;
            }
        }

        future.completeExceptionally(new IllegalStateException("Peer endpoint not found for user: " + cleanTarget));
        return future;
    }

    @Transactional(readOnly = true)
    public void handleServerPeerLookup(PeerSession session, Frame frame) {
        PeerLookupPayload req = ControlPayloads.fromJsonBytes(frame.payload(), PeerLookupPayload.class);
        String targetUserId = req.targetUserId();
        if (targetUserId == null || targetUserId.isBlank()) {
            return;
        }

        Optional<RoomMember> foundMember = Optional.empty();
        if (req.roomId() != null && !req.roomId().isBlank()) {
            foundMember = roomMemberRepository.findByRoomIdAndUserId(req.roomId().trim(), targetUserId.trim());
        }
        if (foundMember.isEmpty()) {
            for (Room room : roomRepository.findAll()) {
                foundMember = roomMemberRepository.findByRoomIdAndUserId(room.getId(), targetUserId.trim());
                if (foundMember.isPresent()) {
                    break;
                }
            }
        }

        PeerLookupPayload response;
        if (foundMember.isPresent()) {
            RoomMember rm = foundMember.get();
            String ip = rm.getLastKnownIp();
            int tlsPort = rm.getTlsPort();
            if (presenceService != null) {
                Optional<PeerStatus> ps = presenceService.getPeerStatus(targetUserId.trim());
                if (ps.isPresent() && ps.get().online()) {
                    ip = ps.get().ip();
                    tlsPort = ps.get().tlsPort();
                }
            }
            response = PeerLookupPayload.responseFound(req.correlationId(), req.roomId(), targetUserId, ip, tlsPort);
        } else if (presenceService != null && presenceService.getPeerStatus(targetUserId.trim()).isPresent()) {
            PeerStatus ps = presenceService.getPeerStatus(targetUserId.trim()).get();
            response = PeerLookupPayload.responseFound(req.correlationId(), req.roomId(), targetUserId, ps.ip(), ps.tlsPort());
        } else {
            response = PeerLookupPayload.responseNotFound(
                    req.correlationId(), req.roomId(), targetUserId, "Target peer not found in room");
        }

        nioControlServer.sendToSession(session, MessageType.PEER_LOOKUP, ControlPayloads.toJsonBytes(response));
    }

    private void handleClientPeerLookupResponse(Frame frame) {
        PeerLookupPayload resp = ControlPayloads.fromJsonBytes(frame.payload(), PeerLookupPayload.class);
        if (resp.correlationId() == null) {
            return;
        }
        CompletableFuture<PeerEndpoint> future = pendingPeerLookups.remove(resp.correlationId());
        if (future != null) {
            if (resp.found() && resp.targetIp() != null && resp.targetTlsPort() > 0) {
                future.complete(new PeerEndpoint(resp.targetIp(), resp.targetTlsPort()));
            } else {
                future.completeExceptionally(new IllegalStateException(
                        resp.error() != null ? resp.error() : "Peer lookup failed for " + resp.targetUserId()));
            }
        }
    }

    // =========================================================================
    // TOKEN REQUEST (0x09 TOKEN_REQUEST - Member 5 Contract)
    // =========================================================================

    @Override
    public String requestDownloadUrl(String fileId, String roomHostIp) {
        String cleanFileId = requireNonBlank(fileId, "fileId");

        // 1. If the file exists locally on this device (host or already downloaded), create local token directly
        if (downloadTokenService != null) {
            try {
                DownloadToken token = downloadTokenService.createTokenForFileRecord(cleanFileId, getCurrentUserId());
                return downloadTokenService.buildDownloadUrl(
                        token.getToken(),
                        roomHostIp != null && !roomHostIp.isBlank() ? roomHostIp : resolveLocalIp(),
                        appProperties.getPorts().getHttp()
                );
            } catch (IllegalArgumentException ignored) {
                // FileRecord not stored locally; request token from remote Room Host over TCP 5000
            }
        }

        // 2. Request token over TCP 5000 (0x09 TOKEN_REQUEST) from remote Room Host
        NioControlClient client = resolveClientForHost(roomHostIp);
        if (client != null && client.isConnected()) {
            String correlationId = UUID.randomUUID().toString();
            CompletableFuture<String> future = new CompletableFuture<>();
            pendingTokenRequests.put(correlationId, future);

            TokenRequestPayload req = TokenRequestPayload.request(
                    correlationId,
                    activeRoomId,
                    getCurrentUserId(),
                    cleanFileId
            );
            try {
                client.send(MessageType.TOKEN_REQUEST, ControlPayloads.toJsonBytes(req));
                return future.get(5, TimeUnit.SECONDS);
            } catch (Exception ex) {
                throw new IllegalStateException("Failed to request HTTP 8080 token from host: " + ex.getMessage(), ex);
            } finally {
                pendingTokenRequests.remove(correlationId);
            }
        }

        throw new IllegalStateException("Cannot generate download link: file not local and not connected to room host");
    }

    public void handleServerTokenRequest(PeerSession session, Frame frame) {
        TokenRequestPayload req = ControlPayloads.fromJsonBytes(frame.payload(), TokenRequestPayload.class);
        if (req.fileId() == null || downloadTokenService == null) {
            return;
        }
        TokenRequestPayload resp;
        try {
            String userId = req.requesterUserId() != null ? req.requesterUserId() : "remote-member";
            DownloadToken token = downloadTokenService.createTokenForFileRecord(req.fileId(), userId);
            String url = downloadTokenService.buildDownloadUrl(token);
            resp = TokenRequestPayload.responseSuccess(req.correlationId(), req.roomId(), req.fileId(), url);
        } catch (Exception ex) {
            resp = TokenRequestPayload.responseError(req.correlationId(), req.roomId(), req.fileId(), ex.getMessage());
        }
        nioControlServer.sendToSession(session, MessageType.TOKEN_REQUEST, ControlPayloads.toJsonBytes(resp));
    }

    private void handleClientTokenResponse(Frame frame) {
        TokenRequestPayload resp = ControlPayloads.fromJsonBytes(frame.payload(), TokenRequestPayload.class);
        if (resp.correlationId() == null) {
            return;
        }
        CompletableFuture<String> future = pendingTokenRequests.remove(resp.correlationId());
        if (future != null) {
            if (resp.downloadUrl() != null && !resp.downloadUrl().isBlank()) {
                future.complete(resp.downloadUrl());
            } else {
                future.completeExceptionally(new IllegalStateException(
                        resp.error() != null ? resp.error() : "Host failed to issue download token"));
            }
        }
    }

    // =========================================================================
    // GROUP FILE TRANSPORT (0x04 FILE_META & 0x05 FILE_CHUNK - Member 3 Contract)
    // =========================================================================

    @Override
    public void sendToSession(String sessionId, MessageType type, byte[] payload) {
        nioControlServer.sendToSessionId(sessionId, type, payload);
    }

    @Override
    public void broadcastToRoom(String roomId, MessageType type, byte[] payload, String excludeSessionId) {
        nioControlServer.broadcastToRoom(roomId, type, payload, excludeSessionId);
    }

    @Override
    public void sendToHost(MessageType type, byte[] payload) {
        String targetRoomId = activeRoomId;
        if (targetRoomId != null && isHostOfRoom(targetRoomId, getCurrentUserId())) {
            // Local device IS the host: route directly into local server handler
            if (type == MessageType.FILE_META && groupFileService != null) {
                groupFileService.handleFileMeta("local-host", payload);
                return;
            } else if (type == MessageType.FILE_CHUNK && groupFileService != null) {
                groupFileService.handleFileChunk("local-host", payload);
                return;
            } else if (type == MessageType.OWNERSHIP_TRANSFER) {
                OwnershipMessage msg = OwnershipMessage.fromBytes(payload);
                if (msg.targetUserId() != null) {
                    nioControlServer.sendToUserInRoom(msg.roomId(), msg.targetUserId(), type, payload);
                } else {
                    nioControlServer.broadcastToRoom(msg.roomId(), type, payload, null);
                }
                return;
            }
        }

        NioControlClient client = targetRoomId != null ? roomClients.get(targetRoomId) : null;
        if (client == null && !roomClients.isEmpty()) {
            client = roomClients.values().iterator().next();
        }
        if (client != null && client.isConnected()) {
            client.send(type, payload);
        } else {
            throw new IllegalStateException("No active TCP 5000 connection to Room Host");
        }
    }

    private void handleClientFileMeta(PeerSession session, Frame frame) {
        try {
            com.sharewithus.transfer.FileMetadata meta = com.sharewithus.transfer.FileMetadata.fromBytes(frame.payload());
            if (meta.roomId() != null) {
                FileRecord summaryRecord = new FileRecord(
                        meta.transferId(),
                        meta.roomId(),
                        meta.senderId(),
                        null,
                        meta.fileName(),
                        null,
                        meta.sizeBytes(),
                        meta.sha256Hash(),
                        meta.contentType(),
                        Instant.now()
                );
                List<FileRecord> list = remoteRoomFiles.computeIfAbsent(
                        meta.roomId(), k -> new CopyOnWriteArrayList<>());
                list.removeIf(r -> r.getId().equals(summaryRecord.getId()));
                list.add(summaryRecord);
                notifyRoomFilesChanged(meta.roomId());
            }
        } catch (Exception ex) {
            log.debug("Failed to parse broadcast FILE_META on client: {}", ex.getMessage());
        }
    }

    // =========================================================================
    // OWNERSHIP TRANSFER (0x08 OWNERSHIP_TRANSFER - Member 3 Integration)
    // =========================================================================

    private void handleServerOwnershipTransfer(PeerSession session, Frame frame) {
        OwnershipMessage msg = OwnershipMessage.fromBytes(frame.payload());
        if (msg.action() == OwnershipMessage.Action.ACK && ownershipService != null) {
            ownershipService.completeOldHostHandover(msg.roomId(), msg.senderUserId());
        } else if (msg.action() == OwnershipMessage.Action.REJECT && ownershipService != null) {
            ownershipService.abortOldHostHandover(msg.roomId(), msg.reason());
        }
    }

    private void handleClientOwnershipTransfer(NioControlClient client, Frame frame) {
        if (ownershipService == null || fileStorageService == null) {
            return;
        }
        OwnershipMessage msg = OwnershipMessage.fromBytes(frame.payload());
        String roomId = msg.roomId();
        if (roomId == null) {
            return;
        }

        try {
            if (msg.action() == OwnershipMessage.Action.OFFER && msg.snapshot() != null) {
                incomingOwnershipSnapshots.put(roomId, msg.snapshot());
                incomingOwnershipStagedFiles.put(roomId, new ConcurrentHashMap<>());
                if (msg.snapshot().files().isEmpty()) {
                    finalizeIncomingOwnershipAdoption(client, roomId);
                }
            } else if (msg.action() == OwnershipMessage.Action.FILE_CHUNK && msg.fileId() != null) {
                Map<String, Path> stagedMap = incomingOwnershipStagedFiles
                        .computeIfAbsent(roomId, k -> new ConcurrentHashMap<>());
                Path stagedFile = stagedMap.computeIfAbsent(msg.fileId(), id -> {
                    try {
                        return fileStorageService.createTempFile("own-" + id);
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                });
                try (FileChannel fc = fileStorageService.openWriteChannel(stagedFile)) {
                    fc.position(fc.size());
                    fileStorageService.writeChunk(fc, msg.chunkData());
                }
                if (msg.chunkIndex() + 1 >= msg.totalChunks()) {
                    OwnershipSnapshot snap = incomingOwnershipSnapshots.get(roomId);
                    if (snap != null && stagedMap.size() >= snap.files().size()) {
                        finalizeIncomingOwnershipAdoption(client, roomId);
                    }
                }
            }
        } catch (Exception ex) {
            log.error("Failed processing incoming ownership transfer for room {}: {}", roomId, ex.getMessage(), ex);
            OwnershipMessage reject = OwnershipMessage.reject(roomId, getCurrentUserId(), ex.getMessage());
            client.send(MessageType.OWNERSHIP_TRANSFER, reject.toBytes());
        }
    }

    private void finalizeIncomingOwnershipAdoption(NioControlClient client, String roomId) {
        OwnershipSnapshot snapshot = incomingOwnershipSnapshots.remove(roomId);
        Map<String, Path> stagedFiles = incomingOwnershipStagedFiles.remove(roomId);
        if (snapshot == null) {
            return;
        }
        Room joined = joinedRooms.get(roomId);
        String roomName = joined != null ? joined.getName() : "Adopted Room";
        OwnershipMessage reply = ownershipService.processSnapshotImport(snapshot, stagedFiles, roomName);
        client.send(MessageType.OWNERSHIP_TRANSFER, reply.toBytes());
        if (reply.action() == OwnershipMessage.Action.ACK && joined != null) {
            UserSession user = getCurrentUserSession();
            Room promoted = new Room(
                    roomId,
                    joined.getName(),
                    joined.getInviteCode(),
                    user != null ? user.userId() : snapshot.newHostUserId(),
                    user != null ? user.displayName() : snapshot.newHostUserId(),
                    resolveLocalIp(),
                    nioControlServer.getBoundPort(),
                    joined.getMaxMembers(),
                    Instant.now()
            );
            roomRepository.save(promoted);
            notifyRoomsChanged();
        }
    }

    // =========================================================================
    // HOST DISCONNECT / PAUSE TRACKING
    // =========================================================================

    private void handleHostDisconnectedForJoinedRoom(String roomId) {
        if (roomPauseService != null && joinedRooms.containsKey(roomId)) {
            roomPauseService.pauseRoom(roomId);
        }
    }

    private void checkJoinedRoomHostPresence() {
        if (presenceService == null || roomPauseService == null) {
            return;
        }
        for (Room joined : joinedRooms.values()) {
            Optional<PeerStatus> hostStatus = presenceService.getPeerStatus(joined.getHostUserId());
            if (hostStatus.isPresent()) {
                if (!hostStatus.get().online()) {
                    roomPauseService.pauseRoom(joined.getId());
                } else if (roomPauseService.isRoomPaused(joined.getId())) {
                    NioControlClient client = roomClients.get(joined.getId());
                    if (client != null && client.isConnected()) {
                        roomPauseService.resumeRoom(joined.getId());
                    }
                }
            }
        }
    }

    // =========================================================================
    // QUERIES & HELPERS FOR UI CONTROLLERS
    // =========================================================================

    @Transactional(readOnly = true)
    public List<Room> getAllActiveRoomsForUser(String userId) {
        Map<String, Room> result = new LinkedHashMap<>();
        if (userId != null && !userId.isBlank()) {
            for (Room hosted : roomRepository.findByHostUserIdOrderByCreatedAtDesc(userId.trim())) {
                result.put(hosted.getId(), hosted);
            }
        }
        for (Room joined : joinedRooms.values()) {
            result.putIfAbsent(joined.getId(), joined);
        }
        return new ArrayList<>(result.values());
    }

    @Transactional(readOnly = true)
    public Optional<Room> getRoom(String roomId) {
        if (roomId == null || roomId.isBlank()) {
            return Optional.empty();
        }
        Optional<Room> local = roomRepository.findById(roomId.trim());
        if (local.isPresent()) {
            return local;
        }
        return Optional.ofNullable(joinedRooms.get(roomId.trim()));
    }

    @Transactional(readOnly = true)
    public boolean isHostOfRoom(String roomId, String userId) {
        if (roomId == null || userId == null) {
            return false;
        }
        return roomRepository.findById(roomId.trim())
                .map(r -> userId.trim().equals(r.getHostUserId()))
                .orElse(false);
    }

    @Transactional(readOnly = true)
    public List<RoomMember> getMembersForRoom(String roomId) {
        if (roomId == null || roomId.isBlank()) {
            return List.of();
        }
        List<RoomMember> dbMembers = roomMemberRepository.findByRoomIdOrderByJoinedAtAsc(roomId.trim());
        if (!dbMembers.isEmpty()) {
            return dbMembers;
        }
        List<RoomMember> remote = remoteRoomMembers.get(roomId.trim());
        return remote != null ? List.copyOf(remote) : List.of();
    }

    @Transactional(readOnly = true)
    public List<FileRecord> getFilesForRoom(String roomId) {
        if (roomId == null || roomId.isBlank()) {
            return List.of();
        }
        if (fileRecordRepository != null) {
            List<FileRecord> dbFiles = fileRecordRepository
                    .findByRoomIdAndRecipientIdIsNullOrderByUploadedAtAsc(roomId.trim());
            if (!dbFiles.isEmpty()) {
                return dbFiles;
            }
        }
        List<FileRecord> remote = remoteRoomFiles.get(roomId.trim());
        return remote != null ? List.copyOf(remote) : List.of();
    }

    public String getActiveRoomId() {
        if (activeRoomId == null) {
            activeRoomId = resolveNextActiveRoomId();
        }
        return activeRoomId;
    }

    public void setActiveRoomId(String roomId) {
        this.activeRoomId = roomId;
        notifyRoomsChanged();
    }

    public NioControlClient getClientForRoom(String roomId) {
        return roomId != null ? roomClients.get(roomId.trim()) : null;
    }

    private String resolveNextActiveRoomId() {
        String uid = getCurrentUserId();
        List<Room> all = getAllActiveRoomsForUser(uid);
        return all.isEmpty() ? null : all.get(0).getId();
    }

    private NioControlClient resolveClientForHost(String roomHostIp) {
        if (activeRoomId != null && roomClients.containsKey(activeRoomId)) {
            return roomClients.get(activeRoomId);
        }
        if (roomHostIp != null && !roomHostIp.isBlank()) {
            for (Room joined : joinedRooms.values()) {
                if (roomHostIp.trim().equalsIgnoreCase(joined.getHostIp())) {
                    NioControlClient c = roomClients.get(joined.getId());
                    if (c != null) {
                        return c;
                    }
                }
            }
        }
        return roomClients.values().stream().findFirst().orElse(null);
    }

    private List<MemberDto> getRoomMemberDtos(String roomId) {
        return roomMemberRepository.findByRoomIdOrderByJoinedAtAsc(roomId).stream()
                .map(m -> new MemberDto(
                        m.getUserId(),
                        m.getUsername(),
                        m.getLastKnownIp(),
                        m.getTlsPort(),
                        m.getJoinedAt()))
                .toList();
    }

    private List<ChatMessageDto> get7DayMessageHistoryDtos(String roomId) {
        int days = appProperties.getRetention() != null ? appProperties.getRetention().getDays() : 7;
        Instant cutoff = Instant.now().minus(days, ChronoUnit.DAYS);
        return groupMessageRepository.findByRoomIdAndSentAtAfterOrderBySentAtAsc(roomId, cutoff).stream()
                .map(ChatService::toDto)
                .toList();
    }

    private List<FileSummaryDto> get7DayFileHistoryDtos(String roomId) {
        if (fileRecordRepository == null) {
            return List.of();
        }
        int days = appProperties.getRetention() != null ? appProperties.getRetention().getDays() : 7;
        Instant cutoff = Instant.now().minus(days, ChronoUnit.DAYS);
        return fileRecordRepository.findByUploadedAtAfterAndRoomIdAndRecipientIdIsNull(cutoff, roomId).stream()
                .map(r -> new FileSummaryDto(
                        r.getId(),
                        r.getRoomId(),
                        r.getSenderId(),
                        r.getOriginalName(),
                        r.getSizeBytes(),
                        r.getSha256Hash(),
                        r.getContentType(),
                        r.getUploadedAt()))
                .toList();
    }

    private void updateRemoteMemberCache(String roomId, List<MemberDto> dtos) {
        List<RoomMember> list = new CopyOnWriteArrayList<>();
        for (MemberDto dto : dtos) {
            list.add(new RoomMember(
                    UUID.randomUUID().toString(),
                    roomId,
                    dto.userId(),
                    dto.username(),
                    dto.ip(),
                    dto.tlsPort(),
                    dto.joinedAt()
            ));
        }
        remoteRoomMembers.put(roomId, list);
    }

    private void updateRemoteFileCache(String roomId, List<FileSummaryDto> dtos) {
        List<FileRecord> list = new CopyOnWriteArrayList<>();
        for (FileSummaryDto dto : dtos) {
            list.add(new FileRecord(
                    dto.fileId(),
                    roomId,
                    dto.senderId(),
                    null,
                    dto.originalName(),
                    null,
                    dto.sizeBytes(),
                    dto.sha256Hash(),
                    dto.contentType(),
                    dto.uploadedAt()
            ));
        }
        remoteRoomFiles.put(roomId, list);
    }

    private void updateDiscoveryHostedRoomCount(Room room) {
        if (discoveryService != null) {
            int count = (int) Math.max(1, roomMemberRepository.countByRoomId(room.getId()));
            discoveryService.updateHostedRoom(new HostedRoomInfo(
                    room.getId(),
                    room.getName(),
                    count,
                    room.getMaxMembers()
            ));
        }
    }

    private static RoomDto toRoomDto(Room room) {
        return new RoomDto(
                room.getId(),
                room.getName(),
                room.getInviteCode(),
                room.getHostUserId(),
                room.getHostUsername(),
                room.getHostIp(),
                room.getControlPort(),
                room.getMaxMembers()
        );
    }

    private String resolveLocalIp() {
        if (lanAddressResolver != null) {
            return lanAddressResolver.resolveHostAddress();
        }
        return "127.0.0.1";
    }

    private static String extractRemoteIp(PeerSession session, String fallbackIp) {
        if (session != null) {
            SocketAddress addr = session.getRemoteAddress();
            if (addr instanceof InetSocketAddress inet && inet.getAddress() != null) {
                return inet.getAddress().getHostAddress();
            }
        }
        return (fallbackIp != null && !fallbackIp.isBlank()) ? fallbackIp.trim() : "127.0.0.1";
    }

    private UserSession getCurrentUserSession() {
        if (currentUser != null) {
            return currentUser;
        }
        if (sessionProvider != null) {
            return sessionProvider.getCurrentUser().orElse(null);
        }
        return null;
    }

    private String getCurrentUserId() {
        UserSession s = getCurrentUserSession();
        return s != null ? s.userId() : "local-user";
    }

    private void notifyRoomsChanged() {
        for (RoomEventListener l : listeners) {
            try { l.onRoomsChanged(); } catch (Exception ignored) {}
        }
    }

    private void notifyJoinRequestsChanged(String roomId) {
        for (RoomEventListener l : listeners) {
            try { l.onJoinRequestsChanged(roomId); } catch (Exception ignored) {}
        }
    }

    private void notifyJoinResponse(JoinResponsePayload resp) {
        for (RoomEventListener l : listeners) {
            try { l.onJoinResponseReceived(resp); } catch (Exception ignored) {}
        }
    }

    private void notifyMemberListChanged(String roomId) {
        for (RoomEventListener l : listeners) {
            try { l.onMemberListChanged(roomId); } catch (Exception ignored) {}
        }
    }

    private void notifyRoomRemovedOrLeft(String roomId, String reason) {
        for (RoomEventListener l : listeners) {
            try { l.onRoomRemovedOrLeft(roomId, reason); } catch (Exception ignored) {}
        }
    }

    private void notifyRoomFilesChanged(String roomId) {
        for (RoomEventListener l : listeners) {
            try { l.onRoomFilesChanged(roomId); } catch (Exception ignored) {}
        }
    }

    private static String requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value.trim();
    }
}
