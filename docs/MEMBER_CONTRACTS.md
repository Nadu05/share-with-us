# 5-Member Module Boundaries & Interface Contracts

## Member 1 — Java NIO (Mandatory) (`com.p2pshare.nio`)
- **APIs:** `ServerSocketChannel`, `SocketChannel`, `Selector`, `ByteBuffer` (`flip()`, `clear()`, `compact()`), `FileChannel`.
- **Responsibility:** Single-thread `Selector` loop handling incoming connections on TCP `5000`, `OFFER`/`ACCEPT`/`REJECT` handshakes, and non-blocking chunked file streaming.

## Member 2 — UDP Networking (`com.p2pshare.discovery`)
- **APIs:** `DatagramSocket`, `DatagramPacket`, `InetAddress`, `setSoTimeout()`.
- **Responsibility:** Periodic `PEER_ALIVE` broadcasts on UDP `5002`, listening for peers, and maintaining the live `PeerRegistry` ("Nearby Devices") with TTL eviction.

## Member 3 — Secure Network Programming (`com.p2pshare.security`)
- **APIs:** `SSLServerSocket`, `SSLSocket`, `KeyStore` (`.jks`), `SSLContext`, `Cipher` (AES), `MessageDigest` (SHA-256).
- **Responsibility:** Encrypted transfer listener on TCP `5001`, encrypted sender client, and SHA-256 integrity verification.

## Member 4 — Multithreading & Concurrency (`com.p2pshare.concurrency`)
- **APIs:** `ExecutorService` (`Executors.newFixedThreadPool()`), `synchronized`, `Callable<String>`, `Future<String>`.
- **Responsibility:** Simultaneous multi-file transfers, background SHA-256 hashing without freezing the UI, and thread-safe `TransferLogManager`.

## Member 5 — Addressing, Naming & URLs (`com.p2pshare.network`)
- **APIs:** `InetAddress`, `NetworkInterface`, `URI`, `URL`, `HttpURLConnection`, `MalformedURLException`.
- **Responsibility:** Filtering active Wi-Fi IPv4 interfaces (excluding loopback/virtual adapters), serving offline HTTP file links on TCP `8080`, and downloading via `HttpURLConnection`.
