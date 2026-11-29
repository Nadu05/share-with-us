package com.sharewithus.transfer;

import com.sharewithus.common.DownloadFileDescriptor;
import com.sharewithus.common.DownloadFileResolver;
import com.sharewithus.common.MessageType;
import com.sharewithus.config.AppProperties;
import jakarta.annotation.PreDestroy;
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
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;

/**
 * Core Member 3 service for chunked group file transfers (up to 25 MB) over TCP 5000.
 *
 * Responsibilities:
 * - Handling FILE_META (0x04) and FILE_CHUNK (0x05) frames.
 * - Offloading all file I/O, hashing, and JPA persistence from the NIO Selector thread.
 * - Preserving chunk order per transfer even when chunks arrive out of order or via worker threads.
 * - Enforcing the 25 MB limit (26,214,400 bytes) both pre-send and on receipt.
 * - Staging incomplete data in temporary files and deleting them on failure or interruption.
 * - Enforcing SHA-256 integrity verification before publishing verified file availability.
 * - Saving FileRecord entities to H2 with recipient_id = null.
 * - Providing file descriptors to Member 5 for HTTP 8080 downloads and Saved Area snapshots.
 */
@Service
public class GroupFileService implements DownloadFileResolver {

    private static final Logger log = LoggerFactory.getLogger(GroupFileService.class);

    public interface TransferListener {
        default void onTransferStarted(FileMetadata metadata) {}
        default void onChunkProcessed(String transferId, int chunkIndex, long bytesReceived, long totalBytes) {}
        default void onTransferCompleted(FileRecord record) {}
        default void onTransferFailed(String transferId, String reason, Throwable cause) {}
    }

    private final FileRecordRepository fileRecordRepository;
    private final FileStorageService storageService;
    private final Map<String, IncomingTransferSession> activeTransfers = new ConcurrentHashMap<>();
    private final Map<String, java.util.Queue<FileChunk>> earlyChunks = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<TransferListener> listeners = new CopyOnWriteArrayList<>();
    private final ExecutorService ioWorkerPool;
    private final AtomicBoolean running = new AtomicBoolean(true);

    private volatile BiPredicate<String, String> roomAuthorizationValidator; // (userId, roomId) -> allowed
    private volatile GroupFileTransport transport;

    // Public constructor for testing stubs
    public GroupFileService() {
        this.fileRecordRepository = null;
        this.storageService = null;
        this.ioWorkerPool = null;
    }

    @Autowired
    public GroupFileService(
            FileRecordRepository fileRecordRepository,
            FileStorageService storageService,
            AppProperties appProperties
    ) {
        this.fileRecordRepository = Objects.requireNonNull(fileRecordRepository, "fileRecordRepository must not be null");
        this.storageService = Objects.requireNonNull(storageService, "storageService must not be null");

        int poolSize = Math.max(4, Runtime.getRuntime().availableProcessors());
        this.ioWorkerPool = Executors.newFixedThreadPool(poolSize, r -> {
            Thread t = new Thread(r, "group-file-io-worker");
            t.setDaemon(true);
            return t;
        });
    }

    public GroupFileService(
            FileRecordRepository fileRecordRepository,
            FileStorageService storageService,
            ExecutorService customExecutor
    ) {
        this.fileRecordRepository = Objects.requireNonNull(fileRecordRepository, "fileRecordRepository must not be null");
        this.storageService = Objects.requireNonNull(storageService, "storageService must not be null");
        this.ioWorkerPool = customExecutor != null ? customExecutor : Executors.newCachedThreadPool();
    }

    public void setTransport(GroupFileTransport transport) {
        this.transport = transport;
    }

    public GroupFileTransport getTransport() {
        return transport;
    }

    public void setRoomAuthorizationValidator(BiPredicate<String, String> validator) {
        this.roomAuthorizationValidator = validator;
    }

