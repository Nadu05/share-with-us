package com.sharewithus.transfer;

import java.util.Objects;

/**
 * Resolved endpoint for a direct P2P private connection, as returned by a
 * peer-lookup mechanism (Member 2 PEER_LOOKUP, once its contract exists).
 *
 * <p>This is NOT proof of identity or reachability — it is only the address
 * the lookup layer claims the recipient is listening on.</p>
 */
public record PeerEndpoint(String host, int tlsPort) {

    public PeerEndpoint {
        Objects.requireNonNull(host, "host must not be null");
    }

    /** Basic sanity validation; does not verify reachability. */
    public boolean isPlausible() {
        return !host.isBlank() && tlsPort > 0 && tlsPort <= 65535;
    }
}
