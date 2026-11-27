# System Architecture & Concurrency Model

## 1. High-Level Symmetric Peer Architecture

Every laptop runs an identical instance of the application. No central server or internet connection is required.

```mermaid
flowchart TB
    subgraph PeerA["Peer A (Laptop 1 — 192.168.1.10)"]
        UI_A["Desktop UI / CLI Controller"]
        M5_A["Member 5: NetworkInspector & LinkManager"]
        M4_A["Member 4: TransferManager & HashExecutor"]
        M2_A["Member 2: UdpDiscoveryService (UDP 5002)"]
        M1_A["Member 1: NioPeerServer / NioClient (TCP 5000)"]
        M3_A["Member 3: TlsTransferService (TCP 5001)"]
        HTTP_A["Member 5: LocalHttpFileServer (TCP 8080)"]

        UI_A --> M5_A
        UI_A --> M4_A
        UI_A --> M2_A
        M4_A --> M1_A
        M4_A --> M3_A
        M5_A --> HTTP_A
    end

    subgraph PeerB["Peer B (Laptop 2 — 192.168.1.24)"]
        M2_B["UdpDiscoveryService (UDP 5002)"]
        M1_B["NioPeerServer (TCP 5000)"]
        M3_B["TlsTransferService (TCP 5001)"]
        HTTP_B["LocalHttpFileServer (TCP 8080)"]
    end

    M2_A <-->|"UDP 5002: PEER_ALIVE Broadcasts"| M2_B
    M1_A <-->|"TCP 5000: NIO Handshake & FileChannel"| M1_B
    M3_A <-->|"TCP 5001: JSSE TLS + AES + SHA-256"| M3_B
    M5_A <-->|"TCP 8080: Offline HTTP GET /files/..."| HTTP_B
```

## 2. Package Structure

```text
src/main/java/com/p2pshare/
├── app/
│   ├── Main.java                      # Application bootstrap & lifecycle coordinator
│   └── PeerContext.java               # Shared runtime state (local IP, peer ID, port config)
├── model/
│   ├── PeerInfo.java                  # Discovered peer (peerId, hostname, ip, lastSeenMs)
│   ├── TransferRequest.java           # File metadata (transferId, fileName, fileSize, sha256, mode)
│   └── TransferLogEntry.java          # Thread-safe transfer history record
├── discovery/                         # [Member 2] UDP Networking
│   ├── UdpDiscoveryService.java
│   └── PeerRegistry.java
├── nio/                               # [Member 1] Java NIO (Mandatory)
│   ├── NioPeerServer.java
│   ├── NioPeerClient.java
│   └── NioSessionState.java
├── security/                          # [Member 3] Secure Network Programming
│   ├── TlsContextFactory.java
│   ├── TlsTransferServer.java
│   ├── TlsTransferClient.java
│   └── IntegrityUtil.java
├── concurrency/                       # [Member 4] Multithreading & Concurrency
│   ├── TransferExecutor.java
│   ├── FileHashTask.java
│   └── TransferLogManager.java
└── network/                           # [Member 5] Addressing, Naming & URLs
    ├── NetworkInspector.java
    ├── LocalHttpFileServer.java
    └── HttpLinkDownloader.java
```

## 3. Concurrency & Threading Model

| Thread / Pool | Responsibility | Synchronization / Safety |
| :--- | :--- | :--- |
| **UI / Main Thread** | Renders Nearby Devices, progress bars, and logs | Never performs blocking socket I/O or file hashing |
| **UDP Listener Thread** | `DatagramSocket.receive()` with `setSoTimeout(3000)` | Updates `ConcurrentHashMap<String, PeerInfo>` in `PeerRegistry` |
| **UDP Broadcaster Thread** | Sends `PEER_ALIVE` every 2,000 ms | Reads immutable local `PeerContext` |
| **NIO Selector Thread (Single)** | `Selector.select()` loop for `TCP 5000` | Single-threaded event loop; no lock contention on `ByteBuffer`s |
| **Transfer Pool (`newFixedThreadPool(4)`)** | Runs parallel `NioPeerClient`, `TlsTransferClient`, & HTTP downloads | Each task writes to `TransferLogManager` via `synchronized` methods |
| **Hash Pool (`Callable<String>`)** | Computes SHA-256 via `Future<String>` | Non-blocking for UI; awaited only by the transfer worker |
| **HTTP Server Thread(s)** | Accepts `TCP 8080` requests | Read-only access to `SharedLinkRegistry` (`ConcurrentHashMap`) |
