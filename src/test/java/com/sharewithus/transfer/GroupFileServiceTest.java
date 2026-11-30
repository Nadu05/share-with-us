package com.sharewithus.transfer;

import com.sharewithus.common.DownloadFileDescriptor;
import com.sharewithus.common.MessageType;
import com.sharewithus.config.AppProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class GroupFileServiceTest {

    @Autowired
    private FileRecordRepository fileRecordRepository;

    @TempDir
    Path tempStorageDir;

    private FileStorageService storageService;
    private GroupFileService groupFileService;

    @BeforeEach
    void setUp() {
        fileRecordRepository.deleteAll();
        storageService = new FileStorageService(
                tempStorageDir.toString(),
                GroupFileConstants.MAX_FILE_SIZE_BYTES
        );
        groupFileService = new GroupFileService(fileRecordRepository, storageService, (AppProperties) null);
    }

    @AfterEach
    void tearDown() {
        groupFileService.shutdown();
        fileRecordRepository.deleteAll();
    }

    @Test
    void shouldSuccessfullyTransferAndVerifyMultiChunkFile() throws Exception {
        // Create 150 KB data (spans 3 chunks: 64 KB + 64 KB + 22 KB)
        int totalSize = 150 * 1024;
        byte[] sourceData = new byte[totalSize];
        for (int i = 0; i < totalSize; i++) {
            sourceData[i] = (byte) (i % 251);
        }

        MessageDigest md = FileStorageService.createSha256Digest();
        md.update(sourceData);
        String expectedHash = HexFormat.of().formatHex(md.digest());

        String transferId = UUID.randomUUID().toString();
        String roomId = "room-multi-chunk";
        String senderId = "user-alice";
        String fileName = "presentation.pdf";

        FileMetadata meta = FileMetadata.create(
                transferId, roomId, senderId, fileName, totalSize, expectedHash, "application/pdf");

        CompletableFuture<FileRecord> future = groupFileService.processIncomingMeta("session-1", meta);

        // Stream chunks
        int chunkSize = GroupFileConstants.CHUNK_SIZE_BYTES;
        int chunkIndex = 0;
        for (int offset = 0; offset < totalSize; offset += chunkSize) {
            int length = Math.min(chunkSize, totalSize - offset);
            byte[] chunkBytes = Arrays.copyOfRange(sourceData, offset, offset + length);
            FileChunk chunk = new FileChunk(transferId, chunkIndex, chunkBytes);
            groupFileService.processIncomingChunk("session-1", chunk);
            chunkIndex++;
        }

        FileRecord savedRecord = future.get(5, TimeUnit.SECONDS);

        assertThat(savedRecord).isNotNull();
        assertThat(savedRecord.getId()).isEqualTo(transferId);
        assertThat(savedRecord.getOriginalName()).isEqualTo(fileName);
        assertThat(savedRecord.getSizeBytes()).isEqualTo(totalSize);
        assertThat(savedRecord.getSha256Hash()).isEqualToIgnoringCase(expectedHash);
        assertThat(savedRecord.getRecipientId()).isNull(); // Must be null for group files
        assertThat(savedRecord.getRoomId()).isEqualTo(roomId);
        assertThat(savedRecord.getSenderId()).isEqualTo(senderId);

        // Verify file on disk
        Path storedFile = Path.of(savedRecord.getStoredPath());
        assertThat(Files.exists(storedFile)).isTrue();
        assertThat(Files.readAllBytes(storedFile)).isEqualTo(sourceData);

        // Verify Member 5 DownloadFileResolver integration
        Optional<DownloadFileDescriptor> descriptorOpt = groupFileService.resolveFile(savedRecord.getId());
        assertThat(descriptorOpt).isPresent();
        DownloadFileDescriptor descriptor = descriptorOpt.get();
        assertThat(descriptor.fileId()).isEqualTo(savedRecord.getId());
        assertThat(descriptor.originalName()).isEqualTo(fileName);
        assertThat(descriptor.sizeBytes()).isEqualTo(totalSize);
        assertThat(descriptor.storedPath()).isEqualTo(savedRecord.getStoredPath());
        assertThat(descriptor.sha256Hash()).isEqualTo(expectedHash);
    }

    @Test
    void shouldAcceptExactMaxFileSize25Mb() throws Exception {
        // Exactly 25 MB = 26,214,400 bytes (400 chunks of 64 KB = 26,214,400 bytes)
        long exactLimit = GroupFileConstants.MAX_FILE_SIZE_BYTES; // 26,214,400 bytes
        int chunkSize = GroupFileConstants.CHUNK_SIZE_BYTES; // 65,536 bytes
        int totalChunks = (int) (exactLimit / chunkSize); // exactly 400 chunks

        // Deterministic repeating pattern chunk
        byte[] patternChunk = new byte[chunkSize];
        for (int i = 0; i < chunkSize; i++) {
            patternChunk[i] = (byte) (i & 0x7F);
        }

        MessageDigest md = FileStorageService.createSha256Digest();
        for (int i = 0; i < totalChunks; i++) {
            md.update(patternChunk);
        }
        String expectedHash = HexFormat.of().formatHex(md.digest());

        String transferId = UUID.randomUUID().toString();
        FileMetadata meta = FileMetadata.create(
                transferId, "room-max", "user-max", "exact_25mb.dat",
                exactLimit, expectedHash, "application/octet-stream");

        CompletableFuture<FileRecord> future = groupFileService.processIncomingMeta("session-max", meta);

        for (int i = 0; i < totalChunks; i++) {
            groupFileService.processIncomingChunk("session-max", new FileChunk(transferId, i, patternChunk));
        }

        FileRecord record = future.get(10, TimeUnit.SECONDS);
        assertThat(record).isNotNull();
        assertThat(record.getSizeBytes()).isEqualTo(exactLimit);
        assertThat(record.getSha256Hash()).isEqualToIgnoringCase(expectedHash);
        assertThat(Files.size(Path.of(record.getStoredPath()))).isEqualTo(exactLimit);
    }

    @Test
    void shouldRejectTransferExceeding25MbLimit() {
        long oneByteOverLimit = GroupFileConstants.MAX_FILE_SIZE_BYTES + 1L; // 26,214,401 bytes
        String transferId = UUID.randomUUID().toString();

        FileMetadata meta = FileMetadata.create(
                transferId, "room-1", "user-bob", "huge.iso", oneByteOverLimit, "dummyhash", "application/octet-stream");

        CompletableFuture<FileRecord> future = groupFileService.processIncomingMeta("session-2", meta);

        assertThat(future).isCompletedExceptionally();
        assertThatThrownBy(future::get)
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exceeds maximum allowed limit of 26214400 bytes (25 MB)");

        assertThat(fileRecordRepository.findById(transferId)).isEmpty();
        assertThat(groupFileService.getActiveTransferCount()).isZero();
    }

    @Test
    void shouldRejectSha256MismatchAndCleanUpDiskAndDb() {
        int totalSize = 30 * 1024;
        byte[] sourceData = new byte[totalSize];
        Arrays.fill(sourceData, (byte) 0xAA);

        String wrongHash = "0000000000000000000000000000000000000000000000000000000000000000";
        String transferId = UUID.randomUUID().toString();

        FileMetadata meta = FileMetadata.create(
                transferId, "room-corrupt", "user-attacker", "corrupt.bin", totalSize, wrongHash, "application/octet-stream");

        CompletableFuture<FileRecord> future = groupFileService.processIncomingMeta("session-3", meta);

        FileChunk chunk = new FileChunk(transferId, 0, sourceData);
        groupFileService.processIncomingChunk("session-3", chunk);

        assertThat(future).isCompletedExceptionally();
        assertThatThrownBy(future::get)
                .hasCauseInstanceOf(FileIntegrityException.class)
                .hasMessageContaining("SHA-256 verification failed");

        // Verify DB consistency: record must NOT exist
        assertThat(fileRecordRepository.findById(transferId)).isEmpty();

        // Verify Disk consistency: no staged or leaked file remains
        assertThat(groupFileService.getActiveTransferCount()).isZero();
        try (var stream = Files.list(tempStorageDir)) {
            assertThat(stream.count()).isZero();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void shouldCleanUpTemporaryFileOnInterruptedTransfer() throws IOException {
        int totalSize = 128 * 1024;
        String transferId = UUID.randomUUID().toString();

        FileMetadata meta = FileMetadata.create(
                transferId, "room-abort", "user-charlie", "interrupted.dat", totalSize, "somehash", "application/octet-stream");

        CompletableFuture<FileRecord> future = groupFileService.processIncomingMeta("session-4", meta);
        assertThat(groupFileService.hasActiveTransfer(transferId)).isTrue();

        // Send only first chunk (64 KB of 128 KB)
        byte[] chunk1 = new byte[64 * 1024];
        groupFileService.processIncomingChunk("session-4", new FileChunk(transferId, 0, chunk1));

        // Staged partial file should exist during transfer
        try (var stream = Files.list(tempStorageDir)) {
            assertThat(stream.count()).isEqualTo(1);
        }

        // Interrupt / cancel transfer
        groupFileService.cancelTransfer(transferId, "Client disconnected");

        assertThat(groupFileService.hasActiveTransfer(transferId)).isFalse();
        assertThat(future).isCompletedExceptionally();

        // Temporary partial file must be cleaned up
        try (var stream = Files.list(tempStorageDir)) {
            assertThat(stream.count()).isZero();
        }

        // DB remains clean
        assertThat(fileRecordRepository.findById(transferId)).isEmpty();
    }

    @Test
    void shouldResequenceOutOfOrderChunks() throws Exception {
        byte[] chunk0 = "Chunk zero content.".getBytes();
        byte[] chunk1 = "Chunk one content.".getBytes();
        byte[] chunk2 = "Chunk two content.".getBytes();

        byte[] total = new byte[chunk0.length + chunk1.length + chunk2.length];
        System.arraycopy(chunk0, 0, total, 0, chunk0.length);
        System.arraycopy(chunk1, 0, total, chunk0.length, chunk1.length);
        System.arraycopy(chunk2, 0, total, chunk0.length + chunk1.length, chunk2.length);

        MessageDigest md = FileStorageService.createSha256Digest();
        md.update(total);
        String expectedHash = HexFormat.of().formatHex(md.digest());

        String transferId = UUID.randomUUID().toString();
        FileMetadata meta = new FileMetadata(
                transferId, "room-reorder", "user-dave", "reordered.txt",
                total.length, expectedHash, "text/plain", 64 * 1024, 3);

        CompletableFuture<FileRecord> future = groupFileService.processIncomingMeta("session-5", meta);

        // Deliver out-of-order: chunk 2, then chunk 1, then chunk 0
        groupFileService.processIncomingChunk("session-5", new FileChunk(transferId, 2, chunk2));
        groupFileService.processIncomingChunk("session-5", new FileChunk(transferId, 1, chunk1));
        groupFileService.processIncomingChunk("session-5", new FileChunk(transferId, 0, chunk0));

        FileRecord record = future.get(5, TimeUnit.SECONDS);
        assertThat(record).isNotNull();
        assertThat(Files.readAllBytes(Path.of(record.getStoredPath()))).isEqualTo(total);
    }

    @Test
    void shouldHandleConcurrentTransfersWithoutMixingData() throws Exception {
        byte[] dataA = "Data stream for transfer A -- concurrent test 123".getBytes();
        byte[] dataB = "Different data stream for transfer B -- completely separate".getBytes();

        String hashA = HexFormat.of().formatHex(FileStorageService.createSha256Digest().digest(dataA));
        String hashB = HexFormat.of().formatHex(FileStorageService.createSha256Digest().digest(dataB));

        String idA = UUID.randomUUID().toString();
        String idB = UUID.randomUUID().toString();

        FileMetadata metaA = FileMetadata.create(idA, "room-c", "user-a", "fileA.txt", dataA.length, hashA, "text/plain");
        FileMetadata metaB = FileMetadata.create(idB, "room-c", "user-b", "fileB.txt", dataB.length, hashB, "text/plain");

        CompletableFuture<FileRecord> futureA = groupFileService.processIncomingMeta("session-A", metaA);
        CompletableFuture<FileRecord> futureB = groupFileService.processIncomingMeta("session-B", metaB);

        // Interleave chunk delivery
        groupFileService.processIncomingChunk("session-A", new FileChunk(idA, 0, dataA));
        groupFileService.processIncomingChunk("session-B", new FileChunk(idB, 0, dataB));

        FileRecord recA = futureA.get(5, TimeUnit.SECONDS);
        FileRecord recB = futureB.get(5, TimeUnit.SECONDS);

        assertThat(recA.getId()).isEqualTo(idA);
        assertThat(recB.getId()).isEqualTo(idB);
        assertThat(Files.readAllBytes(Path.of(recA.getStoredPath()))).isEqualTo(dataA);
        assertThat(Files.readAllBytes(Path.of(recB.getStoredPath()))).isEqualTo(dataB);
    }

    @Test
    void shouldEnforceRoomAuthorization() {
        groupFileService.setRoomAuthorizationValidator((userId, roomId) -> "authorized-user".equals(userId));

        String transferId = UUID.randomUUID().toString();
        FileMetadata meta = FileMetadata.create(
                transferId, "room-secure", "unauthorized-user", "secret.pdf", 1000L, "hash", "application/pdf");

        CompletableFuture<FileRecord> future = groupFileService.processIncomingMeta("session-auth", meta);
        assertThat(future).isCompletedExceptionally();
        assertThatThrownBy(future::get)
                .hasCauseInstanceOf(SecurityException.class)
                .hasMessageContaining("not authorized to upload");
    }

    @Test
    void shouldStreamOutboundFileViaTransport() throws Exception {
        Path outboundFile = tempStorageDir.resolve("outbound.txt");
        byte[] payload = "Streaming outbound file over NIO transport test".getBytes();
        Files.write(outboundFile, payload);

        List<MessageType> sentTypes = new CopyOnWriteArrayList<>();
        List<byte[]> sentPayloads = new CopyOnWriteArrayList<>();

        GroupFileTransport mockTransport = new GroupFileTransport() {
            @Override
            public void sendToSession(String sessionId, MessageType type, byte[] payload) {}

            @Override
            public void broadcastToRoom(String roomId, MessageType type, byte[] payload, String excludeSessionId) {}

            @Override
            public void sendToHost(MessageType type, byte[] payload) {
                sentTypes.add(type);
                sentPayloads.add(payload);
            }
        };

        CompletableFuture<FileMetadata> sendFuture = groupFileService.sendGroupFile(
                outboundFile, "room-out", "user-sender", mockTransport);

        FileMetadata sentMeta = sendFuture.get(5, TimeUnit.SECONDS);

        assertThat(sentMeta).isNotNull();
        assertThat(sentMeta.fileName()).isEqualTo("outbound.txt");
        assertThat(sentMeta.sizeBytes()).isEqualTo(payload.length);
        assertThat(sentTypes).contains(MessageType.FILE_META, MessageType.FILE_CHUNK);

        FileChunk chunk = FileChunk.decode(sentPayloads.get(1));
        assertThat(chunk.data()).isEqualTo(payload);
    }
}
