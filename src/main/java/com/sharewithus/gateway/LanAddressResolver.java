package com.sharewithus.gateway;

import org.springframework.stereotype.Component;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Locale;

/**
 * Resolves the preferred LAN IPv4 address for HTTP 8080 download URLs, falling back to 127.0.0.1.
 */
@Component
public class LanAddressResolver {

    public String resolveHostAddress() {
        String fallbackNonLoopback = null;
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces == null) {
                return "127.0.0.1";
            }
            for (NetworkInterface nif : Collections.list(interfaces)) {
                if (!nif.isUp() || nif.isLoopback() || nif.isPointToPoint() || isVirtualInterface(nif)) {
                    continue;
                }
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (addr instanceof Inet4Address ipv4 && !ipv4.isLoopbackAddress()) {
                        if (ipv4.isSiteLocalAddress()) {
                            return ipv4.getHostAddress();
                        }
                        if (fallbackNonLoopback == null) {
                            fallbackNonLoopback = ipv4.getHostAddress();
                        }
                    }
                }
            }
        } catch (SocketException ignored) {
            return "127.0.0.1";
        }
        return fallbackNonLoopback != null ? fallbackNonLoopback : "127.0.0.1";
    }

    private static boolean isVirtualInterface(NetworkInterface nif) {
        if (nif.isVirtual()) {
            return true;
        }
        String name = (nif.getDisplayName() + " " + nif.getName()).toLowerCase(Locale.ROOT);
        return name.contains("virtual")
                || name.contains("vmware")
                || name.contains("vbox")
                || name.contains("hyper-v")
                || name.contains("vethernet")
                || name.contains("docker");
    }
}
