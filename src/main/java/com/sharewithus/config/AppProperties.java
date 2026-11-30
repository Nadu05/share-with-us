package com.sharewithus.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties(prefix = "app")
public class AppProperties {

    private final Ports ports = new Ports();
    private final Discovery discovery = new Discovery();
    private final Storage storage = new Storage();
    private final Saved saved = new Saved();
    private final Http http = new Http();
    private final Files files = new Files();
    private final Rooms rooms = new Rooms();
    private final Retention retention = new Retention();
    private final Security security = new Security();

    public Ports getPorts() { return ports; }
    public Discovery getDiscovery() { return discovery; }
    public Storage getStorage() { return storage; }
    public Saved getSaved() { return saved; }
    public Http getHttp() { return http; }
    public Files getFiles() { return files; }
    public Rooms getRooms() { return rooms; }
    public Retention getRetention() { return retention; }
    public Security getSecurity() { return security; }

    public static class Ports {
        private int control = 5000;
        private int tls = 5001;
        private int discovery = 5002;
        private int http = 8080;

        public int getControl() { return control; }
        public void setControl(int control) { this.control = control; }
        public int getTls() { return tls; }
        public void setTls(int tls) { this.tls = tls; }
        public int getDiscovery() { return discovery; }
        public void setDiscovery(int discovery) { this.discovery = discovery; }
        public int getHttp() { return http; }
        public void setHttp(int http) { this.http = http; }
    }

    public static class Discovery {
        private long intervalMs = 2000;
        private long timeoutMs = 8000;
        private String peerPorts = "";

        public long getIntervalMs() { return intervalMs; }
        public void setIntervalMs(long intervalMs) { this.intervalMs = intervalMs; }
        public long getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(long timeoutMs) { this.timeoutMs = timeoutMs; }
        public String getPeerPorts() { return peerPorts; }
        public void setPeerPorts(String peerPorts) { this.peerPorts = peerPorts; }
    }

    public static class Storage {
        private String dir = "./data/files";

        public String getDir() { return dir; }
        public void setDir(String dir) { this.dir = dir; }
    }

    public static class Saved {
        private String dir = "./data/saved";

        public String getDir() { return dir; }
        public void setDir(String dir) { this.dir = dir; }
    }

    public static class Http {
        private int tokenTtlMinutes = 15;

        public int getTokenTtlMinutes() { return tokenTtlMinutes; }
        public void setTokenTtlMinutes(int tokenTtlMinutes) { this.tokenTtlMinutes = tokenTtlMinutes; }
    }

    public static class Files {
        private long maxSizeBytes = 26_214_400L; // 25 MB

        public long getMaxSizeBytes() { return maxSizeBytes; }
        public void setMaxSizeBytes(long maxSizeBytes) { this.maxSizeBytes = maxSizeBytes; }
    }

    public static class Rooms {
        private int maxMembers = 20;

        public int getMaxMembers() { return maxMembers; }
        public void setMaxMembers(int maxMembers) { this.maxMembers = maxMembers; }
    }

    public static class Retention {
        private int days = 7;

        public int getDays() { return days; }
        public void setDays(int days) { this.days = days; }
    }

    public static class Security {
        private String keystorePath = "./data/security/private-peer.p12";
        private String peerTrustPath = "./data/security/peer-trust.properties";
        /** TCP connect timeout for outbound private P2P connections (ms). */
        private long connectTimeoutMs = 10_000;
        /** TLS handshake timeout for inbound and outbound private connections (ms). */
        private long handshakeTimeoutMs = 10_000;
        /** Max idle time while a private file transfer is active before the connection fails (ms). */
        private long transferTimeoutMs = 120_000;
        public String getKeystorePath() { return keystorePath; }
        public void setKeystorePath(String keystorePath) { this.keystorePath = keystorePath; }
        public String getPeerTrustPath() { return peerTrustPath; }
        public void setPeerTrustPath(String peerTrustPath) { this.peerTrustPath = peerTrustPath; }
        public long getConnectTimeoutMs() { return connectTimeoutMs; }
        public void setConnectTimeoutMs(long connectTimeoutMs) { this.connectTimeoutMs = connectTimeoutMs; }
        public long getHandshakeTimeoutMs() { return handshakeTimeoutMs; }
        public void setHandshakeTimeoutMs(long handshakeTimeoutMs) { this.handshakeTimeoutMs = handshakeTimeoutMs; }
        public long getTransferTimeoutMs() { return transferTimeoutMs; }
        public void setTransferTimeoutMs(long transferTimeoutMs) { this.transferTimeoutMs = transferTimeoutMs; }
    }
}
