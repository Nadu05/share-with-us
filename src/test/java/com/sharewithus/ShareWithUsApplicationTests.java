package com.sharewithus;

import com.sharewithus.config.AppProperties;
import com.sharewithus.control.RoomService;
import com.sharewithus.transfer.PeerLookupGateway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class ShareWithUsApplicationTests {

    @Autowired
    private AppProperties appProperties;

    @Autowired
    private PeerLookupGateway peerLookupGateway;

    @Test
    void contextLoadsAndDefaultPortsAreConfigured() {
        assertThat(appProperties.getPorts().getControl()).isEqualTo(5000);
        assertThat(appProperties.getPorts().getTls()).isEqualTo(5001);
        assertThat(appProperties.getPorts().getDiscovery()).isEqualTo(5002);
        assertThat(appProperties.getPorts().getHttp()).isEqualTo(8080);
        assertThat(appProperties.getRooms().getMaxMembers()).isEqualTo(20);
        assertThat(peerLookupGateway).isInstanceOf(RoomService.class);
    }
}
