package com.sharewithus.common;

import java.util.Optional;

/**
 * SPI implemented by Members 3 and 4 (and Member 5 for Saved Area snapshots)
 * so HttpGatewayServer can resolve file paths without hard-coupling to member repositories.
 */
public interface DownloadFileResolver {

    Optional<DownloadFileDescriptor> resolveFile(String fileId);
}
