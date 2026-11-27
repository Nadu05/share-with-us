# Share With Us – UI Design Guidelines (JavaFX 21)

*Status: Initial UI Design System (Guideline Only — No UI Implementation)*

This document defines the shared **design tokens, layout grid, component specifications, and FXML ownership boundaries** for all 5 team members building the JavaFX desktop interface for **Share With Us (`share-with-us`)**.

---

## 1. Design Tokens (JavaFX CSS Reference)

All views must use a shared stylesheet (`styles/theme.css` when implemented by Member 5) referencing these exact tokens so all 5 members' screens look unified.

### 1.1 Color Palette

| Token | Hex | Usage |
| --- | --- | --- |
| `--bg-app` | `#0F172A` | Main application window background |
| `--bg-surface` | `#1E293B` | Cards, sidebars, chat panels, dialogs |
| `--bg-elevated` | `#334155` | Hover states, input fields, attachment cards |
| `--border-subtle` | `#334155` | Panel dividers, card outlines (`1px`) |
| `--text-primary` | `#F8FAFC` | Primary headings, chat text, labels |
| `--text-secondary` | `#94A3B8` | Timestamps, IP/port metadata, helper text |
| `--accent-primary` | `#3B82F6` | Primary buttons (Send, Create Room, Log In) |
| `--accent-hover` | `#2563EB` | Primary button hover state |
| `--status-online` | `#22C55E` | Online dot (UDP `5002` active), SHA-256 / TLS verified |
| `--status-offline` | `#64748B` | Offline dot (> 8000 ms without heartbeat) |
| `--status-warning` | `#F59E0B` | Host paused banner, Ownership Transfer warning |
| `--status-danger` | `#EF4444` | Reject, Remove Member, Delete Room, validation errors |

### 1.2 Typography & Scale

- **Primary UI Font:** System sans-serif (`Inter`, `Segoe UI`, or JavaFX `System`), crisp anti-aliased.
- **Monospace Font:** `JetBrains Mono`, `Consolas`, or `Monospace` for IP addresses, port numbers, invite codes, SHA-256 hashes, and HTTP `8080` URLs.

| Role | Size | Weight |
| --- | --- | --- |
| Window / Screen Title | `18px` | SemiBold (`600`) |
| Section / Card Header | `15px` | SemiBold (`600`) |
| Body / Chat Message | `13px` | Regular (`400`) |
| Metadata / Timestamps / Badges | `11px` | Medium (`500`) |

### 1.3 Spacing, Sizing & Radii

- **Base Grid:** `4px` / `8px` multiples (`4px`, `8px`, `12px`, `16px`, `24px`).
- **Minimum Window Size:** `1024 x 680` (default `1120 x 720`).
- **Border Radius:** `6px` for buttons/inputs, `10px` for cards/message bubbles, `999px` for status pills and online dots (`8px x 8px`).

---

## 2. Application Shell & Layout Grid

Member 5 owns the outer `MainWindow.fxml` shell. Every other member builds their view as a self-contained FXML partial mounted inside the shell:

```text
+-----------------------------------------------------------------------+
| Top Bar (48px): App Title | Logged-in User | Port Badges | Saved Tab  |
+------------------+-----------------------------------+----------------+
| Left Nav (220px) | Main Content Area (Fluid)         | Right Panel    |
| - LAN Discovery  |                                   | (240px, opt.)  |
| - Active Rooms   | (Mounted Member View:             | - Join Reqs    |
| - Direct Chats   |  Discovery / Group Chat /         | - Member List  |
| - Saved Area     |  Private TLS Chat / Saved Area)   |   + Presence   |
+------------------+-----------------------------------+----------------+
```

---

## 3. Core Component Specifications

1. **PresenceBadge (Member 1):** `8px` circle (`--status-online` or `--status-offline`) + `"Online"` / `"Offline"` label.
2. **Room Discovery Card (Member 1):** Room name, Host username + IP:Port (`192.168.1.14:5000`), member cap pill (`4 / 20`), and `"Request Join"` button.
3. **Chat Message Bubble (Members 2 & 4):** Sender name + timestamp (`11px`), body text (`13px`), optional `"Save"` action on hover. Private bubbles (Member 4) include a subtle green lock badge (`TLS 1.3 + AES-256-GCM`).
4. **File Attachment Card (Members 3 & 4):** File icon, original filename, size (`<= 25 MB`), progress bar during chunked transfer, SHA-256 verification pill, `"Save"` button (Member 5), and `"HTTP 8080 Link"` button (Member 5).
5. **Action Buttons:**
   - **Primary:** `--accent-primary` fill, white text, `32px` height.
   - **Secondary:** transparent fill, `1px` `--border-subtle` outline.
   - **Danger:** `--status-danger` text or fill for Kick / Reject / Delete Room.

---

## 4. Validation, Empty & Error States

- **Auth (Member 5):** Inline error below field if username `< 3` chars or password `< 6` chars; case-insensitive login hint.
- **File Upload (Members 3 & 4):** Immediately block files `> 25 MB` (`26,214,400` bytes) with a clear error toast before opening sockets.
- **Room Full (Member 2):** Disable or show `"Room Full (20/20)"` when `memberCount >= 20`.
- **Host Disconnected (Member 3):** Show a persistent `--status-warning` banner at the top of `GroupChatView`: `"Room paused — waiting for Host to reconnect"`.
- **Offline Peer for Private Chat (Member 4):** Disable `"Send P2P"` when `PresenceService` reports the recipient offline (`> 8000 ms`).

---

## 5. FXML & Controller Ownership Matrix

| Member | Owned FXML / UI Files | Mounts Into |
| --- | --- | --- |
| **Member 1** | `DiscoveryView.fxml`, `DiscoveryController`, `PresenceBadge` | `MainWindow` center + `GroupChatView` member list |
| **Member 2** | `CreateRoomDialog.fxml`, `JoinByCodeDialog.fxml`, `JoinRequestsPanel.fxml`, `GroupChatView.fxml` | `MainWindow` center & right sidebar |
| **Member 3** | `FileUploadBar`, `GroupFileCard`, `TransferOwnershipDialog.fxml` | `GroupChatView` feed & header |
| **Member 4** | `PrivateChatView.fxml`, `PrivateChatController` | `MainWindow` center (opened from Member List) |
| **Member 5** | `MainApp`, `MainWindow.fxml`, `AuthView.fxml`, `SavedAreaView.fxml`, `styles/theme.css` | Application root shell |
