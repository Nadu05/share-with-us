package com.sharewithus.ui;

import com.sharewithus.discovery.model.DiscoveredRoom;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DiscoveryControllerFilterTest {

    private final List<DiscoveredRoom> sampleRooms = List.of(
            new DiscoveredRoom("r-1", "Study Group", "u-1", "alice", "192.168.1.14", 5000, 4, 20, true, 1000L),
            new DiscoveredRoom("r-2", "Weekend Plans", "u-2", "sara", "192.168.1.18", 5000, 6, 20, true, 1000L),
            new DiscoveredRoom("r-3", "Design Team", "u-3", "michael", "192.168.1.22", 5000, 20, 20, false, 1000L)
    );

    @Test
    void filtersByRoomNameHostUsernameAndIpCaseInsensitively() {
        assertThat(DiscoveryController.filterRooms(sampleRooms, "study", false))
                .extracting(DiscoveredRoom::roomId)
                .containsExactly("r-1");

        assertThat(DiscoveryController.filterRooms(sampleRooms, "SARA", false))
                .extracting(DiscoveredRoom::roomId)
                .containsExactly("r-2");

        assertThat(DiscoveryController.filterRooms(sampleRooms, "192.168.1.22", false))
                .extracting(DiscoveredRoom::roomId)
                .containsExactly("r-3");
    }

    @Test
    void onlineOnlyExcludesOfflineRooms() {
        assertThat(DiscoveryController.filterRooms(sampleRooms, "", true))
                .extracting(DiscoveredRoom::roomId)
                .containsExactly("r-1", "r-2");

        assertThat(DiscoveryController.filterRooms(sampleRooms, "design", true))
                .isEmpty();
    }
}
