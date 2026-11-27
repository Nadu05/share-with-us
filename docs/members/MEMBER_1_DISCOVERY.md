# Member 1 – LAN Discovery & Online Presence (`UDP 5002`)

## 1. Scope Overview
Owns **zero-configuration LAN discovery and real-time presence** so users on the same Wi-Fi/LAN can automatically find active chat rooms and see who is online or offline without a central server.

## 2. Core Network Concept
- **UDP Broadcast & Connectionless Beacons (`DatagramSocket`):**
  - Sending periodic UDP broadcast packets (`255.255.255.255` / subnet broadcast) on configurable port `5002` every **2000 ms**.
  - Listening for incoming UDP beacons on a dedicated non-blocking/daemon receiver thread and parsing UTF-8 JSON payloads (max 1024 bytes).
  - **Heartbeat Timeout State Machine:** Tracking `lastSeenTimestamp` per `userId` and `roomId`, transitioning peers/rooms to **offline** after **8000 ms** of silence (4 missed heartbeats).
  - Handling configurable ports so multiple instances on `localhost` can still discover each other during testing.

## 3. Frontend & Backend Boundaries

### Frontend (JavaFX)
- **Owns:**
  - `DiscoveryView.fxml` & `DiscoveryController` — live list of discovered LAN rooms, search-by-name filter, member count (`x / 20`), and "Request Join" trigger.
  - `PresenceBadge` UI component — reusable online/offline status dot/label bound to `PresenceService` for room member lists.
- **Plugs Into:** Member 5's main JavaFX application shell (`MainWindow`).

### Backend (Network, Services & H2)
- **Owns:**
  - `DiscoveryService` — UDP `5002` `DatagramSocket` broadcaster (2000 ms) and listener thread.
  - `PresenceService` — 8000 ms timeout tracker (`ConcurrentHashMap<String, PeerStatus>`).
- **H2 / Data:** No dedicated tables; updates transient `last_known_ip` on `RoomMember` via Member 2's callback.

### Strict Boundary (Does NOT Own)
- Does **not** open TCP `5000` connections or handle join approvals (Member 2).
- Does **not** handle login/registration screens or JavaFX `MainWindow` shell (Member 5).
- Does **not** store or transfer chat messages or files (Members 2, 3, 4).

## 4. Interface Contracts with Other Members
- **Provides to Member 2 (`TCP 5000`):** `List<DiscoveredRoom>` (including `hostIp` and `controlPort`) so users can click a discovered room to send a `JOIN_REQUEST`.
- **Provides to Member 4 (`TCP 5001`):** Latest `PeerStatus` (`ip`, `tlsPort`, `online`) for peer availability checks.
- **Consumes from Member 2:** Notification when the local user starts or stops hosting a room so the UDP beacon updates `hostedRooms`.

## 5. Testing & Verification Checklist
- [ ] Start 2 instances on the same LAN (or localhost with different ports) and verify room appears within 2000 ms.
- [ ] Kill one instance and verify its status flips to **offline** after 8000 ms.
- [ ] Verify room search filter matches discovered rooms by name.
- [ ] Verify `maxMembers` (20) and current `memberCount` display accurately in the beacon.
