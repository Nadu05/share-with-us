package com.sharewithus.transfer;

import com.sharewithus.common.MessageType;
import com.sharewithus.config.AppProperties;
import com.sharewithus.discovery.DiscoveryService;
import com.sharewithus.discovery.PresenceService;
import com.sharewithus.discovery.model.HostedRoomInfo;
import com.sharewithus.discovery.model.PeerStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiPredicate;

/**
 * Orchestrates host ownership handover and state replication over TCP 5000 (OWNERSHIP_TRANSFER 0x08).
 *
 * Protocol Flow:
 * 1. Old host exports 7-day history snapshot of group files & messages.
 * 2. Old host streams snapshot metadata and retained file attachments with SHA-256 checks to successor.
 * 3. Successor stages files, verifies SHA-256, commits FileRecords into H2, registers hosted room in DiscoveryService.
 * 4. Successor sends ACK back to old host.
 * 5. Old host unregisters hosted room and steps down ONLY upon receiving confirmed ACK.
 *    If migration fails or is interrupted, the old host remains host and does not leave.
 */
@Service
public class OwnershipService {

    private static final Logger log = LoggerFactory.getLogger(OwnershipService.class);

    public interface OwnershipMigrationListener {
        default void onMigrationStarted(String roomId, String oldHostId, String newHostId) {}
        default void onMigrationCompleted(String roomId, String newHostId) {}
        default void onMigrationFailed(String roomId, String reason, Throwable cause) {}
    }

    private final FileRecordRepository fileRecordRepository;
    private final FileStorageService fileStorageService;
    private final AppProperties appProperties;
    private final DiscoveryService discoveryService;
    private final PresenceService presenceService;
    private final Clock clock;
    private final ExecutorService workerPool;

    @Autowired(required = false)
    private com.sharewithus.control.GroupMessageRepository groupMessageRepository;

    private final Map<String, Boolean> activeMigrations = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<OwnershipMigrationListener> listeners = new CopyOnWriteArrayList<>();

    // Optional hook to validate successor membership in room
    private volatile BiPredicate<String, String> membershipValidator; // (userId, roomId) -> isMember

    // Public constructor for testing stubs
    public OwnershipService() {
        this.fileRecordRepository = null;
        this.fileStorageService = null;
        this.appProperties = null;
        this.discoveryService = null;
        this.presenceService = null;
        this.clock = Clock.systemUTC();
        this.workerPool = null;
    }

    @Autowired
    public OwnershipService(
            FileRecordRepository fileRecordRepository,
            FileStorageService fileStorageService,
            AppProperties appProperties,
            DiscoveryService discoveryService,
            PresenceService presenceService
    ) {
        this(fileRecordRepository, fileStorageService, appProperties, discoveryService, presenceService,
                Clock.systemUTC(), Executors.newCachedThreadPool());
    }

    public OwnershipService(
            FileRecordRepository fileRecordRepository,
            FileStorageService fileStorageService,
            AppProperties appProperties,
            DiscoveryService discoveryService,
            PresenceService presenceService,
            Clock clock,
            ExecutorService workerPool
    ) {
        this.fileRecordRepository = Objects.requireNonNull(fileRecordRepository, "fileRecordRepository must not be null");
        this.fileStorageService = Objects.requireNonNull(fileStorageService, "fileStorageService must not be null");
        this.appProperties = Objects.requireNonNull(appProperties, "appProperties must not be null");
        this.discoveryService = discoveryService;
        this.presenceService = presenceService;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.workerPool = workerPool != null ? workerPool : Executors.newCachedThreadPool();
    }

    public void setGroupMessageRepository(com.sharewithus.control.GroupMessageRepository groupMessageRepository) {
        this.groupMessageRepository = groupMessageRepository;
    }

    public void setMembershipValidator(BiPredicate<String, String> validator) {
        this.membershipValidator = validator;
    }

