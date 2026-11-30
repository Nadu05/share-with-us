package com.sharewithus.discovery;

import com.sharewithus.discovery.model.DiscoveredRoom;

/**
 * Optional callback contract implemented by Member 2 (TCP 5000) to handle room actions
 * triggered from Member 1's {@code DiscoveryView}.
 */
public interface DiscoveryRoomActionHandler {

    void onRequestJoin(DiscoveredRoom room);

    void onCreateRoom();

    void onJoinByCode();
}
