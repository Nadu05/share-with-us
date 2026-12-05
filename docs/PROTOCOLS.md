# Wire Protocols & Port Specification

All four protocols are implemented directly on Java sockets without framework networking abstractions. Ports are configurable via application properties or CLI arguments (e.g., `--app.ports.control=5010`) to support running multiple instances on one machine during testing.

## 1. Port Summary

| Port | Transport | Protocol Role | Threading Model |
| --- | --- | --- | --- |
| **5002** | UDP | Peer discovery, room advertisement, online status | Dedicated UDP listener + 2000 ms scheduled broadcaster |
| **5000** | TCP | Control plane, join requests, group chat, group files | Single Java NIO `Selector` thread + worker thread pool |
| **5001** | TCP | Private encrypted files & private text (Direct P2P) | JSSE `SSLServerSocket` + per-transfer worker threads |
| **8080** | TCP | Token-based HTTP file downloads & future browser gateway | Raw `ServerSocket` HTTP/1.1 handler pool |

---

## 2. UDP 5002 – Discovery & Online Status

- **Broadcast Interval:** Every **2000 ms** to the LAN broadcast address (`255.255.255.255` or subnet broadcast).
- **Offline Timeout:** A peer or room is marked **offline** if no packet is received for **8000 ms** (4 missed heartbeats).
- **Packet Payload (UTF-8 JSON, max 1024 bytes):**

```json
{
  "type": "BEACON",
  "userId": "u-104",
  "username": "alice",
  "controlPort": 5000,
  "tlsPort": 5001,
  "httpPort": 8080,
  "hostedRooms": [
    {
      "roomId": "r-99",
      "roomName": "Study Group",
      "memberCount": 4,
      "maxMembers": 20
    }
  ],
  "timestamp": 1764244200000
}
```

---

## 3. TCP 5000 – Control, Group Chat & Fast File Transfer (Java NIO)

### Framing Format
To handle partial TCP reads and multiple messages coalesced into a single read buffer, every message on TCP 5000 uses **length-prefixed framing**:

```text
+-------------------+-------------------+------------------------------+
| Length (4 bytes)  | Type (2 bytes)    | Payload (UTF-8 JSON / Bytes) |
| Big-Endian int32  | Big-Endian uint16 | (Length - 2) bytes           |
+-------------------+-------------------+------------------------------+
```

### Key Message Types

| Code | Name | Direction | Purpose |
| --- | --- | --- | --- |
| `0x01` | `JOIN_REQUEST` | User -> Host | Request to join by roomId or inviteCode |
| `0x02` | `JOIN_RESPONSE` | Host -> User | `ACCEPTED` (with 7-day history) or `REJECTED` |
| `0x03` | `CHAT_MSG` | Member <-> Host | Group text message |
| `0x04` | `FILE_META` | Member <-> Host | File header (name, size <= 25 MB, SHA-256) |
| `0x05` | `FILE_CHUNK` | Member <-> Host | Binary file chunk (e.g. 64 KB chunks) |
| `0x06` | `PEER_LOOKUP` | Member <-> Host | Request recipient's current IP and port 5001 |
| `0x07` | `MEMBER_CONTROL` | Host -> Room | Member removed, left, or room deleted |
| `0x08` | `OWNERSHIP_TRANSFER` | Host -> NewHost | Migrate 7-day history & hand over host role |
| `0x09` | `TOKEN_REQUEST` | Member <-> Host | Generate HTTP 8080 download token |

### Selector Threading Rule
- The single NIO `Selector` thread **only** reads/writes `ByteBuffer` frames and manages `SelectionKey` interest ops.
- All H2 database queries, BCrypt checks, and disk writes are dispatched to a fixed worker thread pool, which queues outbound `ByteBuffer` frames back to the selector via `selector.wakeup()`.

---

## 4. TCP 5001 – Private Encrypted Transfer (Direct P2P)

Used for **private files** (up to 25 MB) and **private text messages** directly between sender and recipient.

1. **Endpoint Resolution:** Room-member DMs use TCP 5000 `PEER_LOOKUP`; room-less Direct Chats/Discovery DMs use the recipient's online UDP 5002 presence beacon (`ip` and advertised `tlsPort`). The selected route does not fall back to the other.
2. **Transport Security and Identity:** JSSE `SSLContext` (TLS 1.3) establishes an encrypted channel directly to `recipientIP:5001`. First contact requires explicit approval of the peer certificate's SHA-256 fingerprint; later sessions compare against the stored pin. Presence and lookup responses are endpoint data, not identity proof.
3. **Payload Encryption:** Content is additionally sealed with **AES-256-GCM** (with a 12-byte random IV and 128-bit authentication tag).
4. **Integrity and History:** Private files are verified with SHA-256 before publication. Text conversation history is persisted locally on the sender and recipient devices, independently of the room host; private-file records in the Saved Area are separate. The transport ACK is sent before recipient history persistence completes, so it confirms transfer acceptance, not database durability.

---

## 5. HTTP 8080 – Download Links & Future Browser Gateway

A minimal, hand-written HTTP/1.1 server on `ServerSocket`:

- `GET /download?token=<uuid>`
  - Validates the token against H2 (`DownloadToken` table, checking expiry).
  - Streams the file from disk with `200 OK`, `Content-Type`, `Content-Length`, and `Content-Disposition: attachment; filename="..."`.
  - Returns `403 Forbidden` or `404 Not Found` if invalid/expired.
- **Future Browser Gateway:** Reuses port 8080 to serve static web assets and bridge browser clients into the room's TCP 5000 control plane.
