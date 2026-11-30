package com.sharewithus.control;

import com.sharewithus.common.MessageType;
import com.sharewithus.common.SessionProvider;
import com.sharewithus.common.UserSession;
import com.sharewithus.control.ControlPayloads.ChatMessageDto;
import com.sharewithus.transfer.RoomPauseService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiPredicate;
import java.util.function.Function;

/**
 * Member 2 Group Text Chat Service (TCP 5000, MessageType.CHAT_MSG 0x03).
 *
 * Responsibilities:
 * - Validates group text messages (non-blank, <= 4000 chars, room not paused, sender is member).
 * - Persists group messages on the Room Host in H2 (`group_messages` with `recipient_id = null`).
 * - Broadcasts verified group messages to all connected room members over TCP 5000.
 * - Maintains observable message feeds for both hosted and joined rooms on the local client.
 */
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);
    public static final int MAX_MESSAGE_LENGTH = 4000;

    public interface ChatListener {
        void onGroupMessageReceived(GroupMessage message);
    }

    private final GroupMessageRepository groupMessageRepository;
    private final RoomMemberRepository roomMemberRepository;
    private final RoomRepository roomRepository;
    private final NioControlServer nioControlServer;
    private final RoomPauseService roomPauseService;
    private final SessionProvider sessionProvider;

    private final Map<String, CopyOnWriteArrayList<GroupMessage>> inMemoryRoomMessages = new ConcurrentHashMap<>();
    private final Set<String> seenMessageIds = ConcurrentHashMap.newKeySet();
    private final CopyOnWriteArrayList<ChatListener> listeners = new CopyOnWriteArrayList<>();

    private volatile Function<String, NioControlClient> clientLookup;
    private volatile BiPredicate<String, String> hostChecker; // (roomId, userId) -> isHost

    @Autowired
    public ChatService(
            GroupMessageRepository groupMessageRepository,
            RoomMemberRepository roomMemberRepository,
            RoomRepository roomRepository,
            NioControlServer nioControlServer,
            @Autowired(required = false) RoomPauseService roomPauseService,
            @Autowired(required = false) SessionProvider sessionProvider
    ) {
        this.groupMessageRepository = Objects.requireNonNull(groupMessageRepository, "groupMessageRepository must not be null");
        this.roomMemberRepository = Objects.requireNonNull(roomMemberRepository, "roomMemberRepository must not be null");
        this.roomRepository = Objects.requireNonNull(roomRepository, "roomRepository must not be null");
        this.nioControlServer = Objects.requireNonNull(nioControlServer, "nioControlServer must not be null");
        this.roomPauseService = roomPauseService;
        this.sessionProvider = sessionProvider;
    }

    public void setClientLookup(Function<String, NioControlClient> clientLookup) {
        this.clientLookup = clientLookup;
    }

    public void setHostChecker(BiPredicate<String, String> hostChecker) {
        this.hostChecker = hostChecker;
    }

    public void addListener(ChatListener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void removeListener(ChatListener listener) {
        listeners.remove(listener);
    }

    /**
     * Sends a group text message from the local user to {@code roomId}.
     * If the local user is the Room Host, persists to H2 and broadcasts directly via {@link NioControlServer}.
     * If the local user is a remote member, sends {@code CHAT_MSG} (`0x03`) to the host via {@link NioControlClient}.
     */
    public GroupMessage sendGroupMessage(String roomId, String senderId, String senderUsername, String content) {
        String cleanRoomId = validateRequired(roomId, "roomId");
        String cleanSenderId = validateRequired(senderId, "senderId");
        String cleanContent = validateMessageContent(content);
        String cleanUsername = (senderUsername != null && !senderUsername.isBlank()) ? senderUsername.trim() : cleanSenderId;

        if (roomPauseService != null) {
            roomPauseService.validateCanSendInRoom(cleanRoomId);
        }

        boolean isLocalHost = isHostedByLocalUser(cleanRoomId, cleanSenderId);
        if (isLocalHost) {
            if (!roomMemberRepository.existsByRoomIdAndUserId(cleanRoomId, cleanSenderId)) {
                throw new SecurityException("Sender is not a member of room " + cleanRoomId);
            }
            GroupMessage saved = persistAndCacheMessage(
                    UUID.randomUUID().toString(),
                    cleanRoomId,
                    cleanSenderId,
                    cleanUsername,
                    cleanContent,
                    Instant.now()
            );
            ChatMessageDto dto = toDto(saved);
            nioControlServer.broadcastToRoom(cleanRoomId, MessageType.CHAT_MSG, ControlPayloads.toJsonBytes(dto), null);
            notifyListeners(saved);
            return saved;
        } else {
            NioControlClient client = clientLookup != null ? clientLookup.apply(cleanRoomId) : null;
            if (client == null || !client.isConnected()) {
                throw new IllegalStateException("Not connected to room host for room " + cleanRoomId);
            }
            GroupMessage outbound = new GroupMessage(
                    UUID.randomUUID().toString(),
                    cleanRoomId,
                    cleanSenderId,
                    cleanUsername,
                    cleanContent,
                    Instant.now()
            );
            ChatMessageDto dto = toDto(outbound);
            client.send(MessageType.CHAT_MSG, ControlPayloads.toJsonBytes(dto));
            return outbound;
        }
    }

    /**
     * Host-side frame handler for incoming {@code CHAT_MSG} (`0x03`) frames on TCP 5000.
     * Verifies membership, saves to H2, broadcasts to all room sessions, and notifies local UI.
     */
    public void handleIncomingMessageOnHost(PeerSession session, Frame frame) {
        ChatMessageDto dto = ControlPayloads.fromJsonBytes(frame.payload(), ChatMessageDto.class);
        String roomId = validateRequired(dto.roomId(), "roomId");
        String senderId = validateRequired(dto.senderId(), "senderId");
        String content = validateMessageContent(dto.content());

        if (!roomMemberRepository.existsByRoomIdAndUserId(roomId, senderId)) {
            log.warn("Rejected CHAT_MSG from non-member {} in room {}", senderId, roomId);
            return;
        }

        if (session != null) {
            session.setUserId(senderId);
            session.setRoomId(roomId);
        }

        String senderUsername = dto.senderUsername() != null && !dto.senderUsername().isBlank()
                ? dto.senderUsername().trim()
                : roomMemberRepository.findByRoomIdAndUserId(roomId, senderId)
                        .map(RoomMember::getUsername)
                        .orElse(senderId);

        GroupMessage saved = persistAndCacheMessage(
                dto.messageId() != null ? dto.messageId() : UUID.randomUUID().toString(),
                roomId,
                senderId,
                senderUsername,
                content,
                dto.sentAt() != null ? dto.sentAt() : Instant.now()
        );

        ChatMessageDto broadcastDto = toDto(saved);
        nioControlServer.broadcastToRoom(roomId, MessageType.CHAT_MSG, ControlPayloads.toJsonBytes(broadcastDto), null);
        notifyListeners(saved);
    }

    /**
     * Client-side frame handler for incoming {@code CHAT_MSG} (`0x03`) broadcasts from the Room Host.
     */
    public void handleIncomingMessageOnClient(Frame frame) {
        ChatMessageDto dto = ControlPayloads.fromJsonBytes(frame.payload(), ChatMessageDto.class);
        if (dto.roomId() == null || dto.messageId() == null) {
            return;
        }
        if (!seenMessageIds.add(dto.messageId())) {
            return;
        }
        GroupMessage message = new GroupMessage(
                dto.messageId(),
                dto.roomId(),
                dto.senderId(),
                dto.senderUsername(),
                dto.content(),
                dto.sentAt() != null ? dto.sentAt() : Instant.now()
        );
        inMemoryRoomMessages
                .computeIfAbsent(dto.roomId(), k -> new CopyOnWriteArrayList<>())
                .add(message);
        notifyListeners(message);
    }

    /**
     * Hydrates client-side message history received in `JOIN_RESPONSE` (`0x02`) or `OWNERSHIP_TRANSFER` (`0x08`).
     */
    public void importRoomHistory(String roomId, List<ChatMessageDto> history) {
        if (roomId == null || history == null) {
            return;
        }
        CopyOnWriteArrayList<GroupMessage> list = inMemoryRoomMessages
                .computeIfAbsent(roomId.trim(), k -> new CopyOnWriteArrayList<>());
        for (ChatMessageDto dto : history) {
            if (dto.messageId() != null && seenMessageIds.add(dto.messageId())) {
                list.add(new GroupMessage(
                        dto.messageId(),
                        roomId.trim(),
                        dto.senderId(),
                        dto.senderUsername(),
                        dto.content(),
                        dto.sentAt() != null ? dto.sentAt() : Instant.now()
                ));
            }
        }
    }

    /**
     * Returns ordered group messages for {@code roomId} (from H2 if hosted locally, or merged with in-memory feed).
     */
    @Transactional(readOnly = true)
    public List<GroupMessage> getMessagesForRoom(String roomId) {
        if (roomId == null || roomId.isBlank()) {
            return List.of();
        }
        String cleanId = roomId.trim();
        List<GroupMessage> dbMessages = groupMessageRepository.findByRoomIdOrderBySentAtAsc(cleanId);
        if (!dbMessages.isEmpty()) {
            return dbMessages;
        }
        List<GroupMessage> cached = inMemoryRoomMessages.get(cleanId);
        return cached != null ? List.copyOf(cached) : List.of();
    }

    public void clearRoomMessages(String roomId) {
        if (roomId != null) {
            inMemoryRoomMessages.remove(roomId.trim());
        }
    }

    @Transactional
    protected GroupMessage persistAndCacheMessage(
            String id,
            String roomId,
            String senderId,
            String senderUsername,
            String content,
            Instant sentAt
    ) {
        GroupMessage message = new GroupMessage(id, roomId, senderId, senderUsername, content, sentAt);
        GroupMessage saved = groupMessageRepository.save(message);
        seenMessageIds.add(saved.getId());
        inMemoryRoomMessages
                .computeIfAbsent(roomId, k -> new CopyOnWriteArrayList<>())
                .add(saved);
        return saved;
    }

    private boolean isHostedByLocalUser(String roomId, String senderId) {
        if (hostChecker != null) {
            return hostChecker.test(roomId, senderId);
        }
        return roomRepository.findById(roomId)
                .map(r -> senderId.equals(r.getHostUserId()))
                .orElse(false);
    }

    private void notifyListeners(GroupMessage message) {
        for (ChatListener listener : listeners) {
            try {
                listener.onGroupMessageReceived(message);
            } catch (Exception ex) {
                log.debug("ChatListener error: {}", ex.getMessage());
            }
        }
    }

    public static ChatMessageDto toDto(GroupMessage msg) {
        return new ChatMessageDto(
                msg.getId(),
                msg.getRoomId(),
                msg.getSenderId(),
                msg.getSenderUsername(),
                msg.getContent(),
                msg.getSentAt()
        );
    }

    public static String validateMessageContent(String content) {
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("Message content must not be empty");
        }
        String trimmed = content.trim();
        if (trimmed.length() > MAX_MESSAGE_LENGTH) {
            throw new IllegalArgumentException("Message exceeds maximum length of " + MAX_MESSAGE_LENGTH + " characters");
        }
        return trimmed;
    }

    private static String validateRequired(String val, String field) {
        if (val == null || val.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return val.trim();
    }
}
