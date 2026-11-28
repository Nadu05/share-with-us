package com.sharewithus.transfer;

import java.util.concurrent.CompletableFuture;

/**
 * Integration boundary for resolving a recipient's direct-P2P endpoint.
 *
 * <p><b>Owner contract (Member 2):</b> a future implementation should wrap the
 * approved PEER_LOOKUP ({@code 0x06}) request/response on the TCP 5000 control
 * channel and complete the future with the recipient's current IP and TLS
 * port. Until Member 2 publishes that API, no production bean of this type
 * exists and the private-chat UI falls back to manual host/port entry.</p>
 *
 * <p>Implementations must:</p>
 * <ul>
 *   <li>complete exceptionally on unknown/offline recipient, timeout, or
 *       protocol error — never return a guessed endpoint;</li>
 *   <li>not block the calling thread;</li>
 *   <li>treat the result as unverified addressing data only.</li>
 * </ul>
 */
public interface PeerLookupGateway {

    /**
     * Requests the endpoint for {@code userId}. The returned future must be
     * completed by the lookup layer; callers must guard against stale
     * responses when the selected recipient changes mid-flight.
     */
    CompletableFuture<PeerEndpoint> lookup(String userId);
}
