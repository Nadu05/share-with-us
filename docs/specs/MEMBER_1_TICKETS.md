# Member 1 Implementation Tickets (`member-1/discovery`)

Aligned with [`DEVELOPMENT_UNLOCK_SEQUENCE.txt`](../DEVELOPMENT_UNLOCK_SEQUENCE.txt) and [`MEMBER_1_SPEC.md`](./MEMBER_1_SPEC.md).

---

### `M1-01` Wire & Domain Models + `PresenceService` Timeout State Machine
- **Summary:** Create `HostedRoomInfo`, `BeaconPayload`, `PeerStatus`, `DiscoveredRoom`, and `PresenceService` with injectable `Clock` for deterministic timeout testing.
- **Acceptance Criteria:**
  - `recordBeacon` upserts peer & hosted rooms as online with latest `hostIp` and `lastSeenMs`.
  - Rooms dropped from a host's subsequent beacon flip to offline.
  - `sweepExpired()` marks peers and rooms offline once `now - lastSeenMs > timeoutMs` (`8000 ms` default).
  - Listeners fire on beacon updates and offline transitions.
  - `PresenceServiceTest` verifies all state transitions.

### `M1-02` UDP `5002` `DiscoveryService` (`DatagramSocket` Broadcaster & Listener)
- **Summary:** Implement `DiscoveryService` using raw `DatagramSocket` (no framework sockets), `2000 ms` JSON beacon broadcast (max 1024 bytes), daemon UDP receiver thread, hosted-room registration hooks for Member 2, and `NetworkLifecycleListener` integration.
- **Acceptance Criteria:**
  - Binds on `app.ports.discovery` post-auth via `onAuthenticated(...)` and releases socket cleanly on `onSignOut()` / `@PreDestroy`.
  - Serializes `BeaconPayload` as UTF-8 JSON `<= 1024` bytes and ignores self-beacons and malformed packets.
  - Supports LAN broadcast addresses plus optional localhost target ports for multi-instance testing.
  - `DiscoveryServiceTest` verifies two live instances discover each other's rooms and detect offline transition on stop.

### `M1-03` Reusable `PresenceBadge` & Screen 02 (`DiscoveryView.fxml`, `DiscoveryController`, `DiscoveryViewRegistrar`)
- **Summary:** Build the reusable `PresenceBadge` component and the Figma-aligned `DiscoveryView.fxml` + `DiscoveryController` + `styles/discovery.css`, registered into `ShellSection.DISCOVERY` via `ShellHost`.
- **Acceptance Criteria:**
  - `DiscoveryViewRegistrar` mounts `DiscoveryView.fxml` into `ShellSection.DISCOVERY` without modifying Member 5's `MainWindow.fxml` or `theme.css`.
  - Live room grid updates via `Platform.runLater(...)` from `PresenceService`.
  - Real-time search filters by room name, host username, or host IP; `All rooms` / `Online only` toggles work cleanly.
  - Room cards show `PresenceBadge`, host info, `x / 20 members`, and disable `"Request to join"` when full (`>= 20`) or offline.
  - `DiscoveryRoomActionHandler` provides clean extension hooks for Member 2's Join / Create Room / Join by Code flows.
