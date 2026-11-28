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
- `PrivateChatService` — transport orchestration: one reader per socket, serialized writes, one transfer per connection, exactly-once ACK completion, 25 MB FILE-only limit.
- `PrivateChatView`/`Controller`/`Registrar`/`PrivateChatConfig` — dark-theme UI per design tokens, lazy Spring beans, prototype controller, `DIRECT_CHATS` shell registration, honest status text, Send P2P disabled.

### Security assumptions & limitations
- TLS encrypts the channel but does **not** verify peer identity — the self-signed certificate trust policy is an unresolved team decision. UI states this explicitly.
- `encryptedSessionKey` wire semantics are unspecified; production code never places raw key bytes in it. No session-key exchange exists yet — real message/file sending is disabled.
- `PrivateFrameCodec` wire format is locally proposed, not team-approved.
- Byte counts reported on completion are encrypted payload bytes, not plaintext.

### Contracts required from other members
- **Member 2:** `PEER_LOOKUP` (`0x06`) client API — request/response encoding, response type code, Java interface — to replace the manual host/port test connect.
- **Member 3:** persistence API for verified private files (destination selection, `FileRecord` metadata, sender/recipient association, SHA-256 propagation, duplicate-name policy, Saved Area notification event).
- **Member 5:** recipient-selection contract — a way to pass the chosen peer identity into `DIRECT_CHATS` (current `ShellHost.navigateTo` carries no payload). `SessionProvider`/`UserSession` is consumed for local sender identity only.
- **Team lead:** session-key exchange mechanism, peer certificate trust/identity policy, private message envelope format, chunk-size approval.

### Running Member 4 tests independently
`mvn test -Dtest='PrivateChatServiceTest,PrivateFileTransferTest,PrivateTransferSessionTest,PrivateTlsPeerTest,PrivateFrameCodecTest,PrivateFrameTest,CryptoHelperTest,TlsKeyStoreManagerTest,PrivateChatConfigTest,PrivateChatViewRegistrarTest'`

### PEER_LOOKUP integration boundary (added)
- Member 2 audit (branch `origin/member-2/nio-chat`, commit `51cd3ed`): only Stage 1 exists — `FrameCodec`, `FrameHandler`, `NioControlClient`, `NioControlServer`, `PeerSession`. **No PEER_LOOKUP (`0x06`) handler, no `PEER_INFO` response type, no lookup API.** Member 2 work is not on this branch.
- Member 4 boundary created: `com.sharewithus.transfer.PeerLookupGateway` (`CompletableFuture<PeerEndpoint> lookup(String userId)`) + `PeerEndpoint(host, tlsPort)` record.
- `PrivateChatController.handleConnect` prefers the gateway when a `PeerLookupGateway` bean AND a selected recipient exist; otherwise falls back to manual host/port. Lookup results are validated (`isPlausible`), stale responses discarded via `lookupGeneration`, and the returned endpoint is treated as unverified addressing data only — TLS identity remains unverified.
- Required from Member 2: request/response encoding for `0x06`, response message type, error semantics (unknown/offline), Java client API — then a `PeerLookupGateway` bean can be provided (e.g. in Member 4 config or Member 2's own wiring, per team decision).
