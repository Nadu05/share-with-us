# Share With Us (`share-with-us`) – Design Document

*Status: Finalized v1.0 (LAN Host-Based Architecture)*

## 1. Project Overview

A **JavaFX** desktop application for people on the **same Wi-Fi / LAN**. Any user can start a chat **room** on their own device and becomes its host. Other users on the network discover rooms automatically via UDP broadcast, request to join, and the host accepts or rejects them. Members exchange **messages and files** with the whole room or privately.

There is **no central server**: the host's device runs the room. The networking layer is written by hand in Java (NIO, UDP, JSSE TLS, raw HTTP); a browser client comes later through the HTTP 8080 gateway.

## 2. Finalized Design Decisions

| Topic | Decision |
| --- | --- |
| Client platform | **JavaFX** desktop app first (FXML/CSS); browser client later through the HTTP 8080 gateway |
| Network | Users on the same Wi-Fi / LAN (no internet required) |
| Topology | **Host-based**: the room creator's device hosts the room; multiple rooms can run simultaneously on different devices on the same LAN |
| Networking | Written manually in Java (`Selector`/NIO, `DatagramSocket`, JSSE, raw `ServerSocket` HTTP); no framework manages sockets |
| Spring Boot | Only for local database and security helpers (Spring Data JPA, BCrypt password hashing), never for networking |
| Database | **H2 embedded** (file mode): local user accounts & Saved area on each device; room metadata, members, and 7-day history on the host |
| Peer discovery & presence | **UDP 5002** broadcast every **2000 ms**; a peer/room is marked offline after **8000 ms** of silence |
| Control, chat & fast transfer | **TCP 5000**, Java NIO with **one Selector thread** and a worker thread pool for DB/disk I/O |
| Private encrypted transfer | **TCP 5001**, **Direct P2P** to recipient's IP:5001 using JSSE TLS + AES/GCM + SHA-256 check (host only provides peer IP/port and cannot read private items) |
| File links & gateway | **HTTP 8080**, token-based download links; also the base of the future browser gateway |
| Credential rules | Username at least 3 characters (**case-insensitive**, e.g. `Sam == sam`), password at least 6 characters; passwords stored hashed with BCrypt |
| Online status | Driven by UDP 5002 heartbeats: online while heartbeats arrive, offline after 8000 ms timeout |
| Room discovery & size | Rooms discovered automatically on LAN or joined via invite code; **capped at 20 members per room** |
| Join requests | Anyone, including rejected, removed, or former members, can send a new join request at any time |
| History retention | Last **7 days** kept on the host; older group messages and file records are deleted automatically |
| Permanent saving | Users save items locally to their **Saved area** or download them; **no hard storage limit** (bounded only by local disk space) |
| File uploads | **25 MB** max per file, any file type, verified with **SHA-256** after transfer |
| Host disconnect & ownership | Room **pauses** when the host disconnects; **ownership transfer** copies the recent 7-day history to the new host before the old host leaves |
| Port configurability | All 4 ports (5000, 5001, 5002, 8080) are configurable via properties/CLI flags so multiple instances can be tested on one machine |

> **Module Alignment:** Because this is a network programming module, the design favours **visible, hand-built networking** over framework convenience. Every protocol is implemented directly on Java sockets, with Spring Boot kept strictly away from the network path.

## 3. User Roles

- **Guest** – not logged in; can only register or log in locally.
- **User** – logged in; can create rooms, browse discovered rooms, and send join requests.
- **Room Host (Owner)** – the user who created a room (or received ownership); their device runs the room, stores its 7-day history, and accepts/rejects join requests.
- **Room Member** – a user whose join request was accepted; can send group/private messages and files, and generate HTTP download links.

## 4. Functional Requirements

### 4.1 Account Management
- **FR-1:** A user can register a local account with a case-insensitive username (at least 3 characters) and a password (at least 6 characters).
- **FR-2:** A user can log in and log out.
- **FR-3:** Passwords are stored hashed with BCrypt, never in plain text.

### 4.2 Rooms and Joining
- **FR-4:** A logged-in user can create a room; their device starts hosting it, generating a room name and unique invite code.
- **FR-5:** Rooms on the same LAN appear automatically in the room list via UDP 5002 discovery; a user can also join by entering an invite code.
- **FR-6:** A user can search discovered rooms by name and send a join request over TCP 5000.
- **FR-7:** The host sees pending requests and can **accept** or **reject** each one (enforcing the 20-member room cap).
- **FR-8:** Anyone, including rejected, removed, or former members, can send a new join request at any time.