    public void addListener(TransferListener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void removeListener(TransferListener listener) {
        listeners.remove(listener);
    }

    public boolean hasActiveTransfer(String transferId) {
        return activeTransfers.containsKey(transferId);
    }

    public int getActiveTransferCount() {
        return activeTransfers.size();
    }

    // =========================================================================
    // INCOMING HANDLERS (Invoked by FrameHandler or Transport on TCP 5000)
    // =========================================================================

    /**
     * Entry point for decoded MessageType.FILE_META (0x04) frames.
     * Always dispatched to the worker pool so the Selector thread never blocks.
     */
    public void handleFileMeta(String sessionId, byte[] payload) {
        if (!running.get()) {
            log.warn("Ignoring FILE_META: GroupFileService is stopped");
            return;
        }
        ioWorkerPool.submit(() -> {
            try {
                FileMetadata metadata = FileMetadata.fromBytes(payload);
                processIncomingMeta(sessionId, metadata);
            } catch (Exception e) {
                log.error("Failed to process FILE_META frame: {}", e.getMessage(), e);
            }
        });
    }

    /**
     * Entry point for decoded MessageType.FILE_CHUNK (0x05) frames.
     * Always dispatched to the worker pool so the Selector thread never blocks.
     */
    public void handleFileChunk(String sessionId, byte[] payload) {
        if (!running.get()) {
            log.warn("Ignoring FILE_CHUNK: GroupFileService is stopped");
            return;
        }
        ioWorkerPool.submit(() -> {
            try {
                FileChunk chunk = FileChunk.decode(payload);
                processIncomingChunk(sessionId, chunk);
            } catch (Exception e) {
                log.error("Failed to process FILE_CHUNK frame: {}", e.getMessage(), e);
            }
        });
    }

    // =========================================================================
    // TRANSFER LIFECYCLE & VERIFICATION LOGIC
    // =========================================================================

    public CompletableFuture<FileRecord> processIncomingMeta(String sessionId, FileMetadata metadata) {
        CompletableFuture<FileRecord> future = new CompletableFuture<>();
        try {
            // 1. Enforce room authorization if provider is configured
            if (roomAuthorizationValidator != null && metadata.senderId() != null && metadata.roomId() != null) {
                if (!roomAuthorizationValidator.test(metadata.senderId(), metadata.roomId())) {
                    throw new SecurityException(String.format(
                            "User %s is not authorized to upload files to room %s",
                            metadata.senderId(), metadata.roomId()));
                }
            }

            // 2. Enforce 25 MB byte limit before accepting any chunks
            storageService.validateFileSize(metadata.sizeBytes());

            // 3. Stage temporary file on disk
            Path tempFile = storageService.createTempFile(metadata.transferId());
            FileChannel writeChannel = storageService.openWriteChannel(tempFile);
            MessageDigest digest = FileStorageService.createSha256Digest();

            IncomingTransferSession session = new IncomingTransferSession(
                    metadata, sessionId, tempFile, writeChannel, digest, future);

            IncomingTransferSession existing = activeTransfers.putIfAbsent(metadata.transferId(), session);
            if (existing != null) {
                storageService.deleteQuietly(tempFile);
                throw new IllegalStateException("Transfer already active: " + metadata.transferId());
            }

            log.info("Started incoming group file transfer: '{}' ({} bytes, transferId={})",
                    metadata.fileName(), metadata.sizeBytes(), metadata.transferId());
            notifyStarted(metadata);

            // Drain any chunks that arrived while metadata was being prepared
            drainEarlyChunks(session);

            // Handle special zero-byte file immediately if encountered
            if (metadata.sizeBytes() == 0) {
                finalizeSession(session);
            }
        } catch (Exception e) {
            log.error("Rejected FILE_META for transfer {}: {}", metadata.transferId(), e.getMessage());
            notifyFailed(metadata.transferId(), e.getMessage(), e);
            future.completeExceptionally(e);
        }
        return future;
    }

    public void processIncomingChunk(String sessionId, FileChunk chunk) {
        IncomingTransferSession session = activeTransfers.get(chunk.transferId());
        if (session == null) {
            java.util.Queue<FileChunk> queue = earlyChunks.computeIfAbsent(
                    chunk.transferId(), k -> new java.util.concurrent.ConcurrentLinkedQueue<>());
            if (queue.size() < GroupFileConstants.MAX_PENDING_CHUNKS_PER_TRANSFER) {
                queue.add(chunk);
            }
            session = activeTransfers.get(chunk.transferId());
            if (session != null) {
                drainEarlyChunks(session);
            } else {
                log.debug("Buffered early chunk {} for pending transfer {}", chunk.chunkIndex(), chunk.transferId());
            }
            return;
        }

        try {
            boolean isComplete;
            synchronized (session) {
                if (session.isAborted()) {
                    return;
                }
                session.acceptChunk(chunk.chunkIndex(), chunk.data(), storageService);
                isComplete = session.isFullyReceived();
            }

            notifyChunk(session.metadata.transferId(), chunk.chunkIndex(),
                    session.getBytesReceived(), session.metadata.sizeBytes());

            if (isComplete) {
                finalizeSession(session);
            }
        } catch (Exception e) {
            log.error("Error processing chunk {} for transfer {}: {}",
                    chunk.chunkIndex(), chunk.transferId(), e.getMessage(), e);
            abortSession(session, e.getMessage(), e);
        }
    }

    private void drainEarlyChunks(IncomingTransferSession session) {
        java.util.Queue<FileChunk> queue = earlyChunks.remove(session.metadata.transferId());
        if (queue != null) {
            FileChunk c;
            while ((c = queue.poll()) != null) {
                processIncomingChunk(session.sessionId, c);
            }
        }
    }

    private void finalizeSession(IncomingTransferSession session) {
        // Remove from active transfers first so no further chunks are accepted
        activeTransfers.remove(session.metadata.transferId());
        earlyChunks.remove(session.metadata.transferId());

        synchronized (session) {
            if (session.isAborted()) {
                return;
            }

            Path committedPath = null;
            try {
                session.closeChannel();

                // 1. Check length
                if (session.getBytesReceived() != session.metadata.sizeBytes()) {
                    throw new FileTransferException(String.format(
                            "File size mismatch: expected %d bytes but received %d bytes",
                            session.metadata.sizeBytes(), session.getBytesReceived()));
                }

                // 2. Check SHA-256 integrity
                String computedHash = HexFormat.of().formatHex(session.digest.digest());
                if (!computedHash.equalsIgnoreCase(session.metadata.sha256Hash())) {
                    throw new FileIntegrityException(
                            "SHA-256 verification failed for file: " + session.metadata.fileName(),
                            session.metadata.sha256Hash(),
                            computedHash
                    );
                }

                // 3. Promote temporary file to permanent storage under UUID filename
                committedPath = storageService.commitTempFile(session.tempFile, session.metadata.fileName());

                // 4. Persist FileRecord in H2 database (recipient_id = null for group files)
                FileRecord record = new FileRecord(
                        session.metadata.transferId(),
                        session.metadata.roomId(),
                        session.metadata.senderId(),
                        null, // recipient_id is null for group files
                        session.metadata.fileName(),
                        committedPath.toString(),
                        session.getBytesReceived(),
                        computedHash,
                        session.metadata.contentType(),
                        Instant.now()
                );

                FileRecord savedRecord = saveFileRecord(record);

                log.info("Successfully verified and persisted group file: id={}, name='{}', hash={}",
                        savedRecord.getId(), savedRecord.getOriginalName(), savedRecord.getSha256Hash());

                // 5. Broadcast availability to room if transport is configured
                broadcastVerifiedFile(savedRecord, session.sessionId);

                // 6. Complete future and notify listeners
                session.completionFuture.complete(savedRecord);
                notifyCompleted(savedRecord);

            } catch (Exception e) {
                log.error("Transfer finalization failed for {}: {}", session.metadata.transferId(), e.getMessage());
                // Clean up staged or committed file to keep disk and DB strictly consistent
                storageService.deleteQuietly(session.tempFile);
                if (committedPath != null) {
                    storageService.deleteQuietly(committedPath);
                }
                session.completionFuture.completeExceptionally(e);
                notifyFailed(session.metadata.transferId(), e.getMessage(), e);
            }
        }
    }

    private void abortSession(IncomingTransferSession session, String reason, Throwable cause) {
        activeTransfers.remove(session.metadata.transferId());
        earlyChunks.remove(session.metadata.transferId());
        synchronized (session) {
            session.markAborted();
            session.closeChannel();
            storageService.deleteQuietly(session.tempFile);
            session.completionFuture.completeExceptionally(
                    cause != null ? cause : new FileTransferException(reason));
        }
        notifyFailed(session.metadata.transferId(), reason, cause);
    }

    public void cancelTransfer(String transferId, String reason) {
        IncomingTransferSession session = activeTransfers.remove(transferId);
        if (session != null) {
            abortSession(session, reason != null ? reason : "Transfer cancelled by user", null);
        }
    }

    @Transactional
    protected FileRecord saveFileRecord(FileRecord record) {
        return fileRecordRepository.save(record);
    }

    private void broadcastVerifiedFile(FileRecord record, String excludeSessionId) {
        if (transport != null && record.getRoomId() != null) {
            try {
                FileMetadata notification = FileMetadata.create(
                        record.getId(),
                        record.getRoomId(),
                        record.getSenderId(),
                        record.getOriginalName(),
                        record.getSizeBytes(),
                        record.getSha256Hash(),
                        record.getContentType()
                );
                transport.broadcastToRoom(
                        record.getRoomId(),
                        MessageType.FILE_META,
                        notification.toBytes(),
                        excludeSessionId
                );
            } catch (Exception e) {
                log.warn("Failed to broadcast verified file announcement to room {}: {}",
                        record.getRoomId(), e.getMessage());
            }
        }
    }

    // =========================================================================
    // SENDER-TO-HOST FLOW (Streaming chunks from disk over transport)
    // =========================================================================

    /**
     * Initiates streaming an outbound file from disk to the Room Host.
     * Reads in 64 KB chunks using FileChannel without loading the whole file into memory.
     *
     * @param file local file path
     * @param roomId target room ID
     * @param senderId local user ID
     * @param customTransport optional specific transport; defaults to service transport
     * @return CompletableFuture resolving when all chunks have been streamed
     */
    public CompletableFuture<FileMetadata> sendGroupFile(
            Path file,
            String roomId,
            String senderId,
            GroupFileTransport customTransport
    ) {
        CompletableFuture<FileMetadata> future = new CompletableFuture<>();
        GroupFileTransport targetTransport = customTransport != null ? customTransport : this.transport;
        if (targetTransport == null) {
            future.completeExceptionally(new IllegalStateException("No transport available to send group file"));
            return future;
        }

        ioWorkerPool.submit(() -> {
            try {
                if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
                    throw new IllegalArgumentException("File does not exist or is not readable: " + file);
                }

                long sizeBytes = Files.size(file);
                storageService.validateFileSize(sizeBytes);

                String sha256 = storageService.computeSha256(file);
                String fileName = file.getFileName().toString();
                String transferId = UUID.randomUUID().toString();
                String contentType = Files.probeContentType(file);

                FileMetadata metadata = FileMetadata.create(
                        transferId, roomId, senderId, fileName, sizeBytes, sha256, contentType);

                // 1. Send FILE_META frame
                targetTransport.sendToHost(MessageType.FILE_META, metadata.toBytes());

                // 2. Stream 64 KB chunks via FileChannel
                ByteBuffer buffer = ByteBuffer.allocateDirect(GroupFileConstants.CHUNK_SIZE_BYTES);
                int chunkIndex = 0;

                try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
                    while (channel.read(buffer) > 0) {
                        buffer.flip();
                        byte[] chunkBytes = new byte[buffer.remaining()];
                        buffer.get(chunkBytes);
                        buffer.clear();

                        FileChunk chunk = new FileChunk(transferId, chunkIndex, chunkBytes);
                        targetTransport.sendToHost(MessageType.FILE_CHUNK, chunk.encode());
                        chunkIndex++;
                    }
                }

                log.info("Finished streaming {} chunks for '{}' ({} bytes, transferId={})",
                        chunkIndex, fileName, sizeBytes, transferId);
                future.complete(metadata);
            } catch (Exception e) {
                log.error("Failed to stream group file: {}", e.getMessage(), e);
                future.completeExceptionally(e);
            }
        });

