# Member 1 – LAN Discovery & Online Presence (`UDP 5002`)

## 1. Scope Overview
Owns **zero-configuration LAN discovery and real-time presence** so users on the same Wi-Fi/LAN can automatically find active chat rooms and see who is online or offline without a central server.

## 2. Core Network Concept
- **UDP Broadcast & Connectionless Beacons (`DatagramSocket`):**
  - Sending periodic UDP broadcast packets (`255.255.255.255` / subnet broadcast) on configurable port `5002` every **2000 ms**.
  - Listening for incoming UDP beacons on a dedicated non-blocking/daemon receiver thread and parsing UTF-8 JSON payloads (max 1024 bytes).
  - **Heartbeat Timeout State Machine:** Tracking `lastSeenTimestamp` per `userId` and `roomId`, transitioning peers/rooms to **offline** after **8000 ms** of silence (4 missed heartbeats).
  - Handling configurable ports so multiple instances on `localhost` can still discover each other during testing.

## 3. Responsibilities (JavaFX, Services & Data)
- **`DiscoveryService`:** Broadcasts local node info (`userId`, `username`, `controlPort`, `tlsPort`, `httpPort`) and any locally hosted rooms (`roomId`, `roomName`, `memberCount`, `maxMembers`).
- **`PresenceService`:** Maintains an observable `ConcurrentHashMap<String, PeerStatus>` for online/offline indicators and discovered room list.
- **JavaFX UI Tasks:**
  - Discovered Rooms browser panel (live list + search-by-name filter).
  - Online/Offline status badges next to room members.
- **H2 / Persistence Tasks:** None required for transient presence (updates `last_known_ip` on `RoomMember` via callback to Member 2).

## 4. Interface Contracts with Other Members
- **Provides to Member 2 (`TCP 5000`):** `List<DiscoveredRoom>` (including `hostIp` and `controlPort`) so users can click a discovered room to send a `JOIN_REQUEST`.
- **Provides to Member 4 (`TCP 5001`):** Latest `PeerStatus` (`ip`, `tlsPort`, `online`) for peer availability checks.
- **Consumes from Member 2:** Notification when the local user starts or stops hosting a room so the UDP beacon updates `hostedRooms`.

## 5. Testing & Verification Checklist
- [ ] Start 2 instances on the same LAN (or localhost with different ports) and verify room appears within 2000 ms.
- [ ] Kill one instance and verify its status flips to **offline** after 8000 ms.
- [ ] Verify room search filter matches discovered rooms by name.
- [ ] Verify `maxMembers` (20) and current `memberCount` display accurately in the beacon.
