package com.sharewithus.transfer;

import com.sharewithus.common.MessageType;
import com.sharewithus.config.AppProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration test exercising real TCP NIO loopback streaming of FILE_META and FILE_CHUNK frames
 * using the project's exact length-prefixed binary framing:
 * [4-byte length][2-byte MessageType][payload]
 */
@SpringBootTest
class GroupFileNioIntegrationTest {

    @Autowired
    private FileRecordRepository fileRecordRepository;

    @TempDir
    Path tempDir;

    private FileStorageService storageService;
    private GroupFileService groupFileService;

    private ServerSocketChannel serverChannel;
    private Selector selector;
    private Thread serverThread;
    private final AtomicBoolean serverRunning = new AtomicBoolean(false);
    private int boundPort;

    @BeforeEach
    void setUp() throws IOException {
        fileRecordRepository.deleteAll();
        storageService = new FileStorageService(tempDir.toString(), GroupFileConstants.MAX_FILE_SIZE_BYTES);
        groupFileService = new GroupFileService(fileRecordRepository, storageService, (AppProperties) null);

        // Start minimal NIO Selector loopback server handling TCP 5000 framing
        selector = Selector.open();
        serverChannel = ServerSocketChannel.open();
        serverChannel.configureBlocking(false);
        serverChannel.bind(new InetSocketAddress("127.0.0.1", 0));
        serverChannel.register(selector, SelectionKey.OP_ACCEPT);
        boundPort = ((InetSocketAddress) serverChannel.getLocalAddress()).getPort();

        serverRunning.set(true);
        serverThread = new Thread(this::runServerLoop, "nio-test-server");
        serverThread.setDaemon(true);
        serverThread.start();
    }

    @AfterEach
    void tearDown() throws IOException {
        serverRunning.set(false);
        if (selector != null) {
            selector.wakeup();
        }
        if (serverChannel != null) {
            serverChannel.close();
        }
        if (selector != null) {
            selector.close();
        }
        groupFileService.shutdown();
        fileRecordRepository.deleteAll();
    }

    @Test
    void shouldStreamAndVerifyFileOverRealNioLoopbackSocket() throws Exception {
        // 1. Prepare 130 KB payload (spanning 3 chunks)
        int size = 130 * 1024;
        byte[] originalBytes = new byte[size];
        for (int i = 0; i < size; i++) {
            originalBytes[i] = (byte) ((i * 31) ^ (i & 0xFF));
        }

        MessageDigest md = FileStorageService.createSha256Digest();
        md.update(originalBytes);
        String expectedSha256 = HexFormat.of().formatHex(md.digest());

        String transferId = UUID.randomUUID().toString();
        String roomId = "room-nio-loopback";
        String senderId = "user-nio-sender";
        String fileName = "dataset.bin";

        FileMetadata meta = FileMetadata.create(
                transferId, roomId, senderId, fileName, size, expectedSha256, "application/octet-stream");

        // 2. Connect client SocketChannel
        try (SocketChannel client = SocketChannel.open()) {
            client.connect(new InetSocketAddress("127.0.0.1", boundPort));
            client.configureBlocking(true);

            // 3. Send framed FILE_META (0x04)
            byte[] metaPayload = meta.toBytes();
            ByteBuffer metaFrame = encodeFrame(MessageType.FILE_META, metaPayload);
            client.write(metaFrame);

            // 4. Stream framed FILE_CHUNK (0x05)
            int chunkSize = GroupFileConstants.CHUNK_SIZE_BYTES;
            int chunkIndex = 0;
            for (int offset = 0; offset < size; offset += chunkSize) {
                int len = Math.min(chunkSize, size - offset);
                byte[] chunkData = Arrays.copyOfRange(originalBytes, offset, offset + len);

                FileChunk chunk = new FileChunk(transferId, chunkIndex, chunkData);
                ByteBuffer chunkFrame = encodeFrame(MessageType.FILE_CHUNK, chunk.encode());
                client.write(chunkFrame);
                chunkIndex++;
            }

            // 5. Poll for H2 persistence and verification (up to 10 seconds)
            FileRecord persisted = null;
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline) {
                var found = fileRecordRepository.findById(transferId);
                if (found.isPresent()) {
                    persisted = found.get();
                    break;
                }
                Thread.sleep(50);
            }

            assertThat(persisted).isNotNull();
            assertThat(persisted.getId()).isEqualTo(transferId);
            assertThat(persisted.getOriginalName()).isEqualTo(fileName);
            assertThat(persisted.getSizeBytes()).isEqualTo(size);
            assertThat(persisted.getSha256Hash()).isEqualToIgnoringCase(expectedSha256);
            assertThat(persisted.getRecipientId()).isNull();

            // Verify disk bytes match original
            byte[] storedBytes = Files.readAllBytes(Path.of(persisted.getStoredPath()));
            assertThat(storedBytes).isEqualTo(originalBytes);
        }
    }

    private static ByteBuffer encodeFrame(MessageType type, byte[] payload) {
        int bodyLength = 2 + payload.length;
        ByteBuffer buf = ByteBuffer.allocate(4 + bodyLength);
        buf.putInt(bodyLength);
        buf.putShort(type.getCode());
        buf.put(payload);
        buf.flip();
        return buf;
    }

    private void runServerLoop() {
        ByteBuffer readBuffer = ByteBuffer.allocate(256 * 1024);
        while (serverRunning.get()) {
            try {
                selector.select(200);
                Iterator<SelectionKey> keys = selector.selectedKeys().iterator();
                while (keys.hasNext()) {
                    SelectionKey key = keys.next();
                    keys.remove();
                    if (!key.isValid()) continue;

                    if (key.isAcceptable()) {
                        SocketChannel client = serverChannel.accept();
                        if (client != null) {
                            client.configureBlocking(false);
                            client.register(selector, SelectionKey.OP_READ, new FrameDecoderState());
                        }
                    } else if (key.isReadable()) {
                        handleClientRead(key, readBuffer);
                    }
                }
            } catch (IOException e) {
                if (serverRunning.get()) {
                    // loop error
                }
            }
        }
    }

    private void handleClientRead(SelectionKey key, ByteBuffer readBuffer) {
        SocketChannel channel = (SocketChannel) key.channel();
        FrameDecoderState state = (FrameDecoderState) key.attachment();
        try {
            readBuffer.clear();
            int bytesRead = channel.read(readBuffer);
            if (bytesRead == -1) {
                key.cancel();
                channel.close();
                return;
            }
            if (bytesRead > 0) {
                readBuffer.flip();
                state.buffer.put(readBuffer);
                decodeAndDispatch(state, channel.toString());
            }
        } catch (IOException e) {
            key.cancel();
            try { channel.close(); } catch (IOException ignored) {}
        }
    }

    private void decodeAndDispatch(FrameDecoderState state, String sessionId) {
        ByteBuffer buf = state.buffer;
        buf.flip();

        while (buf.remaining() >= 4) {
            buf.mark();
            int bodyLength = buf.getInt();
            if (buf.remaining() < bodyLength) {
                buf.reset();
                break;
            }

            short typeCode = buf.getShort();
            MessageType type = MessageType.fromCode(typeCode);
            byte[] payload = new byte[bodyLength - 2];
            buf.get(payload);

            if (type == MessageType.FILE_META) {
                groupFileService.handleFileMeta(sessionId, payload);
            } else if (type == MessageType.FILE_CHUNK) {
                groupFileService.handleFileChunk(sessionId, payload);
            }
        }
        buf.compact();
    }

    private static class FrameDecoderState {
        final ByteBuffer buffer = ByteBuffer.allocate(512 * 1024);
    }
}
