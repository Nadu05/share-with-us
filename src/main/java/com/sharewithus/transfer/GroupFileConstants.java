package com.sharewithus.transfer;

/**
 * Shared constants for Member 3 group file transfer and storage.
 * Enforces the agreed 25 MB byte limit, 64 KB chunk size, and transfer buffer boundaries.
 */
public final class GroupFileConstants {

    private GroupFileConstants() {
    }

    /**
     * Exact agreed 25 MB limit in bytes: 25 * 1024 * 1024 = 26,214,400 bytes.
     * Enforced both before initiating an outbound transfer and upon receiving metadata/chunks.
     */
    public static final long MAX_FILE_SIZE_BYTES = 26_214_400L;

    /**
     * Chunk size for streaming file chunks over TCP 5000: 64 KB = 65,536 bytes.
     */
    public static final int CHUNK_SIZE_BYTES = 64 * 1024;

    /**
     * Standard UUID length in ASCII/UTF-8 representation.
     */
    public static final int TRANSFER_ID_LENGTH_BYTES = 36;

    /**
     * Maximum out-of-order pending chunks permitted per active transfer before backpressure/abort.
     * Prevents unbounded heap growth during concurrent or bursty transfers.
     */
    public static final int MAX_PENDING_CHUNKS_PER_TRANSFER = 64;

    /**
     * Default managed storage directory for group file attachments.
     */
    public static final String DEFAULT_STORAGE_DIR = "./data/files";
}