### 4.3 Communication
- **FR-9:** A member can send a text message to the whole room (TCP 5000).
- **FR-10:** A member can send a file (up to 25 MB, any type) to the whole room (TCP 5000, SHA-256 verified).
- **FR-11:** A member can send a file privately to one other member directly via **TCP 5001** (TLS + AES/GCM + SHA-256).
- **FR-12:** A member can send a private text message to one other member directly via **TCP 5001** (encrypted), either from a room member list or from room-less Direct Chats/Discovery.
- **FR-13:** A member can create a temporary **HTTP 8080** token-based download link for a file so it can be fetched from any browser on the same LAN.

### 4.4 History and Saving
- **FR-14:** Group messages and group file records older than 7 days are deleted automatically from the host. Items a user saved locally are kept.
- **FR-15:** A user can save any message or file they can see into a local Saved area (no hard limit beyond local disk space) or download it.
- Private text conversation history is stored locally on the sender and recipient devices, not by the room host. This history is separate from private-file entries in the Saved Area.

### 4.5 Membership Control & Host Lifecycle
- **FR-16:** A member can leave a room.
- **FR-17:** The host can remove a member from the room.
- **FR-18:** The host can delete the room, stopping hosting and removing its members, messages, and files.
- **FR-19:** If the host disconnects unexpectedly, the room pauses until the host returns. To leave permanently, the owner must **transfer ownership** to another online member (which migrates the 7-day history to the new host) and then leave.

### 4.6 Online Status
- **FR-20:** Members can see which other members are online or offline.
- **FR-21:** A user is shown as online while their UDP 5002 heartbeat arrives (every 2000 ms), and offline after 8000 ms without one.

## 5. Non-Functional Requirements

- **Zero Internet / Zero Central Server:** Operates entirely on a local Wi-Fi / LAN.
- **Confidentiality:** Only room members can read room messages/files; private items travel directly P2P over TCP 5001 so even the room host cannot read them.
- **Integrity & Bounds:** Files are capped at 25 MB and verified with SHA-256 after transfer.
- **Non-Blocking I/O:** One NIO `Selector` thread serves all TCP 5000 control and group connections; slow work (H2 database, disk I/O) runs on a worker thread pool so the selector never blocks.
- **Framing:** Length-prefixed framing on TCP 5000 handles partial reads and coalesced packets cleanly.
- **Testability:** All four ports are configurable so multiple client/host instances can run on a single machine.

## 6. High-Level Architecture

See [ARCHITECTURE.md](ARCHITECTURE.md) for full topology, internal node architecture, and sequence diagrams.

- **UI Layer:** JavaFX desktop client (FXML controllers, observable state, background task bindings).
- **Application Services:** AuthService, RoomService, ChatService, FileService, PresenceService, SavedItemService.
- **Hand-Built Networking Layer:**
  - `DiscoveryService` (UDP 5002)
  - `NioControlServer` & `NioClient` (TCP 5000, single `Selector` + worker pool)
  - `PrivateTlsPeer` (TCP 5001, JSSE TLS + AES/GCM)
  - `HttpGatewayServer` (HTTP 8080, raw `ServerSocket` HTTP/1.1)
- **Local Persistence (Spring Boot Helpers):** Spring Data JPA + H2 embedded database + BCryptPasswordEncoder + local file storage directory.

## 7. Data Model (H2 Embedded)

