package com.sharewithus.common;

/**
 * Contract for requesting an HTTP 8080 download URL for a shared file.
 * Member 2 implements this over TCP 5000 TOKEN_REQUEST (0x09) for remote peers;
 * Member 5 supplies a local fallback when the current device hosts the file or Saved snapshot.
 */
public interface TokenRequester {

    String requestDownloadUrl(String fileId, String roomHostIp);
}
