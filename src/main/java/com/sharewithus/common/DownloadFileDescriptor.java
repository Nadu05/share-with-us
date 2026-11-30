package com.sharewithus.common;

/**
 * Cross-member descriptor for a downloadable file managed by Member 3, 4, or 5.
 */
public record DownloadFileDescriptor(
        String fileId,
        String originalName,
        String storedPath,
        long sizeBytes,
        String contentType,
        String sha256Hash
) {
}