        return future;
    }

    // =========================================================================
    // MEMBER 5 INTERFACE (DownloadFileResolver SPI)
    // =========================================================================

    @Override
    @Transactional(readOnly = true)
    public Optional<DownloadFileDescriptor> resolveFile(String fileId) {
        if (fileId == null || fileId.isBlank()) {
            return Optional.empty();
        }
        return fileRecordRepository.findById(fileId.trim())
                .map(r -> new DownloadFileDescriptor(
                        r.getId(),
                        r.getOriginalName(),
                        r.getStoredPath(),
                        r.getSizeBytes(),
                        r.getContentType(),
                        r.getSha256Hash()
                ));
    }

    // =========================================================================
    // LISTENER NOTIFICATIONS
    // =========================================================================

    private void notifyStarted(FileMetadata meta) {
        for (TransferListener l : listeners) {
            try {
                l.onTransferStarted(meta);
            } catch (Exception ignored) {}
        }
    }

    private void notifyChunk(String id, int idx, long received, long total) {
        for (TransferListener l : listeners) {
            try {
                l.onChunkProcessed(id, idx, received, total);
            } catch (Exception ignored) {}
        }
    }

    private void notifyCompleted(FileRecord record) {
        for (TransferListener l : listeners) {
            try {
                l.onTransferCompleted(record);
            } catch (Exception ignored) {}
        }
    }

    private void notifyFailed(String id, String reason, Throwable cause) {
        for (TransferListener l : listeners) {
            try {
                l.onTransferFailed(id, reason, cause);
            } catch (Exception ignored) {}
        }
    }

    @PreDestroy
    public void shutdown() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        for (String id : activeTransfers.keySet()) {
            cancelTransfer(id, "Service shutting down");
        }
        activeTransfers.clear();
        ioWorkerPool.shutdown();
    }

    // =========================================================================
    // INTERNAL TRANSFER SESSION (Preserves order & bounds buffer)
    // =========================================================================

    private static class IncomingTransferSession {
        private final FileMetadata metadata;
        private final String sessionId;
        private final Path tempFile;
        private final FileChannel channel;
        private final MessageDigest digest;
        private final CompletableFuture<FileRecord> completionFuture;

        private final TreeMap<Integer, byte[]> pendingOutOfOrderChunks = new TreeMap<>();
        private int expectedNextChunkIndex = 0;
        private long bytesReceived = 0;
        private boolean aborted = false;

        public IncomingTransferSession(
                FileMetadata metadata,
                String sessionId,
                Path tempFile,
                FileChannel channel,
                MessageDigest digest,
                CompletableFuture<FileRecord> completionFuture
        ) {
            this.metadata = metadata;
            this.sessionId = sessionId;
            this.tempFile = tempFile;
            this.channel = channel;
            this.digest = digest;
            this.completionFuture = completionFuture;
        }

        public synchronized void acceptChunk(int chunkIndex, byte[] data, FileStorageService storageService) throws IOException {
            if (aborted) {
                return;
            }

            if (chunkIndex < expectedNextChunkIndex) {
                log.debug("Ignoring duplicate or obsolete chunk {} for transfer {}", chunkIndex, metadata.transferId());
                return;
            }

            // Enforce bounded memory buffer for out-of-order chunks
            if (pendingOutOfOrderChunks.size() >= GroupFileConstants.MAX_PENDING_CHUNKS_PER_TRANSFER) {
                throw new IllegalStateException(String.format(
                        "Pending chunk limit (%d) exceeded for transfer %s. Chunk re-sequencer stalled at index %d.",
                        GroupFileConstants.MAX_PENDING_CHUNKS_PER_TRANSFER, metadata.transferId(), expectedNextChunkIndex));
            }

            pendingOutOfOrderChunks.put(chunkIndex, data);

            // Sequentially drain all contiguous chunks waiting in the buffer
            while (pendingOutOfOrderChunks.containsKey(expectedNextChunkIndex)) {
                byte[] consecutiveData = pendingOutOfOrderChunks.remove(expectedNextChunkIndex);

                // Prevent received data from overflowing expected size
                if (bytesReceived + consecutiveData.length > metadata.sizeBytes()) {
                    throw new FileTransferException(String.format(
                            "Chunk index %d exceeded total expected size %d (current bytes: %d, chunk bytes: %d)",
                            expectedNextChunkIndex, metadata.sizeBytes(), bytesReceived, consecutiveData.length));
                }

                // Write chunk to FileChannel
                storageService.writeChunk(channel, consecutiveData);

                // Update SHA-256 digest in strictly sequential byte order
                digest.update(consecutiveData);

                bytesReceived += consecutiveData.length;
                expectedNextChunkIndex++;
            }
        }

        public synchronized boolean isFullyReceived() {
            return bytesReceived == metadata.sizeBytes()
                    && pendingOutOfOrderChunks.isEmpty()
                    && (metadata.sizeBytes() == 0 || expectedNextChunkIndex == metadata.totalChunks());
        }

        public synchronized long getBytesReceived() {
            return bytesReceived;
        }

        public synchronized boolean isAborted() {
            return aborted;
        }

        public synchronized void markAborted() {
            this.aborted = true;
        }

        public synchronized void closeChannel() {
            try {
                if (channel != null && channel.isOpen()) {
                    channel.force(true);
                    channel.close();
                }
            } catch (IOException ignored) {}
        }
    }
}
