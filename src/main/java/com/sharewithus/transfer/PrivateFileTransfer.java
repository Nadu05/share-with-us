package com.sharewithus.transfer;

import com.sharewithus.crypto.CryptoHelper;

import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.GeneralSecurityException;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Bounded-memory file chunking and reassembly for Member 4 private transfers.
 *
 * <p>Chunking streams the file in fixed-size plaintext blocks; each block is
 * encrypted independently by {@link PrivateTransferSession} (fresh IV per
 * chunk) before being placed in a {@code DATA_CHUNK} frame.</p>
 *
 * <p>Reassembly writes decrypted plaintext incrementally to a temporary
 * sibling file, enforces contiguous sequence numbers, validates the declared
 * size, verifies SHA-256 of the reconstructed file, and only then publishes
 * the final file without overwriting an existing one. Incomplete transfers
 * are removed via {@link Reassembler#abort()} or on failure.</p>
 */
public final class PrivateFileTransfer {

    /** Hard private-file limit: 25 MiB. */
    public static final long MAX_FILE_SIZE_BYTES = 25L * 1024 * 1024;

    /**
     * Internal plaintext chunk size. Chosen so the encrypted payload stays
     * well under the codec's proposed 128 KB frame cap (ciphertext adds a
     * 16-byte GCM tag plus frame overhead). This is an implementation detail,
     * not an approved protocol value.
     */
    public static final int CHUNK_SIZE_BYTES = 48 * 1024;

    private PrivateFileTransfer() { }

    // ------------------------------------------------------------------
    // Outbound chunking
    // ------------------------------------------------------------------

    /** Functional interface to avoid a checked-exception lambda workaround. */
    @FunctionalInterface
    public interface ChunkConsumer {
        void accept(byte[] chunk, int sequenceNumber, int length) throws IOException, GeneralSecurityException;
    }

    /**
     * Locally measured file metadata for an outbound transfer. The snapshot
     * includes filesystem attributes so a caller cannot substitute stale
     * size/hash metadata after selection.
     */
    public static final class PreparedFile {
        private final Path source;
        private final String fileName;
        private final long sizeBytes;
        private final String sha256Hex;
        private final FileTime lastModifiedTime;
        private final Object fileKey;

        private PreparedFile(Path source, String fileName, long sizeBytes, String sha256Hex,
                             FileTime lastModifiedTime, Object fileKey) {
            this.source = source;
            this.fileName = fileName;
            this.sizeBytes = sizeBytes;
            this.sha256Hex = sha256Hex;
            this.lastModifiedTime = lastModifiedTime;
            this.fileKey = fileKey;
        }

        public Path source() {
            return source;
        }

        public String fileName() {
            return fileName;
        }

        public long sizeBytes() {
            return sizeBytes;
        }

        public String sha256Hex() {
            return sha256Hex;
        }

        public FileTime lastModifiedTime() {
            return lastModifiedTime;
        }

        public Object fileKey() {
            return fileKey;
        }
    }

    /**
     * Validates and hashes a source file without trusting caller-supplied
     * metadata. Empty files are valid and use the SHA-256 of the empty input.
     */
    public static PreparedFile preflightOutbound(Path file, long maxFileSizeBytes)
            throws IOException, GeneralSecurityException {
        Objects.requireNonNull(file, "File must not be null");
        if (maxFileSizeBytes < 0) {
            throw new IllegalArgumentException("maxFileSizeBytes must not be negative");
        }
        long effectiveLimit = Math.min(maxFileSizeBytes, MAX_FILE_SIZE_BYTES);

        Path source = file.toAbsolutePath().normalize();
        BasicFileAttributes before = readRegularFileAttributes(source);
        if (before.size() > effectiveLimit) {
            throw new GeneralSecurityException("File size " + before.size()
                    + " exceeds configured limit of " + effectiveLimit + " bytes");
        }
        Path basename = source.getFileName();
        String safeName = basename == null ? null : sanitizeFileName(basename.toString());
        if (safeName == null) {
            throw new GeneralSecurityException("Source file has no safe filename");
        }

        String sha256 = sha256Hex(source);
        BasicFileAttributes after = readRegularFileAttributes(source);
        if (!sameSnapshot(before, after)) {
            throw new IOException("Source file changed during outbound preflight");
        }
        return new PreparedFile(source, safeName, before.size(), sha256,
                before.lastModifiedTime(), before.fileKey());
    }

    /** Rechecks filesystem identity and digest immediately before transmission. */
    public static void verifyUnchanged(PreparedFile prepared)
            throws IOException, GeneralSecurityException {
        Objects.requireNonNull(prepared, "PreparedFile must not be null");
        BasicFileAttributes before = readRegularFileAttributes(prepared.source());
        if (!matches(prepared, before)) {
            throw new IOException("Source file changed after outbound preflight");
        }
        String currentSha256 = sha256Hex(prepared.source());
        BasicFileAttributes after = readRegularFileAttributes(prepared.source());
        if (!sameSnapshot(before, after)
                || !matches(prepared, after)
                || !prepared.sha256Hex().equalsIgnoreCase(currentSha256)) {
            throw new IOException("Source file changed after outbound preflight");
        }
    }

    /**
     * Streams {@code file} and invokes {@code consumer} once per plaintext
     * chunk. Memory usage is bounded by one chunk.
     */
    public static void forEachChunk(Path file, int chunkSize, ChunkConsumer consumer)
            throws IOException, GeneralSecurityException {
        Objects.requireNonNull(file, "File must not be null");
        Objects.requireNonNull(consumer, "Consumer must not be null");
        if (chunkSize <= 0) {
            throw new IllegalArgumentException("chunkSize must be positive");
        }
        byte[] buffer = new byte[chunkSize];
        int sequence = 0;
        try (InputStream in = Files.newInputStream(file)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                byte[] chunk = (read == chunkSize) ? buffer.clone() : java.util.Arrays.copyOf(buffer, read);
                consumer.accept(chunk, sequence++, read);
            }
        }
    }

    /**
     * Streams a preflighted source while recomputing its digest. If its bytes
     * or filesystem snapshot change during transmission, the caller receives
     * an error and must fail the transfer rather than report success.
     */
    public static void forEachChunk(PreparedFile prepared, int chunkSize,
                                    ChunkConsumer consumer)
            throws IOException, GeneralSecurityException {
        Objects.requireNonNull(prepared, "PreparedFile must not be null");
        Objects.requireNonNull(consumer, "Consumer must not be null");
        if (chunkSize <= 0) {
            throw new IllegalArgumentException("chunkSize must be positive");
        }
        BasicFileAttributes before = readRegularFileAttributes(prepared.source());
        if (!matches(prepared, before)) {
            throw new IOException("Source file changed after outbound preflight");
        }

        java.security.MessageDigest digest = newSha256Digest();
        byte[] buffer = new byte[chunkSize];
        int sequence = 0;
        long totalBytes = 0;
        try (InputStream in = Files.newInputStream(prepared.source())) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
                totalBytes += read;
                byte[] chunk = (read == chunkSize)
                        ? buffer.clone() : java.util.Arrays.copyOf(buffer, read);
                consumer.accept(chunk, sequence++, read);
            }
        }

        BasicFileAttributes after = readRegularFileAttributes(prepared.source());
        if (!sameSnapshot(before, after)
                || !matches(prepared, after)
                || totalBytes != prepared.sizeBytes()
                || !prepared.sha256Hex().equalsIgnoreCase(toHex(digest.digest()))) {
            throw new IOException("Source file changed during outbound transmission");
        }
    }

    private static BasicFileAttributes readRegularFileAttributes(Path file) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(
                file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || !Files.isReadable(file)) {
            throw new IOException("Source is not a readable regular file: " + file);
        }
        return attributes;
    }

    private static boolean matches(PreparedFile prepared, BasicFileAttributes attributes) {
        return attributes.size() == prepared.sizeBytes()
                && attributes.lastModifiedTime().equals(prepared.lastModifiedTime())
                && (prepared.fileKey() == null || attributes.fileKey() == null
                || prepared.fileKey().equals(attributes.fileKey()));
    }

    private static boolean sameSnapshot(BasicFileAttributes first, BasicFileAttributes second) {
        return first.size() == second.size()
                && first.lastModifiedTime().equals(second.lastModifiedTime())
                && (first.fileKey() == null || second.fileKey() == null
                || first.fileKey().equals(second.fileKey()));
    }

    private static String sha256Hex(Path file) throws IOException {
        CryptoHelper helper = new CryptoHelper();
        try (InputStream in = Files.newInputStream(file)) {
            return helper.computeSha256(in);
        }
    }

    private static java.security.MessageDigest newSha256Digest()
            throws GeneralSecurityException {
        return java.security.MessageDigest.getInstance("SHA-256");
    }

    private static String toHex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        }
        return result.toString();
    }

    // ------------------------------------------------------------------
    // Filename safety
    // ------------------------------------------------------------------

    /**
     * Reduces a candidate file name to a safe single path component.
     * Returns {@code null} when nothing safe remains.
     */
    public static String sanitizeFileName(String fileName) {
        if (fileName == null) {
            return null;
        }
        String name = fileName.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        name = name.trim();
        if (name.isEmpty() || name.equals(".") || name.equals("..")
                || name.indexOf(':') >= 0) {
            return null;
        }
        return name;
    }

    // ------------------------------------------------------------------
    // Inbound reassembly
    // ------------------------------------------------------------------

    /**
     * Reassembles one inbound private file transfer. Create via
     * {@link #beginReassembler(Path, String, long, String)}.
     */
    public static final class Reassembler {

        private final Path targetDir;
        private final String fileName;
        private final long declaredSize;
        private final String expectedSha256;
        private final String transferId = UUID.randomUUID().toString();
        private final Path tempFile;
        private final Path finalFile;
        private RandomAccessFile raf;
        private long bytesWritten;
        private int nextSequence;
        private boolean completed;
        private boolean aborted;

        private Reassembler(Path targetDir, String fileName, long declaredSize,
                            String expectedSha256, Path tempFile, Path finalFile)
                throws IOException {
            this.targetDir = targetDir;
            this.fileName = fileName;
            this.declaredSize = declaredSize;
            this.expectedSha256 = expectedSha256;
            this.tempFile = tempFile;
            this.finalFile = finalFile;
        }

        /**
         * Validates metadata and creates the temp file. Rejects unsafe names,
         * negative sizes, sizes over the 25 MB limit, and malformed hashes.
         */
        public static Reassembler begin(Path targetDir, String fileName,
                                        long declaredSize, String sha256Hex,
                                        long maxFileSizeBytes)
                throws IOException, GeneralSecurityException {
            Objects.requireNonNull(targetDir, "Target directory must not be null");
            String safe = sanitizeFileName(fileName);
            if (safe == null) {
                throw new GeneralSecurityException("Unsafe or empty file name: " + fileName);
            }
            // Zero-byte files are valid: an empty payload has a well-defined
            // SHA-256 (e3b0c442...) and completes with no DATA_CHUNK frames.
            if (maxFileSizeBytes < 0) {
                throw new IllegalArgumentException("maxFileSizeBytes must not be negative");
            }
            long effectiveLimit = Math.min(maxFileSizeBytes, MAX_FILE_SIZE_BYTES);
            if (declaredSize < 0 || declaredSize > effectiveLimit) {
                throw new GeneralSecurityException("Declared file size " + declaredSize
                        + " outside allowed range (0.." + effectiveLimit + ")");
            }
            if (sha256Hex == null || sha256Hex.length() != 64) {
                throw new GeneralSecurityException("SHA-256 must be 64 hex characters");
            }
            Files.createDirectories(targetDir);
            return beginWithTargetName(targetDir, safe, safe, declaredSize, sha256Hex,
                    maxFileSizeBytes, effectiveLimit);
        }

        static Reassembler beginWithUniqueTargetName(
                Path targetDir, String fileName, String targetFileName,
                long declaredSize, String sha256Hex, long maxFileSizeBytes)
                throws IOException, GeneralSecurityException {
            Objects.requireNonNull(targetDir, "Target directory must not be null");
            String safeName = sanitizeFileName(fileName);
            String safeTargetName = sanitizeFileName(targetFileName);
            if (safeName == null || safeTargetName == null) {
                throw new GeneralSecurityException("Unsafe or empty private filename");
            }
            if (maxFileSizeBytes < 0) {
                throw new IllegalArgumentException("maxFileSizeBytes must not be negative");
            }
            long effectiveLimit = Math.min(maxFileSizeBytes, MAX_FILE_SIZE_BYTES);
            return beginWithTargetName(targetDir, safeName, safeTargetName, declaredSize,
                    sha256Hex, maxFileSizeBytes, effectiveLimit);
        }

        private static Reassembler beginWithTargetName(
                Path targetDir, String metadataFileName, String targetFileName,
                long declaredSize, String sha256Hex, long maxFileSizeBytes,
                long effectiveLimit)
                throws IOException, GeneralSecurityException {
            if (declaredSize < 0 || declaredSize > effectiveLimit) {
                throw new GeneralSecurityException("Declared file size " + declaredSize
                        + " outside allowed range (0.." + effectiveLimit + ")");
            }
            if (sha256Hex == null || sha256Hex.length() != 64) {
                throw new GeneralSecurityException("SHA-256 must be 64 hex characters");
            }
            Files.createDirectories(targetDir);
            Path temp = targetDir.resolve("." + targetFileName + ".part-" + UUID.randomUUID());
            Path fin = targetDir.resolve(targetFileName);
            Reassembler r = new Reassembler(targetDir, metadataFileName, declaredSize,
                    sha256Hex.toLowerCase(Locale.ROOT), temp, fin);
            r.raf = new RandomAccessFile(temp.toFile(), "rw");
            return r;
        }

        /**
         * Appends one decrypted chunk. Sequence numbers must be contiguous
         * from 0; duplicates, gaps, and post-completion writes are rejected.
         */
        public synchronized void acceptChunk(int sequenceNumber, byte[] plaintext)
                throws IOException, GeneralSecurityException {
            if (completed || aborted) {
                throw new GeneralSecurityException("Transfer already finished");
            }
            if (sequenceNumber != nextSequence) {
                throw new GeneralSecurityException("Out-of-order chunk: expected seq "
                        + nextSequence + ", got " + sequenceNumber);
            }
            if (bytesWritten + plaintext.length > declaredSize) {
                throw new GeneralSecurityException("Chunk exceeds declared file size");
            }
            raf.write(plaintext);
            bytesWritten += plaintext.length;
            nextSequence++;
        }

        /** Bytes received so far (diagnostics only). */
        public synchronized long bytesWritten() {
            return bytesWritten;
        }

        public synchronized int nextSequence() {
            return nextSequence;
        }

        /** Safe basename declared for this transfer. */
        public String fileName() {
            return fileName;
        }

        /** Declared file size in bytes. */
        public long declaredSize() {
            return declaredSize;
        }

        /** Expected SHA-256 digest in lowercase hexadecimal. */
        public String expectedSha256() {
            return expectedSha256;
        }

        /**
         * Local idempotency key for Saved Area callbacks; it is not part of the wire protocol.
         */
        public String transferId() {
            return transferId;
        }

        /**
         * Verifies size and SHA-256, then publishes the file without
         * overwriting an existing target. Returns the final path.
         */
        public synchronized Path complete() throws IOException, GeneralSecurityException {
            if (completed || aborted) {
                throw new GeneralSecurityException("Transfer already finished");
            }
            try {
                if (bytesWritten != declaredSize) {
                    throw new GeneralSecurityException("Incomplete file: got "
                            + bytesWritten + " of " + declaredSize + " bytes");
                }
                String actual = sha256Hex(tempFile);
                if (!actual.equalsIgnoreCase(expectedSha256)) {
                    throw new GeneralSecurityException("SHA-256 mismatch: expected "
                            + expectedSha256 + ", got " + actual);
                }
                // Close the temp file before publishing: Windows refuses to
                // move an open file.
                closeRaf();
                try {
                    Files.move(tempFile, finalFile);
                } catch (FileAlreadyExistsException e) {
                    throw new IOException("Refusing to overwrite existing file: " + finalFile, e);
                } catch (IOException e) {
                    // Some platforms report existing target as AccessDeniedException.
                    if (Files.exists(finalFile)) {
                        throw new IOException("Refusing to overwrite existing file: " + finalFile, e);
                    }
                    throw e;
                }
                completed = true;
                return finalFile;
            } finally {
                closeRaf();
            }
        }

        /** Aborts the transfer and deletes the temp file. Idempotent. */
        public synchronized void abort() {
            if (completed || aborted) {
                return;
            }
            aborted = true;
            closeRaf();
            try {
                Files.deleteIfExists(tempFile);
            } catch (IOException ignored) {
            }
        }

        private void closeRaf() {
            try {
                if (raf != null) {
                    raf.close();
                }
            } catch (IOException ignored) {
            } finally {
                raf = null;
            }
        }

        private static String sha256Hex(Path file) throws IOException {
            CryptoHelper helper = new CryptoHelper();
            try (InputStream in = Files.newInputStream(file)) {
                return helper.computeSha256(in);
            }
        }
    }
}
