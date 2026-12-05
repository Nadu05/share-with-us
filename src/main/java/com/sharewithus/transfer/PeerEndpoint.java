package com.sharewithus.transfer;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Objects;

/**
 * Resolved literal IP endpoint for a direct P2P private connection.
 *
 * <p>This is NOT proof of identity or reachability — it is only the address
 * the lookup layer claims the recipient is listening on.</p>
 */
public record PeerEndpoint(String host, int tlsPort) {

    public PeerEndpoint {
        Objects.requireNonNull(host, "host must not be null");
        host = host.trim();
    }

    /** Validates a literal IPv4/IPv6 address and port; it does not prove identity or reachability. */
    public boolean isPlausible() {
        return isValidIpAddress(host) && tlsPort > 0 && tlsPort <= 65535;
    }

    public static boolean isValidIpAddress(String address) {
        if (address == null || address.isBlank() || !address.equals(address.trim())) {
            return false;
        }
        if (address.indexOf(':') >= 0) {
            try {
                return InetAddress.getByName(address) instanceof Inet6Address;
            } catch (UnknownHostException e) {
                return false;
            }
        }

        String[] octets = address.split("\\.", -1);
        if (octets.length != 4) {
            return false;
        }
        for (String octet : octets) {
            if (octet.isEmpty() || octet.length() > 3) {
                return false;
            }
            for (int i = 0; i < octet.length(); i++) {
                char digit = octet.charAt(i);
                if (digit < '0' || digit > '9') {
                    return false;
                }
            }
            try {
                if (Integer.parseInt(octet) > 255) {
                    return false;
                }
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return true;
    }
}
