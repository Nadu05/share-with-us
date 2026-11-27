# Member 2 – NIO Control Plane, Framing & Group Chat (`TCP 5000`)

## 1. Scope Overview
Owns the **core TCP 5000 non-blocking server/client engine**, **length-prefixed message framing**, **room creation & join approval workflow**, and **group text messaging**.

## 2. Core Network Concept
- **Java NIO Single-Selector Event Loop (`Selector`, `ServerSocketChannel`, `SocketChannel`):**
  - Running one `Selector` thread to multiplex all `OP_ACCEPT`, `OP_READ`, and `OP_WRITE` events across up to 20 connected room members without thread-per-client overhead.
  - **Length-Prefixed Binary Framing:** Reading and writing `[4-byte int32 length][2-byte uint16 type][payload]` into `ByteBuffer`s to cleanly handle partial reads and coalesced TCP packets.
  - **Selector + Worker Pool Decoupling:** Offloading H2 database writes and membership checks to a fixed worker thread pool, then queuing outbound `ByteBuffer` frames and calling `selector.wakeup()`.

## 3. Frontend & Backend Boundaries

### Frontend (JavaFX)
- **Owns:**
  - `CreateRoomDialog.fxml` & `JoinByCodeDialog.fxml` — room creation and invite-code entry forms.
  - `JoinRequestsPanel.fxml` & `JoinRequestsController` — host view for Accept / Reject buttons on pending requests.
  - `GroupChatView.fxml` & `GroupChatController` — group text message feed, text input box, and Member List sidebar (Kick / Leave / Delete Room actions).
- **Plugs Into:** Member 5's `MainWindow`; embeds Member 1's `PresenceBadge` in the Member List and Member 3's file attachment cards in the chat feed.

### Backend (Network, Services & H2)
- **Owns:**
  - `NioControlServer` & `NioControlClient` — single-`Selector` TCP `5000` engine, length-prefixed framing, and worker pool dispatch.
  - `RoomService` — room lifecycle, invite codes, join approval, 20-member cap, member removal/leave, and `PEER_LOOKUP` (`0x06`).
  - `ChatService` — group text message validation and broadcast (`CHAT_MSG` `0x03`).
- **H2 / JPA Entities:** `Room`, `RoomMember`, `JoinRequest`, `Message` (group messages where `recipient_id = null`).

### Strict Boundary (Does NOT Own)
- Does **not** implement UDP `5002` discovery/heartbeats (Member 1).
- Does **not** implement chunked file transfers, SHA-256 checks, 7-day cleanup, or ownership history migration (Member 3).
- Does **not** handle private 1-to-1 chat or TCP `5001` TLS (Member 4).

## 4. Interface Contracts with Other Members
- **Provides to Member 1 (`UDP 5002`):** Callback/event when local user creates or deletes a room so UDP beacons advertise it.
- **Provides to Member 3 (`TCP 5000` File/Ownership):** Frame handler registration hooks for `0x04` (`FILE_META`), `0x05` (`FILE_CHUNK`), and `0x08` (`OWNERSHIP_TRANSFER`), plus `broadcastFrame(...)` and `sendToPeer(...)` methods on `NioControlServer`.
- **Provides to Member 4 (`TCP 5001`):** `0x06` (`PEER_LOOKUP`) handler returning the target member's current IP and `tlsPort` (`5001`).
- **Provides to Member 5 (`HTTP 8080`):** `0x09` (`TOKEN_REQUEST`) forwarding hook on the NIO channel.

## 5. Testing & Verification Checklist
- [ ] Connect 3+ clients to one host on TCP 5000 and verify only 1 `Selector` thread is active.
- [ ] Send rapid/large back-to-back messages to verify length-prefixed framing handles coalesced and split TCP reads.
- [ ] Verify rejected/removed/former users can send a new `JOIN_REQUEST` at any time.
- [ ] Verify 21st member join attempt is blocked by the 20-member room cap.