    public void addListener(OwnershipMigrationListener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void removeListener(OwnershipMigrationListener listener) {
        listeners.remove(listener);
    }

    public boolean isMigrationActive(String roomId) {
        if (roomId == null) {
            return false;
        }
        return Boolean.TRUE.equals(activeMigrations.get(roomId.trim()));
    }

    // =========================================================================
    // EXPORT & MIGRATION INITIATION (Old Host)
    // =========================================================================

    /**
     * Builds the 7-day history snapshot for a room.
     */
    @Transactional(readOnly = true)
    public OwnershipSnapshot export7DaySnapshot(String roomId, String currentHostId, String successorId) {
        Objects.requireNonNull(roomId, "roomId must not be null");
        int retentionDays = appProperties.getRetention() != null ? appProperties.getRetention().getDays() : 7;
        Instant cutoff = Instant.now(clock).minus(retentionDays, ChronoUnit.DAYS);

        List<FileRecord> retainedFiles = fileRecordRepository
                .findByUploadedAtAfterAndRoomIdAndRecipientIdIsNull(cutoff, roomId.trim());

        List<OwnershipSnapshot.FileRecordSnapshot> fileSnapshots = new ArrayList<>();
        for (FileRecord fr : retainedFiles) {
            fileSnapshots.add(new OwnershipSnapshot.FileRecordSnapshot(
                    fr.getId(),
                    fr.getOriginalName(),
                    fr.getSizeBytes(),
                    fr.getSha256Hash(),
                    fr.getContentType(),
                    fr.getUploadedAt(),
                    fr.getSenderId()
            ));
        }

        List<OwnershipSnapshot.MessageSnapshot> messageSnapshots = new ArrayList<>();
        if (groupMessageRepository != null) {
            for (com.sharewithus.control.GroupMessage gm : groupMessageRepository
                    .findByRoomIdAndSentAtAfterOrderBySentAtAsc(roomId.trim(), cutoff)) {
                messageSnapshots.add(new OwnershipSnapshot.MessageSnapshot(
                        gm.getId(),
                        gm.getSenderId(),
                        gm.getContent(),
                        gm.getSentAt()
                ));
            }
        }

        return new OwnershipSnapshot(
                roomId.trim(),
                currentHostId,
                successorId,
                Instant.now(clock),
                fileSnapshots,
                messageSnapshots
        );
    }

    /**
     * Initiates the full ownership transfer workflow from Old Host to New Host.
     * Returns a CompletableFuture that completes when the new host confirms the import via ACK.
     */
    public CompletableFuture<Void> initiateTransfer(
            String roomId,
            String currentHostId,
            String successorId,
            GroupFileTransport transport
    ) {
        CompletableFuture<Void> future = new CompletableFuture<>();

        workerPool.submit(() -> {
            try {
                // 1. Validate inputs
                if (roomId == null || roomId.isBlank()) {
                    throw new IllegalArgumentException("roomId must not be blank");
                }
                if (currentHostId == null || currentHostId.isBlank()) {
                    throw new IllegalArgumentException("currentHostId must not be blank");
                }
                if (successorId == null || successorId.isBlank()) {
                    throw new IllegalArgumentException("successorId must not be blank");
                }
                if (currentHostId.equalsIgnoreCase(successorId.trim())) {
                    throw new IllegalArgumentException("Cannot transfer ownership to oneself");
                }

                // 2. Validate current host status
                if (discoveryService != null) {
                    boolean isHostedHere = discoveryService.getHostedRooms().stream()
                            .anyMatch(r -> roomId.trim().equalsIgnoreCase(r.roomId()));
                    if (!isHostedHere) {
                        throw new IllegalStateException("Local device is not currently hosting room: " + roomId);
                    }
                }

                // 3. Validate successor membership if validator available
                if (membershipValidator != null && !membershipValidator.test(successorId.trim(), roomId.trim())) {
                    throw new IllegalArgumentException("Successor " + successorId + " is not a member of room " + roomId);
                }

                // 4. Validate successor is online if presence available
                if (presenceService != null) {
                    Optional<PeerStatus> status = presenceService.getPeerStatus(successorId.trim());
                    if (status.isPresent() && !status.get().online()) {
                        throw new IllegalStateException("Successor " + successorId + " is currently offline");
                    }
                }

                // 5. Lock migration state to coordinate with RetentionCleanupJob
                activeMigrations.put(roomId.trim(), true);
                notifyStarted(roomId, currentHostId, successorId);

                // 6. Build snapshot
                OwnershipSnapshot snapshot = export7DaySnapshot(roomId, currentHostId, successorId);
                log.info("Exported ownership snapshot for room {}: {} retained files", roomId, snapshot.files().size());

                // 7. Send OFFER frame if transport available
                if (transport != null) {
                    OwnershipMessage offer = OwnershipMessage.offer(roomId, currentHostId, successorId, snapshot);
                    transport.sendToHost(MessageType.OWNERSHIP_TRANSFER, offer.toBytes());

                    // Stream each retained file attachment
                    for (OwnershipSnapshot.FileRecordSnapshot fileMeta : snapshot.files()) {
                        streamRetainedAttachment(roomId, fileMeta, transport);
                    }
                }

                future.complete(null);

            } catch (Exception ex) {
                log.error("Ownership migration failed for room {}: {}", roomId, ex.getMessage(), ex);
                activeMigrations.remove(roomId.trim());
                notifyFailed(roomId, ex.getMessage(), ex);
                future.completeExceptionally(ex);
            }
        });

        return future;
    }

    /**
     * Called on Old Host when confirmed ACK is received from New Host.
     * Completes handover: Old host unregisters the room and steps down cleanly.
     */
    public synchronized void completeOldHostHandover(String roomId, String newHostId) {
        try {
            if (discoveryService != null) {
                discoveryService.unregisterHostedRoom(roomId);
            }
            log.info("Old host successfully stepped down for room {}. New host is {}.", roomId, newHostId);
            notifyCompleted(roomId, newHostId);
        } finally {
            activeMigrations.remove(roomId.trim());
        }
    }

    /**
     * Called on Old Host when transfer is aborted or rejected.
     * Old host does NOT step down.
     */
    public synchronized void abortOldHostHandover(String roomId, String reason) {
        activeMigrations.remove(roomId.trim());
        log.warn("Ownership transfer aborted for room {}: {}. Old host remains active.", roomId, reason);
        notifyFailed(roomId, reason, null);
    }

    // =========================================================================
    // IMPORT & ADOPTION (New Host)
    // =========================================================================

    /**
     * Stages and imports a 7-day snapshot and retained files on the New Host.
     * Upon complete verification, imports FileRecords into H2 and registers hosted room.
     */
    @Transactional
    public OwnershipMessage processSnapshotImport(
            OwnershipSnapshot snapshot,
            Map<String, Path> stagedFilePaths,
            String roomName
    ) {
        Objects.requireNonNull(snapshot, "snapshot must not be null");
        String roomId = snapshot.roomId();

        try {
            int importedCount = 0;

            for (OwnershipSnapshot.FileRecordSnapshot fileMeta : snapshot.files()) {
                Path staged = stagedFilePaths != null ? stagedFilePaths.get(fileMeta.id()) : null;
                Path finalPath;

                if (staged != null && Files.isRegularFile(staged)) {
                    // Verify SHA-256
                    String computedHash = fileStorageService.computeSha256(staged);
                    if (!computedHash.equalsIgnoreCase(fileMeta.sha256Hash())) {
                        throw new FileIntegrityException(
                                "Retained file " + fileMeta.originalName() + " failed SHA-256 integrity check during migration",
                                fileMeta.sha256Hash(), computedHash);
                    }
                    // Commit to permanent storage under UUID name
                    finalPath = fileStorageService.commitTempFile(staged, fileMeta.originalName());
                } else {
                    // File may be already present or local
                    finalPath = fileStorageService.getStorageDir().resolve(fileMeta.id());
                }

                // Persist FileRecord preserving original ID and upload timestamp
                FileRecord record = new FileRecord(
                        fileMeta.id(),
                        roomId,
                        fileMeta.senderId(),
                        null,
                        fileMeta.originalName(),
                        finalPath.toString(),
                        fileMeta.sizeBytes(),
                        fileMeta.sha256Hash(),
                        fileMeta.contentType(),
                        fileMeta.uploadedAt()
                );
                fileRecordRepository.save(record);
                importedCount++;
            }

            if (groupMessageRepository != null && snapshot.messages() != null) {
                for (OwnershipSnapshot.MessageSnapshot msgSnap : snapshot.messages()) {
                    com.sharewithus.control.GroupMessage gm = new com.sharewithus.control.GroupMessage(
                            msgSnap.id(),
                            roomId,
                            msgSnap.senderId(),
                            msgSnap.senderId(),
                            msgSnap.content(),
                            msgSnap.sentAt()
                    );
                    groupMessageRepository.save(gm);
                }
            }

            // Register newly hosted room on New Host
            if (discoveryService != null) {
                discoveryService.registerHostedRoom(new HostedRoomInfo(
                        roomId,
                        roomName != null ? roomName : "Migrated Room",
                        1,
                        appProperties.getRooms() != null ? appProperties.getRooms().getMaxMembers() : 20
                ));
            }

            log.info("New host adopted room {}: {} files verified and imported", roomId, importedCount);
            return OwnershipMessage.ack(roomId, snapshot.newHostUserId(), importedCount);

        } catch (Exception ex) {
            log.error("Failed to import ownership snapshot for room {}: {}", roomId, ex.getMessage(), ex);
            return OwnershipMessage.reject(roomId, snapshot.newHostUserId(), ex.getMessage());
        }
    }

    private void streamRetainedAttachment(
            String roomId,
            OwnershipSnapshot.FileRecordSnapshot fileMeta,
            GroupFileTransport transport
    ) throws IOException {
        Optional<FileRecord> recordOpt = fileRecordRepository.findById(fileMeta.id());
        if (recordOpt.isEmpty() || recordOpt.get().getStoredPath() == null) {
            return;
        }
        Path path = Path.of(recordOpt.get().getStoredPath());
        if (!Files.isRegularFile(path)) {
            return;
        }

        int chunkSize = GroupFileConstants.CHUNK_SIZE_BYTES;
        int totalChunks = (int) Math.ceil((double) fileMeta.sizeBytes() / chunkSize);
        ByteBuffer buf = ByteBuffer.allocate(chunkSize);
        int chunkIdx = 0;

        try (FileChannel fc = FileChannel.open(path, StandardOpenOption.READ)) {
            while (fc.read(buf) > 0) {
                buf.flip();
                byte[] data = new byte[buf.remaining()];
                buf.get(data);
                buf.clear();

                OwnershipMessage chunkMsg = new OwnershipMessage(
                        OwnershipMessage.Action.FILE_CHUNK,
                        roomId,
                        null,
                        null,
                        null,
                        fileMeta.id(),
                        chunkIdx,
                        totalChunks,
                        data,
                        null,
                        null
                );
                transport.sendToHost(MessageType.OWNERSHIP_TRANSFER, chunkMsg.toBytes());
                chunkIdx++;
            }
        }
    }

    private void notifyStarted(String roomId, String oldHost, String newHost) {
        for (OwnershipMigrationListener l : listeners) {
            try { l.onMigrationStarted(roomId, oldHost, newHost); } catch (Exception ignored) {}
        }
    }

    private void notifyCompleted(String roomId, String newHost) {
        for (OwnershipMigrationListener l : listeners) {
            try { l.onMigrationCompleted(roomId, newHost); } catch (Exception ignored) {}
        }
    }

    private void notifyFailed(String roomId, String reason, Throwable cause) {
        for (OwnershipMigrationListener l : listeners) {
            try { l.onMigrationFailed(roomId, reason, cause); } catch (Exception ignored) {}
        }
    }
}
