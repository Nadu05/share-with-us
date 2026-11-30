package com.sharewithus.transfer;

import com.sharewithus.crypto.CryptoHelper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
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
            if (declaredSize < 0 || declaredSize > maxFileSizeBytes) {
                throw new GeneralSecurityException("Declared file size " + declaredSize
                        + " outside allowed range (0.." + maxFileSizeBytes + ")");
            }
            if (sha256Hex == null || sha256Hex.length() != 64) {
                throw new GeneralSecurityException("SHA-256 must be 64 hex characters");
            }
            Files.createDirectories(targetDir);
            Path temp = targetDir.resolve("." + safe + ".part-" + UUID.randomUUID());
            Path fin = targetDir.resolve(safe);
            Reassembler r = new Reassembler(targetDir, safe, declaredSize,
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
