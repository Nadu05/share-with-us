package com.sharewithus.transfer;

import com.sharewithus.config.AppProperties;
import com.sharewithus.discovery.DiscoveryService;
import com.sharewithus.discovery.model.HostedRoomInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Scheduled host job that purges group file records and physical disk files
 * older than the configured retention period (default: 7 days).
 *
 * Scoping rules:
 * - Scoped strictly to rooms currently hosted on this device.
 * - Deletes only group files where recipient_id IS NULL.
 * - Private messages/files (recipient_id != null) and local Saved Area snapshots are NEVER deleted.
 * - Active transfers in progress are preserved.
 * - Rooms undergoing active ownership migration are skipped to prevent deleting in-transit state.
 */
@Service
public class RetentionCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(RetentionCleanupJob.class);

    public record RetentionCleanupResult(
            int hostedRoomsEvaluated,
            int filesDeleted,
            int filesSkippedActive,
            int messagesDeleted,
            Instant cutoffTimestamp,
            long durationMs
    ) {}

    private final FileRecordRepository fileRecordRepository;
    private final FileStorageService fileStorageService;
    private final AppProperties appProperties;
    private final DiscoveryService discoveryService;
    private final GroupFileService groupFileService;
    private final Clock clock;

    @Autowired(required = false)
    private com.sharewithus.control.GroupMessageRepository groupMessageRepository;

    private volatile Supplier<Collection<String>> hostedRoomsProvider;
    private volatile Predicate<String> migrationActiveChecker; // roomId -> true if migrating

    @Autowired
    public RetentionCleanupJob(
            FileRecordRepository fileRecordRepository,
            FileStorageService fileStorageService,
            AppProperties appProperties,
            DiscoveryService discoveryService,
            GroupFileService groupFileService
    ) {
        this(fileRecordRepository, fileStorageService, appProperties, discoveryService, groupFileService, Clock.systemUTC());
    }

    public RetentionCleanupJob(
            FileRecordRepository fileRecordRepository,
            FileStorageService fileStorageService,
            AppProperties appProperties,
            DiscoveryService discoveryService,
            GroupFileService groupFileService,
            Clock clock
    ) {
        this.fileRecordRepository = Objects.requireNonNull(fileRecordRepository, "fileRecordRepository must not be null");
        this.fileStorageService = Objects.requireNonNull(fileStorageService, "fileStorageService must not be null");
        this.appProperties = Objects.requireNonNull(appProperties, "appProperties must not be null");
        this.discoveryService = discoveryService;
        this.groupFileService = groupFileService;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public void setGroupMessageRepository(com.sharewithus.control.GroupMessageRepository groupMessageRepository) {
        this.groupMessageRepository = groupMessageRepository;
    }

    public void setHostedRoomsProvider(Supplier<Collection<String>> provider) {
        this.hostedRoomsProvider = provider;
    }

    public void setMigrationActiveChecker(Predicate<String> checker) {
        this.migrationActiveChecker = checker;
    }

    /**
     * Daily scheduled entry point. By default runs once daily at 03:00 AM.
     */
    @Scheduled(cron = "${app.retention.cron:0 0 3 * * ?}")
    public RetentionCleanupResult runDailyCleanup() {
        return performCleanup(null, null);
    }

    /**
     * Executes retention cleanup for specified rooms and cutoff timestamp.
     * If parameters are null, uses current hosted rooms and configured retention days.
     */
    @Transactional
    public RetentionCleanupResult performCleanup(Collection<String> targetRoomIds, Instant explicitCutoff) {
        long startTime = System.currentTimeMillis();

        int retentionDays = appProperties.getRetention() != null ? appProperties.getRetention().getDays() : 7;
        Instant cutoff = explicitCutoff != null
                ? explicitCutoff
                : Instant.now(clock).minus(retentionDays, ChronoUnit.DAYS);

        Collection<String> roomIds = targetRoomIds != null ? targetRoomIds : resolveHostedRoomIds();

        if (roomIds.isEmpty()) {
            log.debug("Retention cleanup: no hosted rooms on this device, skipping.");
            return new RetentionCleanupResult(0, 0, 0, 0, cutoff, System.currentTimeMillis() - startTime);
        }

        int filesDeleted = 0;
        int filesSkipped = 0;
        int messagesDeleted = 0;
        int roomsEvaluated = 0;

        for (String roomId : roomIds) {
            if (roomId == null || roomId.isBlank()) {
                continue;
            }
            String cleanRoomId = roomId.trim();

            // Coordinate with ownership migration: skip room if migration is active
            if (migrationActiveChecker != null && migrationActiveChecker.test(cleanRoomId)) {
                log.info("Retention cleanup: skipping room {} because ownership migration is active", cleanRoomId);
                continue;
            }

            roomsEvaluated++;
            List<FileRecord> expiredFiles = fileRecordRepository
                    .findByRoomIdAndUploadedAtBeforeAndRecipientIdIsNull(cleanRoomId, cutoff);

            for (FileRecord record : expiredFiles) {
                // Preserve active transfers
                if (groupFileService != null && groupFileService.hasActiveTransfer(record.getId())) {
                    log.debug("Preserving expired file {} because transfer is active", record.getId());
                    filesSkipped++;
                    continue;
                }

                // Delete managed physical disk file
                if (record.getStoredPath() != null) {
                    try {
                        fileStorageService.deleteQuietly(Path.of(record.getStoredPath()));
                    } catch (Exception ex) {
                        log.warn("Failed to delete physical file {}: {}", record.getStoredPath(), ex.getMessage());
                    }
                }

                // Delete DB row
                fileRecordRepository.delete(record);
                filesDeleted++;
                log.debug("Deleted expired group file record: id={}, room={}, name='{}'",
                        record.getId(), cleanRoomId, record.getOriginalName());
            }

            if (groupMessageRepository != null) {
                messagesDeleted += groupMessageRepository.deleteByRoomIdAndSentAtBefore(cleanRoomId, cutoff);
            }
        }

        long duration = System.currentTimeMillis() - startTime;
        log.info("Retention cleanup completed in {}ms: {} rooms evaluated, {} files deleted, {} files skipped, {} messages deleted (cutoff={})",
                duration, roomsEvaluated, filesDeleted, filesSkipped, messagesDeleted, cutoff);

        return new RetentionCleanupResult(roomsEvaluated, filesDeleted, filesSkipped, messagesDeleted, cutoff, duration);
    }

    private Collection<String> resolveHostedRoomIds() {
        if (hostedRoomsProvider != null) {
            Collection<String> provided = hostedRoomsProvider.get();
            return provided != null ? provided : Collections.emptyList();
        }
        if (discoveryService != null) {
            List<HostedRoomInfo> hosted = discoveryService.getHostedRooms();
            if (hosted != null) {
                return hosted.stream()
                        .map(HostedRoomInfo::roomId)
                        .filter(id -> id != null && !id.isBlank())
                        .collect(Collectors.toSet());
            }
        }
        return Collections.emptyList();
    }
}
