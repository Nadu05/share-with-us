# Member 4 – Direct P2P Private Encrypted Transfer (`TCP 5001`)

## 1. Scope Overview
Owns **private text messages and private file transfers (up to 25 MB)** sent **directly peer-to-peer** between sender and recipient on TCP 5001, ensuring the room host cannot read private content.

## 2. Core Network Concept
- **Direct P2P TLS (`JSSE` `SSLContext` / `SSLServerSocket` / `SSLSocket`) + `AES-256-GCM`:**
  - Opening direct peer-to-peer TCP connections to `recipientIP:5001` (configurable port) after resolving the peer's address via `PEER_LOOKUP` (`0x06`) on TCP 5000.
  - Performing a **JSSE TLS 1.3** handshake on `TCP 5001` and sealing payloads with **AES-256-GCM** (12-byte random IV + 128-bit auth tag).
  - Computing and verifying **SHA-256** checksums on private files and sending an encrypted `TRANSFER_ACK`.

## 3. Frontend & Backend Boundaries

### Frontend (JavaFX)
- **Owns:**
  - `PrivateChatView.fxml` & `PrivateChatController` — 1-to-1 direct message window/tab, encrypted text input, private file picker (<= 25 MB), and TLS/SHA-256 verification badge.
- **Plugs Into:** Member 5's `MainWindow` and is launched by clicking a member in Member 2's Member List sidebar.

### Backend (Network, Services & H2)
- **Owns:**
  - `PrivateTlsPeer` — TCP `5001` `SSLServerSocket` listener and outbound `SSLSocket` direct P2P client.
  - `CryptoHelper` — JSSE `SSLContext` keystore setup, `AES-256-GCM` encryption/decryption (12-byte IV + 128-bit tag), and SHA-256 digest verification.
  - `PrivateChatService` — direct private text and private file transfer orchestration via `PEER_LOOKUP` (`0x06`).
- **H2 / JPA Entities:** `Message` and `FileRecord` rows where `recipient_id != null` (stored strictly on sender and recipient devices, never on the host).

### Strict Boundary (Does NOT Own)
- Does **not** send private messages or private files through the Room Host on TCP `5000` (direct P2P only).
- Does **not** handle group chat or group file transfers (Members 2 and 3).
- Does **not** handle password hashing/BCrypt or HTTP `8080` links (Member 5).

## 4. Interface Contracts with Other Members
- **Consumes from Member 1 (`UDP 5002`):** Checks whether the target recipient is currently online before initiating a direct transfer.
- **Consumes from Member 2 (`TCP 5000`):** Calls `PEER_LOOKUP` (`0x06`) to obtain the recipient's current LAN IP and `tlsPort` (`5001`).
- **Provides to Member 5 (`HTTP 8080` & Saved Area):** Local `FileRecord` references for private files so the recipient/sender can save them to their Saved area.

## 5. Testing & Verification Checklist
- [ ] Send a private text message and private file between Member B and Member C; verify the Room Host (Device A) receives zero private payload bytes.
- [ ] Inspect traffic (or unit test) to confirm TLS handshake + AES-256-GCM encryption on port 5001.
- [ ] Verify SHA-256 validation succeeds for private files up to 25 MB and rejects tampered payloads.
- [ ] Verify private conversation history is visible only to sender and recipient.

---

## 6. Implementation Status & Integration Contracts (Member 4)

### Implemented (independently verified, 203+ automated tests)
- `PrivateTlsPeer` — TLS 1.3 listener/client on TCP 5001, handshake timeouts, safe socket lifecycle.
- `TlsKeyStoreManager` — in-process PKCS12 (RSA-2048 self-signed), env/sysprop password resolution, atomic no-overwrite publish, alias/key/cert validation.
- `CryptoHelper` — AES-256-GCM (fresh 12-byte IV per payload, 128-bit tag), SHA-256 helpers.
- `PrivateTransferSession` — per-connection payload crypto; accepts a caller-supplied `SecretKey` (key exchange is NOT implemented).
- `PrivateFileTransfer` — bounded-memory chunking (48 KB internal), filename sanitization, `Reassembler` with sequence/size/SHA-256-before-publish/no-overwrite/temp-cleanup.
- `PrivateChatService` — transport state: serialized writes, one transfer per connection, 25 MB FILE-only limit, and accepted-socket lifecycle cleanup on close, malformed frames, and timeout.
- `PrivateChatView`/`Controller`/`Registrar`/`PrivateChatConfig` — dark-theme UI per design tokens, lazy Spring beans, prototype controller, `DIRECT_CHATS` shell registration, honest status text, Send P2P disabled.

### Security assumptions & limitations
- TLS encrypts the channel but does **not** verify peer identity — the self-signed certificate trust policy is an unresolved team decision. UI states this explicitly.
- `encryptedSessionKey` wire semantics are unspecified; production code never places raw key bytes in it. No session-key exchange exists yet — real message/file sending is disabled.
- `PrivateFrameCodec` wire format is locally proposed, not team-approved.
- Byte counts reported on completion are encrypted payload bytes, not plaintext.

