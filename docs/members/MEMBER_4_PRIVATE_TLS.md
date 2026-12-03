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

