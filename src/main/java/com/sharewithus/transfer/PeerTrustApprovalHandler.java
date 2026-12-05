package com.sharewithus.transfer;

import java.util.concurrent.CompletableFuture;

/** UI boundary for explicit first-contact and certificate-change approval. */
public interface PeerTrustApprovalHandler {
    CompletableFuture<Boolean> requestPeerTrust(
            String claimedUserId, String fingerprint, String previousFingerprint);
}
