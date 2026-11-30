package com.sharewithus.transfer;

import java.util.concurrent.CompletableFuture;

/**
 * Integration boundary for resolving a recipient's direct-P2P endpoint.
 *
 * <p>Member 2's {@code RoomService} implements this boundary by sending and
 * correlating the approved PEER_LOOKUP ({@code 0x06}) request/response on the
 * TCP 5000 control channel.</p>
 *
 * <p>Implementations should:</p>
 * <ul>
 *   <li>complete exceptionally for definitive lookup failures, transport
 *       timeouts, and protocol errors;</li>
 *   <li>treat the result as unverified addressing data only.</li>
 * </ul>
 *
 * <p>A lookup implementation may perform synchronous local repository work
 * before returning its future, so UI callers must invoke it away from the
 * JavaFX Application Thread. The current protocol does not report offline
 * status separately from not-found.</p>
 */
public interface PeerLookupGateway {

    /**
     * Requests the endpoint for {@code userId}. The returned future must be
     * completed by the lookup layer; callers must guard against stale
     * responses when the selected recipient changes mid-flight.
     */
    CompletableFuture<PeerEndpoint> lookup(String userId);
}
