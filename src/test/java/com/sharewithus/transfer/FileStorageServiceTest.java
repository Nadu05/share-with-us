package com.sharewithus.transfer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileStorageServiceTest {

    @TempDir
    Path tempStorageDir;

    private FileStorageService storageService;

    @BeforeEach
    void setUp() {
        storageService = new FileStorageService(
                tempStorageDir.toString(),
                GroupFileConstants.MAX_FILE_SIZE_BYTES
        );
    }

    @Test
    void shouldEnforceAgreed25MbByteLimit() {
        // Valid sizes
        storageService.validateFileSize(1L);
        storageService.validateFileSize(GroupFileConstants.MAX_FILE_SIZE_BYTES); // Exactly 26,214,400 bytes

        // Invalid: 0 or negative
        assertThatThrownBy(() -> storageService.validateFileSize(0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("strictly positive");

        assertThatThrownBy(() -> storageService.validateFileSize(-1L))
                .isInstanceOf(IllegalArgumentException.class);

        // Invalid: Exactly 1 byte over 25 MB (26,214,401 bytes)
        long oneByteOver = GroupFileConstants.MAX_FILE_SIZE_BYTES + 1L;
        assertThatThrownBy(() -> storageService.validateFileSize(oneByteOver))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exceeds maximum allowed limit of 26214400 bytes (25 MB)");
    }

    @Test
    void shouldComputeSha256StreamingWithoutLoadingEntireFile() throws IOException {
        Path testFile = tempStorageDir.resolve("sample.txt");
        byte[] content = "Hello Share With Us chunked streaming protocol!".getBytes(StandardCharsets.UTF_8);
        Files.write(testFile, content);

        MessageDigest md = FileStorageService.createSha256Digest();
        md.update(content);
        String expectedHash = HexFormat.of().formatHex(md.digest());

        String computedHash = storageService.computeSha256(testFile);
        assertThat(computedHash).isEqualToIgnoringCase(expectedHash);
    }

    @Test
    void shouldStageAndCommitTempFileWithUuidName() throws IOException {
        String transferId = "test-transfer-123";
        Path tempFile = storageService.createTempFile(transferId);
        assertThat(Files.exists(tempFile)).isTrue();
        assertThat(tempFile.getFileName().toString()).startsWith(".temp_" + transferId);

        try (FileChannel channel = storageService.openWriteChannel(tempFile)) {
            storageService.writeChunk(channel, "Chunk 1 ".getBytes(StandardCharsets.UTF_8));
            storageService.writeChunk(channel, "Chunk 2".getBytes(StandardCharsets.UTF_8));
        }

        Path committedFile = storageService.commitTempFile(tempFile, "presentation.pdf");
        assertThat(Files.exists(tempFile)).isFalse();
        assertThat(Files.exists(committedFile)).isTrue();
        assertThat(committedFile.getFileName().toString()).endsWith(".pdf");
        assertThat(Files.readString(committedFile)).isEqualTo("Chunk 1 Chunk 2");
    }

    @Test
    void shouldDeleteQuietly() throws IOException {
        Path file = tempStorageDir.resolve("to_delete.txt");
        Files.writeString(file, "temp");
        assertThat(Files.exists(file)).isTrue();

        storageService.deleteQuietly(file);
        assertThat(Files.exists(file)).isFalse();

        // Calling again does not throw
        storageService.deleteQuietly(file);
        storageService.deleteQuietly(null);
    }
}
