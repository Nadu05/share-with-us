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
- **Intended local persistence:** private `Message` and `FileRecord` data belongs only on sender and recipient devices, never on the host. A production persistence workflow is not enabled yet.

### Strict Boundary (Does NOT Own)
- Does **not** send private messages or private files through the Room Host on TCP `5000` (direct P2P only).
- Does **not** handle group chat or group file transfers (Members 2 and 3).
- Does **not** handle password hashing/BCrypt or HTTP `8080` links (Member 5).

## 4. Interface Contracts with Other Members
- **Consumes from Member 1 (`UDP 5002`):** Checks whether the target recipient is currently online before initiating a direct transfer.
- **Consumes from Member 2 (`TCP 5000`):** Calls `PEER_LOOKUP` (`0x06`) to obtain the recipient's current LAN IP and `tlsPort` (`5001`).
- **Uses Member 5 Saved Area:** `SavedItemService.saveFile(...)` is the available local file handoff, but it is not reachable from an authorized production receive path yet.

## 5. Testing & Verification Checklist
- [ ] Send a private text message and private file between Member B and Member C; verify the Room Host (Device A) receives zero private payload bytes.
- [ ] Inspect traffic (or unit test) to confirm TLS handshake + AES-256-GCM encryption on port 5001.
- [ ] Verify SHA-256 validation succeeds for private files up to 25 MB and rejects tampered payloads.
- [ ] Verify private conversation history is visible only to sender and recipient.

---

## 6. Implementation Status & Integration Contracts (Member 4)

### Production-integrated
- `PrivateChatNetworkLifecycleListener` implements the existing authenticated `NetworkLifecycleListener` hook. It validates the authenticated `UserSession`, lazily obtains and starts the private TLS service after login, and stops it on sign-out. The `PrivateChatService` bean destroy method also stops the listener during application shutdown.
- `PrivateChatController` continues to use Member 1 presence for current online/offline and endpoint display, and uses `PeerLookupGateway` only when a concrete bean is supplied. Lookup runs off the JavaFX thread, stale results are discarded, and the endpoint is displayed only when it matches current online presence. Lookup does not open a TLS connection.
- The current `DiscoveryController` DM action stages the selected `PeerStatus` user ID/name through `PrivateChatRecipientSelection` and navigates to `DIRECT_CHATS`; the Private Chat view consumes that selection. Changing the recipient clears a previously selected file so it cannot appear associated with the new conversation.
- Application-facing service callbacks expose status summaries only; raw frames and ciphertext remain inside the transfer package. UI control updates are marshalled to the JavaFX Application Thread.
- The UI supports recipient/presence display and local file selection, replacement, and removal. It rejects unreadable/non-file selections and files over 25 MiB, and displays the selected name and measured size. Selection is display-only. Send P2P remains disabled, and no private text/file is reported as sent or delivered.
- The security badge distinguishes a pending, unverified peer from an open TLS channel; opening TLS does not change the presence endpoint shown for the selected recipient and does not claim peer identity verification.

### Implemented and tested primitives (not production transfer workflows)
- `PrivateTlsPeer` — TLS 1.3 listener/client primitives, handshake/connect timeouts, and socket cleanup. Raw connect/frame methods are package-scoped.
- `TlsKeyStoreManager` — self-signed PKCS12 credentials and key/certificate validation. This does not establish a peer identity.
- `CryptoHelper` and `PrivateTransferSession` — AES-256-GCM and SHA-256 primitives; the session still accepts a supplied key and no key exchange exists.
- `PrivateFileTransfer` — bounded-memory chunking, safe filename handling, outbound file preflight (local size/hash/snapshot checks), and inbound reassembly primitives with sequence, size, digest, no-overwrite, and temp cleanup checks.
- `PrivateChatService` — transport state, serialized writes, one active transfer per socket, timeout/disconnect cleanup, and fail-closed public payload APIs. Public send/decrypt/accept/complete methods throw until peer identity verification and session-key exchange are implemented. The package-scoped `*Unverified` methods are primitive/test seams, not production entry points.
- Private text is not persisted as sent/delivered content. The former zero-digest placeholder has been removed from the unverified text primitive; there is still no approved private message envelope or authenticated persistence workflow.

### Security and workflow blockers
- TLS 1.3 encrypts a channel but does **not** verify the peer's Share With Us identity. There is no approved certificate trust policy or mapping from certificate identity to authenticated user ID.
- No approved session-key exchange exists. `encryptedSessionKey` semantics are unspecified; no raw key is placed in that field.
- `PrivateFrameCodec` frame/envelope/chunk/ACK values are locally implemented proposals, not an approved TCP 5001 contract. ACK frames have no transfer ID/correlation field, so the current one-transfer-per-socket state model cannot correlate ACKs beyond that constraint.
- Automatic inbound receive is **not enabled**. TLS frames may be decoded and transport state observed, but there is no authorized session, decryption, reassembler creation, success ACK, publication, or Saved Area handoff in the production path.
- Automatic outbound sending is **not enabled**. The public service APIs fail closed; endpoint discovery is not identity proof and does not connect.
- `Message`/`MessageRepository` do not yet have an approved private-message lifecycle or delivered-state contract. No private message persistence is wired.

### Current branch integration boundaries
- **Member 1:** `PresenceService`/`PeerStatus` are integrated. Presence is availability only, never identity proof.
- **Member 2:** `PeerLookupGateway` and endpoint models exist in Member 4, but the concrete `RoomService`/`control` implementation is absent from this branch. No TCP 5000 lookup protocol is asserted here. The optional lookup path validates current presence before displaying an endpoint; Member 2 must merge/provide its concrete gateway and response contract before production lookup can be claimed.
- **Member 3:** No group-file or `FileRecord` integration was changed. Member 3's group-file functionality is not a dependency for the current private transfer scaffold.
- **Member 5:** `SavedItemService.saveFile(...)` is the actual Saved Area handoff API and is used only by the verified-file callback. Saved Area ownership is Member 5. Recipient selection is staged by the current `DiscoveryController` DM action and consumed by the Private Chat view; no shared navigation or MainWindow changes are needed.
- **Team Lead:** Must provide the peer certificate trust/identity mapping, session-key exchange and `encryptedSessionKey` semantics, and an approved versioned TCP 5001 frame/chunk/ACK contract before any private payload workflow can be enabled.

### Presentation demonstration
- From Discovery, use a peer's DM action to open Private Chat with that recipient selected.
- Demonstrate live presence and its current endpoint when available; the endpoint returns to unavailable when the peer is offline or no current presence exists.
- Attach an empty or ordinary file to show its name and size; replace or remove it, and show that unreadable items and files over 25 MiB are rejected.
- The badge deliberately remains `Security Pending • Identity Unverified`; Send P2P stays disabled. These steps demonstrate UI and validation only, not a private message or file transfer.

### Tests
Focused Member 4 command:
`mvn test "-Dtest=PrivateChatServiceTest,PrivateFileTransferTest,PrivateTransferSessionTest,PrivateTlsPeerTest,PrivateFrameCodecTest,PrivateFrameTest,CryptoHelperTest,TlsKeyStoreManagerTest,PrivateChatConfigTest,PrivateChatViewRegistrarTest,PrivateChatNetworkLifecycleListenerTest"`

At the latest implementation update, the focused suite passes 211 tests and `mvn clean test` passes 287 tests. This is primitive, lifecycle, UI-boundary, and fail-closed API coverage; it is not an end-to-end two-peer payload-transfer test.
