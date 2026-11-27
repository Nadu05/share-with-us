# Member 4 – Direct P2P Private Encrypted Transfer (`TCP 5001`)

## 1. Scope Overview
Owns **private text messages and private file transfers (up to 25 MB)** sent **directly peer-to-peer** between sender and recipient on TCP 5001, ensuring the room host cannot read private content.

## 2. Core Network Concept
- **Direct P2P TLS (`JSSE` `SSLContext` / `SSLServerSocket` / `SSLSocket`) + `AES-256-GCM`:**
  - Opening direct peer-to-peer TCP connections to `recipientIP:5001` (configurable port) after resolving the peer's address via `PEER_LOOKUP` (`0x06`) on TCP 5000.
  - Performing a **JSSE TLS 1.3** handshake on `TCP 5001` and sealing payloads with **AES-256-GCM** (12-byte random IV + 128-bit auth tag).
  - Computing and verifying **SHA-256** checksums on private files and sending an encrypted `TRANSFER_ACK`.

## 3. Responsibilities (JavaFX, Services & Data)
- **`PrivateTlsPeer`:** Runs the `SSLServerSocket` listener on port `5001` and initiates outbound `SSLSocket` connections for private text and private files.
- **`CryptoHelper`:** Manages self-signed/local X.509 keystores for JSSE TLS and AES-256-GCM encryption/decryption + SHA-256 digesting.
- **`PrivateChatService`:** Sends/receives direct private messages and private files (<= 25 MB) and persists them locally on sender/recipient devices only.
- **JavaFX UI Tasks:**
  - Direct Message (1-to-1) conversation view triggered from the room member list.
  - Private file attachment picker and encryption/integrity status badge.
- **H2 / JPA Entities:** Local `Message` and `FileRecord` rows where `recipient_id != null` (stored only on sender and recipient devices, never on the host).

## 4. Interface Contracts with Other Members
- **Consumes from Member 1 (`UDP 5002`):** Checks whether the target recipient is currently online before initiating a direct transfer.
- **Consumes from Member 2 (`TCP 5000`):** Calls `PEER_LOOKUP` (`0x06`) to obtain the recipient's current LAN IP and `tlsPort` (`5001`).
- **Provides to Member 5 (`HTTP 8080` & Saved Area):** Local `FileRecord` references for private files so the recipient/sender can save them to their Saved area.

## 5. Testing & Verification Checklist
- [ ] Send a private text message and private file between Member B and Member C; verify the Room Host (Device A) receives zero private payload bytes.
- [ ] Inspect traffic (or unit test) to confirm TLS handshake + AES-256-GCM encryption on port 5001.
- [ ] Verify SHA-256 validation succeeds for private files up to 25 MB and rejects tampered payloads.
- [ ] Verify private conversation history is visible only to sender and recipient.
