# Member 1 Technical Specification – LAN Discovery & Online Presence (`UDP 5002`)

*Status: Finalized for `member-1/discovery` (Aligned with `MEMBER_1_DISCOVERY.md`, `PROTOCOLS.md`, `UI_DESIGN_GUIDELINES.md`, and `dev` Shell Contracts)*

---

## 1. Scope & Strict Boundaries

Member 1 owns zero-configuration Wi-Fi / LAN room discovery, real-time online/offline presence tracking, and Screen 02 (`LAN Discovery`).

### Owned
- **Networking & Services (`com.sharewithus.discovery`):**
  - Wire & domain models: `BeaconPayload`, `HostedRoomInfo`, `PeerStatus`, `DiscoveredRoom`.
  - `PresenceService` — thread-safe peer/room presence state machine (`8000 ms` offline timeout).
  - `DiscoveryService` — raw `java.net.DatagramSocket` UDP `5002` broadcaster (`2000 ms` interval) and daemon listener, implementing `NetworkLifecycleListener` for post-auth binding and sign-out shutdown.
  - Cross-member callback hooks: `DiscoveryRoomActionHandler` (optional callbacks for Member 2's Request Join / Create Room / Join by Invite Code actions) and peer IP update listeners.
- **JavaFX UI (`com.sharewithus.ui` & `com.sharewithus.ui.components`):**
  - `PresenceBadge` — reusable online/offline dot + pill component for Room Cards and Member 2's Member List.
  - `DiscoveryView.fxml`, `DiscoveryController`, `DiscoveryViewRegistrar`, and `styles/discovery.css` mounted into `ShellSection.DISCOVERY` via `ShellHost`.

### Out of Scope (Strict Boundary)
- Does **not** open TCP `5000` connections, handle join approvals, or store H2 room tables (Member 2).
- Does **not** modify `MainWindow.fxml`, `MainApp.java`, or `styles/theme.css` (Member 5).
- Does **not** handle file transfers or private TLS connections (Members 3 & 4).

---

## 2. Wire Protocol (`UDP 5002`)

Matches [`docs/PROTOCOLS.md`](../PROTOCOLS.md):
- **Transport:** `java.net.DatagramSocket` with `setBroadcast(true)` and `setReuseAddress(true)`.
- **Default Port:** `app.ports.discovery` (`5002`, configurable via `AppProperties` / CLI flags / Auth Advanced Settings).
- **Broadcast Interval:** `app.discovery.interval-ms` (`2000 ms`).
- **Offline Timeout:** `app.discovery.timeout-ms` (`8000 ms`, i.e., 4 missed heartbeats).
- **Payload Format:** UTF-8 JSON, **max 1024 bytes**:
  ```json
  {
    "type": "BEACON",
    "userId": "u-104",
    "username": "alice",
    "controlPort": 5000,
    "tlsPort": 5001,
    "httpPort": 8080,
    "hostedRooms": [
      {
        "roomId": "r-99",
        "roomName": "Study Group",
        "memberCount": 4,
        "maxMembers": 20
      }
    ],
    "timestamp": 1764244200000
  }
  ```
- **Broadcast Targets:**
  - All active, up, non-loopback `NetworkInterface` IPv4 broadcast addresses + `255.255.255.255` fallback.
  - Optional localhost peer ports (configured via `app.discovery.peer-ports` or programmatically in tests) so multiple instances on the same machine (`5002`, `5012`, ...) can discover each other over `127.0.0.1`.
- **Self-Packet Filtering:** Incoming beacons whose `userId` matches the local authenticated `UserSession.userId()` are ignored so a node does not treat itself as a remote peer.

---

## 3. Presence Timeout State Machine (`PresenceService`)

- Tracks `ConcurrentHashMap<String, PeerStatus>` keyed by `userId` and `ConcurrentHashMap<String, DiscoveredRoom>` keyed by `roomId`.
- **On Beacon Received (`recordBeacon(payload, senderIp)`):**
  - Ignores null/non-`BEACON`/blank-`userId` payloads.
  - Upserts `PeerStatus` with `online = true` and `lastSeenMs = clock.millis()`.
  - Upserts each room in `payload.hostedRooms()` with `online = true`, `lastSeenMs = now`, `hostIp = senderIp`, `controlPort = payload.controlPort()`.
  - Marks any previously advertised rooms from the same `hostUserId` that are no longer in `hostedRooms` as `online = false`.
  - Notifies presence listeners (for UI updates and Member 2's `last_known_ip` sync).
- **On Periodic Timeout Sweep (`evictExpired()`):**
  - Runs periodically (every `1000 ms` while active, or invoked directly in unit tests with an injectable `Clock`).
  - Any peer or room where `now - lastSeenMs > timeoutMs` (`8000 ms`) transitions from `online = true` → `online = false`.
  - Fires change listeners whenever at least one status flips.

---

## 4. Lifecycle Integration (`NetworkLifecycleListener`)

- `DiscoveryService` implements `com.sharewithus.common.NetworkLifecycleListener`:
  - `onAuthenticated(UserSession session, AppProperties properties)`: stores the authenticated user identity, binds `DatagramSocket` on `properties.getPorts().getDiscovery()`, starts the `udp-discovery-listener` daemon thread, and starts the `2000 ms` beacon broadcaster + timeout sweeper.
  - `onSignOut()`: stops the broadcaster/sweeper, closes `DatagramSocket`, clears transient peer/room discovery state in `PresenceService`.
  - `@PreDestroy`: ensures clean shutdown on JVM / Spring context stop.

---

## 5. JavaFX UI (`DiscoveryView.fxml`, `DiscoveryController`, `PresenceBadge`)

Aligned with the **LAN Discovery** Figma design and `theme.css`:
- **Mounted via `DiscoveryViewRegistrar`** into `ShellSection.DISCOVERY` (the default active section in `MainWindowController`).
- **Components:**
  1. **Action Header:** `"Available rooms"` heading + subtitle, **`Join with code`** (secondary) and **`+ Create room`** (primary) buttons wired to `DiscoveryRoomActionHandler` (Member 2 hook).
  2. **Search & Filter Toolbar:** Real-time search field (`"Search rooms by name or host..."`) matching room name, host username, or host IP; **`All rooms · N`** / **`Online only`** filter toggle buttons; `Auto-refresh · 2s` metadata label.
  3. **3 Summary Stat Cards:** `Rooms found`, `People online`, `Your active rooms`.
  4. **2-Column Main Content:**
     - **Left Info Card (`Can't find a room?`):** Invite-code hint + live `Network details` (`Discovery · UDP <port>`, `Heartbeat · Every <s> seconds`, `Offline timeout · <s> seconds`).
     - **Right Scrollable Room Card Grid:** 2-column responsive `FlowPane` rendering each `DiscoveredRoom` card with:
       - `PresenceBadge` dot + Room Name + `ONLINE`/`OFFLINE` pill.
       - `Hosted by <username> · <hostIp>:<controlPort>` and `<memberCount> / <maxMembers> members`.
       - Full-width **`Request to join`** primary button — disabled with `"Room Full (20/20)"` when `memberCount >= maxMembers` and disabled with `"Host Offline"` when `!online`.
  5. **Footer Status Bar:** Green `● NETWORK ACTIVE` pill + `"Rooms refresh automatically · Last scan <time>"`.
- **FX Thread Safety:** All updates from `PresenceService` listeners execute inside `Platform.runLater(...)`.

---

## 6. Verification Criteria
- Two `DiscoveryService` instances on separate localhost UDP ports discover each other's hosted rooms within `2000 ms`.
- Stopping one instance transitions its peer and room status to `online = false` after the configured timeout (`8000 ms` default, fast timeout in unit tests).
- Beacon JSON payload enforces the `<= 1024` byte limit.
- Search filter matches rooms by room name, host username, and host IP.
- `mvn clean test` passes all existing Member 5 tests and all new Member 1 tests.
