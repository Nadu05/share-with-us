package com.sharewithus.transfer;

import com.sharewithus.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Manages disk persistence and streaming SHA-256 integrity hashing for file transfers.
 * Avoids loading complete files into memory by utilizing {@link FileChannel} and bounded buffers.
 * Enforces UUID-based disk names in the managed storage directory while preserving the original name
 * strictly as metadata.
 */
@Service
public class FileStorageService {

    private static final Logger log = LoggerFactory.getLogger(FileStorageService.class);
    private static final int BUFFER_CAPACITY = 64 * 1024; // 64 KB streaming buffer

    private final Path storageDir;
    private final long maxSizeBytes;

    @Autowired
    public FileStorageService(AppProperties appProperties) {
        this(
                appProperties != null && appProperties.getStorage() != null && appProperties.getStorage().getDir() != null
                        ? appProperties.getStorage().getDir()
                        : GroupFileConstants.DEFAULT_STORAGE_DIR,
                appProperties != null && appProperties.getFiles() != null && appProperties.getFiles().getMaxSizeBytes() > 0
                        ? appProperties.getFiles().getMaxSizeBytes()
                        : GroupFileConstants.MAX_FILE_SIZE_BYTES
        );
    }

    public FileStorageService(String storageDirPath, long maxSizeBytes) {
        this.storageDir = Paths.get(storageDirPath != null ? storageDirPath : GroupFileConstants.DEFAULT_STORAGE_DIR)
                .toAbsolutePath().normalize();
        this.maxSizeBytes = maxSizeBytes > 0 ? maxSizeBytes : GroupFileConstants.MAX_FILE_SIZE_BYTES;
        initStorageDirectory();
    }

    private void initStorageDirectory() {
        try {
            Files.createDirectories(storageDir);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to initialize storage directory: " + storageDir, e);
        }
    }

    public Path getStorageDir() {
        return storageDir;
    }

    public long getMaxSizeBytes() {
        return maxSizeBytes;
    }

    /**
     * Creates a staged temporary file for an incoming transfer.
     */
    public Path createTempFile(String transferId) throws IOException {
        String tempName = ".temp_" + transferId + "_" + System.nanoTime() + ".part";
        Path tempPath = storageDir.resolve(tempName);
        return Files.createFile(tempPath);
    }

    /**
     * Opens a FileChannel for writing to the specified file.
     */
    public FileChannel openWriteChannel(Path path) throws IOException {
        return FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    }

    /**
     * Appends a chunk to the given FileChannel.
     */
    public void writeChunk(FileChannel channel, byte[] data) throws IOException {
        if (data == null || data.length == 0) {
            return;
        }
        ByteBuffer buffer = ByteBuffer.wrap(data);
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    /**
     * Atomically promotes a verified temporary file to permanent storage using a UUID filename.
     * Preserves the file extension if present to aid MIME identification.
     *
     * @param tempFile temporary file path
     * @param originalFilename display filename for extension extraction
     * @return absolute path of the permanently stored file
     */
    public Path commitTempFile(Path tempFile, String originalFilename) throws IOException {
        String extension = extractExtension(originalFilename);
        String uuidFileName = UUID.randomUUID().toString() + extension;
        Path finalPath = storageDir.resolve(uuidFileName);

        try {
            Files.move(tempFile, finalPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException atomicMoveFailed) {
            log.debug("Atomic move not supported; falling back to standard replace: {}", atomicMoveFailed.getMessage());
            Files.move(tempFile, finalPath, StandardCopyOption.REPLACE_EXISTING);
        }
        return finalPath.toAbsolutePath().normalize();
    }

    /**
     * Streams through a file with FileChannel to compute its SHA-256 hash without loading
     * the whole file into heap.
     */
    public String computeSha256(Path path) throws IOException {
        MessageDigest digest = createSha256Digest();
        ByteBuffer buffer = ByteBuffer.allocateDirect(BUFFER_CAPACITY);

        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            while (channel.read(buffer) > 0) {
                buffer.flip();
                digest.update(buffer);
                buffer.clear();
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * Validates that the file size complies with the 25 MB limit.
     */
    public void validateFileSize(long sizeBytes) {
        if (sizeBytes <= 0) {
            throw new IllegalArgumentException("File size must be strictly positive: " + sizeBytes + " bytes");
        }
        if (sizeBytes > maxSizeBytes) {
            throw new IllegalArgumentException(String.format(
                    "File size %d bytes exceeds maximum allowed limit of %d bytes (25 MB)",
                    sizeBytes, maxSizeBytes));
        }
    }

    public static MessageDigest createSha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 digest algorithm not available", e);
        }
    }

    /**
     * Deletes a file safely without throwing if it does not exist.
     */
    public void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            log.warn("Failed to delete file {}: {}", path, e.getMessage());
        }
    }

    private static String extractExtension(String filename) {
        if (filename == null) {
            return "";
        }
        int lastDot = filename.lastIndexOf('.');
        if (lastDot > 0 && lastDot < filename.length() - 1) {
            String ext = filename.substring(lastDot).toLowerCase();
            // Basic sanitization: alphanumeric only
            if (ext.matches("^\\.[a-zA-Z0-9]{1,10}$")) {
                return ext;
            }
        }
        return "";
    }
}
