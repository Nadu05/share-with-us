# Screen Flow & Wireframe Specifications

*Status: Initial Wireframe Spec (Guideline Only — No UI Implementation)*

## 1. Navigation Flow

```mermaid
flowchart LR
    Auth["1. AuthView\n(Login / Register)\nMember 5"] -->|"Authenticated"| Main["MainWindow Shell\n(Member 5)"]
    Main --> Discovery["2. DiscoveryView\n(UDP 5002 Rooms)\nMember 1"]
    Discovery -->|"Create / Join Accepted"| Group["3. GroupChatView\n(TCP 5000 Chat + Files)\nMembers 2 & 3"]
    Main --> Direct["Direct Chats member picker\n(online LAN peers)"]
    Direct -->|"Select peer; no room required"| Private["4. PrivateChatView\n(TCP 5001 P2P TLS)\nMember 4"]
    Discovery -->|"Start Direct Chat"| Private
    Group -->|"Member-list DM (PEER_LOOKUP)"| Private
    Main --> Saved["5. SavedAreaView\n(Local Snapshots + HTTP 8080)\nMember 5"]
    Group -->|"Host Transfer"| Transfer["TransferOwnershipDialog\n(Member 3)"]
```

---

## 2. Screen Wireframes

### Screen 1: Auth & Port Configuration (`AuthView.fxml` – Member 5)
- Centered card (`420px` wide) with **Username** (min 3 chars, case-insensitive) and **Password** (min 6 chars).
- Toggle between **Log In** and **Register**.
- Collapsible **"Network Ports"** footer showing `TCP 5000`, `TCP 5001`, `UDP 5002`, `HTTP 8080` for multi-instance localhost testing.

### Screen 2: LAN Room Discovery (`DiscoveryView.fxml` – Member 1)
- Header bar: `"Discovered Rooms (Wi-Fi / LAN)"`, **Join by Invite Code** button (Member 2), and **+ Create Room** button (Member 2).
- Search input to filter discovered rooms by name in real time.
- 2-column grid of Room Cards: online indicator dot, Room Name, Host Name + IP, Member Count (`4 / 20`), and **Request Join** button.

### Screen 3: Group Chat & File Sharing (`GroupChatView.fxml` – Members 2 & 3)
- **Header:** Room Name, Invite Code pill, Host badge, **Transfer Ownership & Leave** (Host only, Member 3), **Leave Room**, and **Delete Room** (Host only).
- **Center Feed:** Scrollable group messages (Member 2) + `GroupFileCard` attachments with SHA-256 badge, **Save** button, and **HTTP 8080 Link** button (Members 3 & 5).
- **Bottom Composer:** `Attach File (<= 25 MB)` button + message text field + `Send` button.
- **Right Sidebar:**
  - *Pending Join Requests* (Host only, Member 2): Requester name + `Accept` / `Reject`.
  - *Members (`x / 20`)*: Member 1's `PresenceBadge` + `Private DM` button (opens Member 4's `PrivateChatView`).

### Screen 4: Direct P2P Encrypted Chat (`PrivateChatView.fxml` – Member 4)
- **Header:** Recipient name, `Direct P2P • TLS 1.3 + AES-256-GCM` green badge, and peer `IP:5001`.
- **Center Feed:** Encrypted 1-to-1 messages and private file cards (`SHA-256 Verified`).
- **Bottom Composer:** `Send Encrypted File (<= 25 MB)` + text input + `Send P2P`.
- Room-member DMs resolve via TCP 5000 `PEER_LOOKUP`; room-less Direct Chats/Discovery DMs resolve the online peer's endpoint from UDP 5002 presence. Neither route proves identity; first contact requires fingerprint approval over TLS.
- Private text history is stored locally for the sender and recipient. Trust approval and inbound text persistence remain active for the authenticated session even when this view is closed.

### Screen 5: Saved Area & HTTP 8080 Gateway (`SavedAreaView.fxml` – Member 5)
- **Left / Top:** List of locally saved messages and file snapshots (independent of host's 7-day cleanup, no hard cap) with **Open** / **Remove** actions.
- **Modal / Panel for HTTP 8080 Links:** Displays generated `http://<host-ip>:8080/download?token=<uuid>` URL with **Copy Link** button and expiry status.