Stored locally on each device (with Room/Member/JoinRequest/Group Message data residing on the Room Host, and User/SavedItem data residing on each user's own device):

- **User:** `id`, `username_normalized` (unique, lowercase), `display_name`, `password_hash` (BCrypt), `created_at`
- **Room:** `id`, `name`, `invite_code` (unique), `host_user_id`, `host_ip`, `control_port` (5000), `max_members` (20), `created_at`
- **RoomMember:** `id`, `room_id`, `user_id`, `username`, `last_known_ip`, `tls_port` (5001), `joined_at`
- **JoinRequest:** `id`, `room_id`, `requester_user_id`, `requester_username`, `status` (`PENDING` / `ACCEPTED` / `REJECTED`), `requested_at`, `decided_at`
- **Message:** `id`, `room_id`, `sender_id`, `recipient_id` (`null` = group message), `content`, `sent_at`
- **FileRecord:** `id`, `room_id`, `sender_id`, `recipient_id` (`null` = group file), `original_name`, `stored_path`, `size_bytes`, `sha256_hash`, `content_type`, `uploaded_at`
- **DownloadToken:** `token` (UUID), `file_id`, `expires_at`, `created_by_user_id`
- **SavedItem:** `id`, `user_id`, `type` (`MESSAGE` / `FILE`), `snapshot_content_or_path`, `original_name`, `saved_at` (independent snapshot so host 7-day cleanup never deletes saved items)

## 8. Security & Integrity

- **Local Auth:** BCrypt password hashing; case-insensitive username lookup (`username.toLowerCase(Locale.ROOT)`).
- **Room Membership Enforcement:** Host verifies sender membership before broadcasting any group message or file on TCP 5000; only the host can accept/reject requests, remove members, transfer ownership, or delete the room.
- **Direct P2P Privacy (TCP 5001):** Private text and private files are sent directly from sender to recipient over JSSE TLS with an additional AES-256-GCM layer and SHA-256 checksum verification. The room host only supplies the recipient's current LAN IP and port 5001.
- **HTTP 8080 Tokens:** Download links use cryptographically random single-use or short-lived tokens; requests without a valid token receive `403 Forbidden`.
- **File Safety:** 25 MB limit enforced before transfer begins; files are stored under generated UUID filenames on disk (preserving `original_name` only in H2 metadata).

## 9. Build Plan

1. **Core & Persistence:** Set up JavaFX + Spring Boot helper context (H2, JPA, BCrypt) and local user registration/login.
2. **UDP 5002 Discovery:** Implement `DiscoveryService` (2000 ms broadcast, 8000 ms timeout) for room announcements and member online/offline status.
3. **TCP 5000 NIO Engine:** Build the single-Selector `NioControlServer` + worker pool + length-prefixed framing for join requests, room membership, and group text chat.
4. **Group File Transfer (TCP 5000):** Add chunked file transfer (25 MB cap) with SHA-256 verification and host 7-day retention cleanup job.
5. **Private Encrypted P2P (TCP 5001):** Build `PrivateTlsPeer` using JSSE TLS + AES/GCM + SHA-256 for direct private text and private files.
6. **HTTP 8080 Gateway:** Implement raw HTTP/1.1 token-based file downloads (`GET /download?token=...`).
7. **Ownership Transfer & Saved Area:** Implement host pause/resume, ownership transfer with 7-day history migration, and local Saved area snapshots.
8. **Multi-Instance Testing & Polish:** Verify multi-node LAN behavior with configurable ports on localhost and across Wi-Fi devices.

## 10. Team Workload Matrix (5 Members)

Each member owns at least one core hand-built networking concept alongside its corresponding JavaFX views and H2 entities:

| Member | Core Network Concept | Port / Protocol | Scope Document |
| --- | --- | --- | --- |
| **Member 1** | UDP Broadcast (`DatagramSocket`) & 8000 ms Timeout State Machine | `UDP 5002` | [MEMBER_1_DISCOVERY.md](members/MEMBER_1_DISCOVERY.md) |
| **Member 2** | Java NIO Single-Selector Loop & Length-Prefixed Framing | `TCP 5000` | [MEMBER_2_NIO_CHAT.md](members/MEMBER_2_NIO_CHAT.md) |
| **Member 3** | Chunked Streaming Protocol, SHA-256 & Ownership State Migration | `TCP 5000` | [MEMBER_3_FILE_OWNERSHIP.md](members/MEMBER_3_FILE_OWNERSHIP.md) |
| **Member 4** | Direct P2P JSSE TLS 1.3 + AES-256-GCM Encrypted Transfer | `TCP 5001` | [MEMBER_4_PRIVATE_TLS.md](members/MEMBER_4_PRIVATE_TLS.md) |
| **Member 5** | Raw `ServerSocket` HTTP/1.1 Token Gateway + BCrypt Auth & Saved Area | `HTTP 8080` | [MEMBER_5_HTTP_AUTH.md](members/MEMBER_5_HTTP_AUTH.md) |
