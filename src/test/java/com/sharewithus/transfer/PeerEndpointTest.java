package com.sharewithus.transfer;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PeerEndpointTest {

    @Test
    void acceptsLiteralIpv4AndIpv6EndpointsWithValidPorts() {
        assertThat(new PeerEndpoint("192.168.1.25", 5001).isPlausible()).isTrue();
        assertThat(new PeerEndpoint("2001:db8::25", 5001).isPlausible()).isTrue();
    }

    @Test
    void rejectsHostnamesMalformedAddressesAndInvalidPorts() {
        assertThat(new PeerEndpoint("peer.example", 5001).isPlausible()).isFalse();
        assertThat(new PeerEndpoint("999.1.1.1", 5001).isPlausible()).isFalse();
        assertThat(new PeerEndpoint("2001:db8::zz", 5001).isPlausible()).isFalse();
        assertThat(new PeerEndpoint("192.168.1.25", 0).isPlausible()).isFalse();
        assertThat(new PeerEndpoint("192.168.1.25", 65536).isPlausible()).isFalse();
    }
}