### Inbound receive lifecycle status
- `PrivateTlsPeer` reports accepted TLS socket open/close events to `PrivateChatService`. The service registers per-socket state, decodes frames with `PrivateFrameCodec`, validates transfer direction, sequence, and the configured 25 MiB limit, and removes state when the connection closes or a read times out. Malformed frames close the socket; no file is published from those events.
- Application-level inbound file receive is **not enabled**. A TLS handshake only encrypts the channel; it does not authorize the sender. The current code has no verified peer-identity contract and no session-key exchange/provider to create a `PrivateTransferSession`. Therefore production code must not create a reassembler, decrypt chunks, send a success ACK, or invoke the Saved Area handoff for an inbound transfer yet.
- `PrivateChatService.completeInboundFile(...)` remains a verified-completion primitive for a future authorized coordinator. It checks metadata against the active `TRANSFER_INIT`, then delegates byte-count/SHA-256 verification and safe publication to `PrivateFileTransfer.Reassembler`. Only after publication and a successful ACK does it notify `onPrivateFileReceived`; the controller uses Member 3's `SavedItemService.saveFile(...)` with an authenticated local user and an unverified-peer label.
- The receive coordinator still requires two approved prerequisites: peer identity verification and session-key establishment. Once supplied, it must own one reassembler per authorized FILE transfer and abort it on disconnect, timeout, malformed frames, or verification failure; the accepted-socket lifecycle callbacks provide the cleanup boundary. Until then, only transport lifecycle/state cleanup is active.

### Contracts required from other members
- **Member 2:** `PEER_LOOKUP` (`0x06`) client API — request/response encoding, response type code, Java interface — to replace the manual host/port test connect.
- **Member 3:** integrated through `SavedItemService.saveFile(...)` and `SavedItem` for user-scoped, deduplicated Saved Area snapshots. No new `FileRecord` write path is introduced by this inbound lifecycle scaffold.
- **Member 5:** recipient-selection contract — a way to pass the chosen peer identity into `DIRECT_CHATS` (current `ShellHost.navigateTo` carries no payload). `SessionProvider`/`UserSession` is consumed for local sender identity only.
- **Team lead:** session-key exchange mechanism, peer certificate trust/identity policy, private message envelope format, chunk-size approval.

### Running Member 4 tests independently
`mvn test -Dtest='PrivateChatServiceTest,PrivateFileTransferTest,PrivateTransferSessionTest,PrivateTlsPeerTest,PrivateFrameCodecTest,PrivateFrameTest,CryptoHelperTest,TlsKeyStoreManagerTest,PrivateChatConfigTest,PrivateChatViewRegistrarTest'`

### PEER_LOOKUP integration boundary (added)
- Member 2 implementation (branch `origin/member-2/nio-chat`, commit `f9f5939`) provides `com.sharewithus.control.RoomService`, a Spring `@Service`/`@Primary` that implements `PeerLookupGateway`. It uses `NioControlClient` and `ControlPayloads.PeerLookupPayload`; no separate `PEER_INFO` message type is used.
- The request and response both use `MessageType.PEER_LOOKUP` (`0x06`) with the existing TCP 5000 frame `[4-byte big-endian body length][2-byte type][UTF-8 JSON]`. Request JSON fields are `correlationId`, `roomId`, `requesterUserId`, and `targetUserId`. Response JSON uses `correlationId`, `roomId`, `targetUserId`, `found`, `targetIp`, `targetTlsPort`, and `error`; `found` distinguishes endpoint-found from lookup-failed.
- Member 4's `PrivateChatController` invokes the gateway off the JavaFX thread, applies a five-second timeout, rejects malformed IP/port results, and discards results for a prior recipient. It uses an endpoint only when the current Member 1 presence is online and its IP/TLS port match the lookup result. Missing presence, offline presence, or a mismatch fails closed and clears the displayed endpoint. The endpoint remains addressing data only; TLS identity and session-key exchange are still unresolved, and Send P2P stays disabled.
- Contract limitations requiring Member 2 changes (without changing the agreed wire format): the host can return a stored `lastKnownIp`/TLS port for a member whose presence is offline, and the client can fall back to cached endpoints after a control-client send failure. The client correlates a response by `correlationId`, but does not check the echoed `roomId` or `targetUserId` against the request; the server does not validate `requesterUserId` against the connected `PeerSession`. Offline is not distinct from not-found, and server unavailability can collapse into the generic endpoint-not-found failure. Member 2 must retain request metadata by correlation ID, validate all echoed IDs, authenticate the requester from the session rather than trusting its payload field, and define explicit offline/transport-failure semantics before cached endpoints can be treated as current.
