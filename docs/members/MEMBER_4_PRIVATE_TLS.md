# Member 4 – Direct P2P Private Encrypted Transfer (`TCP 5001`)

## 1. Scope Overview
Owns **private text messages and private file transfers (up to 25 MB)** sent **directly peer-to-peer** between sender and recipient on TCP 5001, ensuring the room host cannot read private content.

## 2. Core Network Concept
- **Direct P2P TLS (`JSSE` `SSLContext` / `SSLServerSocket` / `SSLSocket`) + `AES-256-GCM`:**
  - Opening direct peer-to-peer TCP connections to `recipientIP:5001` (configurable port) after resolving the peer's address through the source associated with the entry point: room-member DMs use `PEER_LOOKUP` (`0x06`) on TCP 5000; room-less Direct Chats/Discovery DMs use the peer's advertised `tlsPort` from `PresenceService` (UDP `5002`). These routes do not silently fall back to each other.
  - Performing a **JSSE TLS 1.3** handshake on `TCP 5001` and sealing payloads with **AES-256-GCM** (12-byte random IV + 128-bit auth tag).
  - Asking the user to approve a first-seen (or changed) peer certificate fingerprint before pinning it; subsequent connections reuse the pin.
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
  - `PrivateChatService` — direct private text and private file transfer orchestration.
  - `PrivateChatEventCoordinator` — keeps peer-trust approval and incoming private-text persistence active for the authenticated session even when the conversation view is closed.
- **Local persistence:** private text history is persisted per conversation on the sender and recipient devices, never through the room host. Received private files are handed to the local Saved Area while the Private Chat view is observing the receive event; file history and text history are distinct. The current transport ACK precedes recipient history persistence, so an ACK confirms the transfer but not successful database durability; a persistence failure is reported separately on the recipient.

### Strict Boundary (Does NOT Own)
- Does **not** send private messages or private files through the Room Host on TCP `5000` (direct P2P only).
- Does **not** handle group chat or group file transfers (Members 2 and 3).
- Does **not** handle password hashing/BCrypt or HTTP `8080` links (Member 5).

## 4. Interface Contracts with Other Members
- **Consumes from Member 1 (`UDP 5002`):** Room-less Direct Chats/Discovery DMs use an online peer beacon's `ip`/`tlsPort` as endpoint data. Presence is not identity proof; TLS certificate pinning remains the identity check.
- **Consumes from Member 2 (`TCP 5000`):** Room-member DMs resolve the recipient through `PEER_LOOKUP` (`0x06`), even if presence also has an endpoint.
- **Uses Member 5 Saved Area:** `SavedItemService.saveFile(...)` stores received private files locally. It is not the private text-history store.

## 5. Testing & Verification Checklist
- [ ] Send a private text message and private file between Member B and Member C; verify the Room Host (Device A) receives zero private payload bytes.
- [ ] Inspect traffic (or unit test) to confirm TLS handshake + AES-256-GCM encryption on port 5001.
- [ ] Verify SHA-256 validation succeeds for private files up to 25 MB and rejects tampered payloads.
- [ ] Verify room-member DMs use `PEER_LOOKUP` and room-less DMs use presence without requiring a room.
- [ ] Verify text conversation history persists on the sender and recipient devices, including inbound messages received while the chat view is closed.
- [ ] Verify first-contact trust prompts are available independently of whether a chat view is open and that accepted fingerprints stay pinned.

