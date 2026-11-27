# Wire Protocols & Packet Specifications

## 1. UDP 5002 — Peer Discovery Protocol (Member 2)

- **Socket:** `DatagramSocket` bound to `0.0.0.0:5002` with `setBroadcast(true)` and `setSoTimeout(3000)`.
- **Broadcast Interval:** Every `2000 ms` to subnet broadcast address (e.g., `192.168.1.255`) or `255.255.255.255`.
- **Eviction TTL:** `8000 ms` (4 missed heartbeats).

### Packet Formats (UTF-8, pipe-delimited)
```text
PEER_ALIVE|<peerId>|<deviceName>|<ipv4Address>|<nioPort>|<tlsPort>|<httpPort>|<timestampMs>
PEER_BYE|<peerId>
```

---

## 2. TCP 5000 — Java NIO Control & Fast Transfer (Member 1)

Runs on a single `Selector` thread managing `ServerSocketChannel` (`OP_ACCEPT`) and `SocketChannel` (`OP_READ` / `OP_WRITE`).

### Control Framing
```text
[4-byte int: payloadLength][UTF-8 payload]
```

### Handshake & Transfer Sequence
1. **Sender -> Receiver:** `OFFER|<transferId>|<fileName>|<fileSizeBytes>|<sha256Hex>`
2. **Receiver -> Sender:** `ACCEPT|<transferId>` or `REJECT|<transferId>|<reason>`
3. **Sender -> Receiver:** Raw `fileSizeBytes` streamed via `FileChannel` and `ByteBuffer` (`flip()`, `clear()`, `compact()`).
4. **Receiver -> Sender:** `DONE|<transferId>|OK` (after SHA-256 verification).

```mermaid
sequenceDiagram
    participant M2_A as Peer A (UDP 5002)
    participant M2_B as Peer B (UDP 5002)
    participant M4_A as Peer A (ExecutorService)
    participant M1_A as Peer A (NIO Client)
    participant M1_B as Peer B (NIO Selector 5000)

    M2_B->>M2_A: Broadcast PEER_ALIVE (192.168.1.24)
    M2_A->>M2_A: Update PeerRegistry ("Nearby Devices")
    M4_A->>M4_A: Submit Callable<String> FileHashTask (SHA-256)
    M4_A->>M1_A: Future.get() -> sha256Hex
    M1_A->>M1_B: Connect SocketChannel (192.168.1.24:5000)
    M1_A->>M1_B: OFFER|<id>|<fileName>|<size>|<sha256>
    M1_B->>M1_A: ACCEPT|<id>
    M1_A->>M1_B: FileChannel chunked stream
    M1_B->>M1_B: Write to FileChannel & verify SHA-256
    M1_B->>M1_A: DONE|<id>|OK
```

---

## 3. TCP 5001 — JSSE TLS Encrypted Transfer (Member 3)

- **Transport:** `SSLServerSocket` / `SSLSocket` via `SSLContext` backed by a `.jks` `KeyStore`.
- **Encryption & Integrity:** TLS channel + `Cipher` (`AES/GCM/NoPadding`) + SHA-256 verification.

---

## 4. TCP 8080 — Local HTTP File-Link Endpoint (Member 5)

- **URL Format:** `http://<local-ip>:8080/files/<token>/<encodedFileName>`
- **Endpoints:**
  - `GET /files/<token>/<filename>` -> `200 OK`, `Content-Length`, `Content-Disposition`, `X-File-SHA256`, file bytes.
  - `HEAD /files/<token>/<filename>` -> Metadata headers only.
  - Invalid token -> `404 Not Found`.
