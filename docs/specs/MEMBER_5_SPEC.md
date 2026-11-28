# Member 5 Technical Specification – HTTP Download Gateway, Local Auth, Main Shell & Saved Area

*Status: Approved Specification (Post-Interview)*  
*Owner: Member 5 (`feature/member5-http-auth-saved`)*  
*Scope: `HTTP 8080` (`HttpGatewayServer`), `AuthService` (`BCrypt`), `MainApp` / `MainWindow` Shell, `SavedItemService` & `SavedAreaView`, Shared CSS Theme & Cross-Member Ports*

---

## 1. Architectural Decisions & Design Tokens

### 1.1 Shared UI Theme (`src/main/resources/styles/theme.css`)
To keep all 5 members' views visually unified, `styles/theme.css` standardizes on the exact tokens defined in [`UI_DESIGN_GUIDELINES.md`](../ui/UI_DESIGN_GUIDELINES.md):

| Token | Hex | Usage |
| --- | --- | --- |
| `--bg-app` | `#0F172A` | Application root & window background |
| `--bg-surface` | `#1E293B` | Cards, sidebar, top bar, panels, dialogs |
| `--bg-elevated` | `#334155` | Hover states, input fields, attachment cards |
| `--border-subtle` | `#334155` | `1px` card outlines and panel dividers |
| `--text-primary` | `#F8FAFC` | Primary headings, body text, labels |
| `--text-secondary` | `#94A3B8` | Timestamps, port metadata, helper copy |
| `--accent-primary` | `#3B82F6` | Primary action buttons |
| `--accent-hover` | `#2563EB` | Primary button hover state |
| `--status-online` | `#22C55E` | `LAN CONNECTED` badge, verified badges, Saved info banner |
| `--status-offline` | `#64748B` | Offline/neutral badges |
| `--status-warning` | `#F59E0B` | Warnings & port conflict alerts |
| `--status-danger` | `#EF4444` | Validation errors, remove/sign-out danger actions |

### 1.2 Strict Boundaries
- **No Spring Web / Tomcat:** Port `8080` MUST run on raw `java.net.ServerSocket` (`HttpGatewayServer`).
- **No other member networking:** Member 5 does not implement UDP `5002` (`DiscoveryService`), TCP `5000` NIO (`NioControlServer`/`NioControlClient`), TCP `5001` TLS (`PrivateTlsPeer`), room membership, or host 7-day retention cleanup.
- **Post-Auth Network Startup:** Network listeners (including `HttpGatewayServer` and any registered Member 1–4 lifecycle listeners) start **only after** authentication succeeds, ensuring port overrides edited in `AuthView` apply cleanly before any socket binds.

---

## 2. Cross-Member Interface Contracts (`com.sharewithus.common`)

Because Members 1–4 have not yet merged code, Member 5 defines clean interfaces/ports in `com.sharewithus.common` so Member 5 builds and tests standalone while giving Members 1–4 stable integration hooks:

| Interface / DTO | Package | Provider | Consumers | Purpose |
| --- | --- | --- | --- | --- |
| `UserSession` | `common` | Member 5 (`AuthService`) | M1, M2, M3, M4 | Immutable authenticated session (`userId`, `displayName`, `usernameNormalized`) |
| `SessionProvider` | `common` | Member 5 (`AuthService`) | M1, M2, M3, M4 | Exposes `getCurrentUser()`, `isAuthenticated()`, and login/logout callbacks |
| `ShellSection` | `common` | Member 5 (`MainWindow`) | M1, M2, M4, M5 | Enum: `DISCOVERY`, `ACTIVE_ROOMS`, `DIRECT_CHATS`, `SAVED_AREA` |
| `ShellHost` | `common` | Member 5 (`MainWindowController`) | M1, M2, M4 | `registerView(ShellSection, Supplier<Parent>)`, `navigateTo(ShellSection)`, `setRightPanel(Node)` |
| `NetworkLifecycleListener` | `common` | M1, M2, M4, M5 | `AuthFlow` / `MainApp` | `onAuthenticated(UserSession, AppProperties)` & `onSignOut()` so sockets start after port confirmation and stop on logout |
| `DownloadFileDescriptor` | `common` | M3, M4, M5 | Member 5 (`HttpGatewayServer`) | Record/DTO (`fileId`, `originalName`, `storedPath`, `sizeBytes`, `contentType`, `sha256Hash`) |
| `DownloadFileResolver` | `common` | M3, M4 (SPI), M5 | `HttpGatewayServer` | Resolves a `fileId` to `Optional<DownloadFileDescriptor>` without hard-coupling M5 to M3/M4 JPA repositories |
| `TokenRequester` | `common` | M2 (TCP `0x09`), M5 (local fallback) | M3 (`GroupFileCard`), M5 | Requests an HTTP `8080` download URL for a room file (`TOKEN_REQUEST` `0x09` when remote member; local token when host/saved) |

---

## 3. Data Model (Spring Data JPA + H2)

All entities reside in H2 embedded file mode (`./data/sharewithus`).

### 3.1 `User` (`com.sharewithus.auth.User`)
- `id`: `String` (UUID, PK)
- `usernameNormalized`: `String` (`unique = true`, `nullable = false`, lowercase `Locale.ROOT`)
- `displayName`: `String` (`nullable = false`, trimmed original casing)
- `passwordHash`: `String` (`nullable = false`, BCrypt hash via `BCryptPasswordEncoder`)
- `createdAt`: `Instant` (`nullable = false`)

### 3.2 `DownloadToken` (`com.sharewithus.gateway.DownloadToken`)
- `token`: `String` (UUID, PK)
- `targetType`: `enum TargetType { FILE_RECORD, SAVED_ITEM }` (`nullable = false`)
- `targetId`: `String` (`nullable = false` — `fileId` or `savedItemId`)
- `createdByUserId`: `String` (`nullable = false`)
- `createdAt`: `Instant` (`nullable = false`)
- `expiresAt`: `Instant` (`nullable = false`, default TTL `15` minutes, multi-use until expiry)

### 3.3 `SavedItem` (`com.sharewithus.saved.SavedItem`)
- `id`: `String` (UUID, PK)
- `userId`: `String` (`nullable = false`, indexed — isolates Saved Area per local account)
- `type`: `enum SavedItemType { MESSAGE, FILE }` (`nullable = false`)
- `sourceItemId`: `String` (`nullable = true` — used for deduplication per `(userId, sourceItemId)`)
- `title`: `String` (`nullable = false` — `originalName` for files, truncated preview/subject for messages)
- `snapshotContent`: `String` (`@Lob` / `TEXT`, `nullable = true` — full text snapshot for `MESSAGE`)
- `snapshotFilePath`: `String` (`nullable = true` — path under `./data/saved/<uuid>` for `FILE`)
- `originalName`: `String` (`nullable = true`)
- `contentType`: `String` (`nullable = true`)
- `sizeBytes`: `long` (`nullable = false`)
- `sha256Hash`: `String` (`nullable = true`)
- `sourceContext`: `String` (`nullable = false` — e.g., `"Study Group"`, `"Direct Chat • alice"`)
- `senderName`: `String` (`nullable = false`)
- `originalTimestamp`: `Instant` (`nullable = false`)
- `savedAt`: `Instant` (`nullable = false`)

Unique constraint (when `sourceItemId` is non-null): checked in `SavedItemService` per `(userId, sourceItemId)` to return the existing snapshot rather than duplicating disk files.

### 3.4 `application.properties` Additions
Keep existing properties intact and add Member 5 defaults:
- `app.saved.dir=./data/saved`
- `app.http.token-ttl-minutes=15`

---

## 4. Backend Services & Network Specification

### 4.1 `AuthService` (`com.sharewithus.auth`)
- **Normalization & Validation:**
  - Trim `username` before validation.
  - Reject if `username.length() < 3` or contains control characters; `usernameNormalized = trimmed.toLowerCase(Locale.ROOT)`.
  - Reject if `password == null || password.isBlank() || password.length() < 6`.
- **Registration (`register(username, password)`):**
  - Check uniqueness against `usernameNormalized` (e.g., registering `"Sam"` then `"sam"` fails with a clear duplicate-username error).
  - Hash password with `BCryptPasswordEncoder` and persist `User`.
  - Establish active `UserSession`.
- **Login (`login(username, password)`):**
  - Look up by `usernameNormalized` (so `"Sam"` logs in as `"sam"`).
  - Verify via `BCryptPasswordEncoder.matches`.
  - Establish active `UserSession`.
- **Remember on This Device (`RememberMeStore` using `java.util.prefs.Preferences`):**
  - Stores `lastUsername`, `rememberEnabled`, and `rememberedUserId` (keyed by normalized datasource path/profile so multi-instance testing on localhost doesn't accidentally hijack another instance's DB).
  - On startup, if `rememberEnabled` is true and `rememberedUserId` resolves to an existing `User` in H2, auto-login succeeds and launches directly into `MainWindow`.
  - Clicking **Sign Out** in `MainWindow` clears `rememberedUserId`/`rememberEnabled` (optionally retaining `lastUsername` for convenience), triggers `NetworkLifecycleListener.onSignOut()`, clears `UserSession`, and returns to `AuthView`.

### 4.2 `HttpGatewayServer` (`com.sharewithus.gateway`)
- **Lifecycle:** Started post-authentication on `app.ports.http` (default `8080`) using a daemon accept thread + bounded `ExecutorService` (e.g., 16 worker threads) with `socket.setSoTimeout(10_000)` per client connection and `Connection: close`. Cleanly closes `ServerSocket` and shuts down executor on sign-out or `MainApp.stop()`.
- **Routing Architecture (`HttpRouter`):**
  - Route table maps `(method, pathPrefix)` to `HttpRouteHandler`, keeping `/download` isolated from future `/assets/*` or `/api/*` browser-client handlers.
- **Request Parsing (`HttpRequestParser`):**
  - Reads CRLF-delimited request line (`METHOD SP request-target SP HTTP/1.x`) and headers up to `\r\n\r\n` (enforcing a sane header size cap, e.g., 16 KB, to prevent memory exhaustion).
  - Parses path and URL-decoded query parameters (`?token=<uuid>`).
- **Response Semantics (`GET /download?token=<uuid>` and `HEAD /download?token=<uuid>`):**
  - Malformed HTTP request or missing/blank `token` param -> `400 Bad Request`
  - Method other than `GET` or `HEAD` -> `405 Method Not Allowed` (`Allow: GET, HEAD`)
  - Any path other than `/download` (until browser client assets are added) -> `404 Not Found`
  - Token missing in H2 `DownloadToken` table OR `expiresAt.isBefore(Instant.now())` -> `403 Forbidden`
  - Resolved target file missing on disk or unreadable -> `404 Not Found`
  - Valid token & readable file -> `200 OK` with:
    - `Content-Type: <resolved MIME or application/octet-stream>`
    - `Content-Length: <sizeBytes>`
    - `Content-Disposition: attachment; filename="<sanitized>"` (strips CR/LF/quotes/path separators)
    - `Cache-Control: no-store`
    - `Connection: close`
    - For `GET`: streams file in 64 KB buffered chunks (`InputStream.transferTo` / loop); for `HEAD`: headers only.
- **URL Generation (`DownloadTokenService` + `LanAddressResolver`):**
  - Creates `DownloadToken` with random UUID and `expiresAt = now + 15 min` (multi-use until expiry).
  - Resolves `<host-ip>` by enumerating active, non-loopback `NetworkInterface`s preferring site-local IPv4 addresses, falling back to `127.0.0.1` for localhost/offline runs.
  - Builds `http://<host-ip>:<httpPort>/download?token=<uuid>`.
  - Supports both `TargetType.SAVED_ITEM` (resolved directly via `SavedItemService`) and `TargetType.FILE_RECORD` (resolved via `DownloadFileResolver` beans supplied by M3/M4).

### 4.3 `SavedItemService` (`com.sharewithus.saved`)
- **Snapshot Isolation:**
  - `saveMessage(userId, sourceItemId, title, content, sourceContext, senderName, originalTimestamp)`: persists `SavedItem(MESSAGE)` in H2.
  - `saveFile(userId, sourceItemId, sourceFilePath, originalName, contentType, sha256Hash, sourceContext, senderName, originalTimestamp)`: ensures `./data/saved` directory exists, copies `sourceFilePath` into `./data/saved/<uuid>` via `Files.copy`, computes/records `sizeBytes`, and persists `SavedItem(FILE)`. Never modifies or depends on `./data/files`.
- **Deduplication:** If `sourceItemId != null` and `(userId, sourceItemId)` already exists, returns a result indicating `alreadySaved = true` with the existing `SavedItem`.
- **Queries & Metrics:** `listForUser(userId, filterType, searchQuery)`, `getMetrics(userId)` returning `(savedMessagesCount, savedFilesCount, totalStorageBytes)`.
- **Open / Export / Remove:**
  - `removeItem(userId, savedItemId)`: deletes H2 row (verifying ownership by `userId`) and deletes `./data/saved/<uuid>` if `FILE`.
  - `exportSelection(userId, itemIds, targetDirectory)`: copies saved files (collision-safe naming) and writes `<title>.txt` transcripts for saved messages into `targetDirectory`.

---

## 5. JavaFX UI Specifications

### 5.1 Screen 01 – Authentication (`AuthView.fxml` & `AuthController`)
- **Split-screen layout:**
  - **Left Brand Panel:** `"Share With Us"`, `"PRIVATE BY DESIGN"` badge, `"Your network. Your conversations."`, and 3 concise feature points (Zero-server LAN discovery, End-to-end private P2P, Local-first permanent Saved Area).
  - **Right Form Panel:**
    - Header (`"Welcome back"` in Log In mode / `"Create your account"` in Create account mode).
    - Toggle tabs: **Log in** | **Create account**.
    - Username field (`>= 3` chars, case-insensitive hint) + inline validation error.
    - Password field (`>= 6` chars) + inline validation error.
    - `"Remember on this device"` checkbox.
    - Primary action button (`"Sign in"` / `"Create account"`).
    - Bottom `"Network ports"` card displaying `TCP 5000`, `TLS 5001`, `UDP 5002`, `HTTP 8080` pills with expandable `"Advanced settings"` section (`TitledPane`/collapsible box) allowing port edits (`1024..65535`, distinct-port validation) before sign-in.

### 5.2 Main Application Shell (`MainApp.java`, `MainWindow.fxml`, `MainWindowController`)
- **Left Sidebar (`220px`):**
  - Brand header: `"Share With Us"` + `"LOCAL NETWORK"` subtitle.
  - Navigation tabs: `Discovery`, `Active Rooms`, `Direct Chats`, `Saved Area` (highlighting active view).
  - Bottom widgets: `"Connected to LAN"` status card (showing active ports `5000 / 5001 / 5002 / 8080`) and User Profile Footer (initials avatar, `displayName`, `@usernameNormalized`, `"Sign out"` button).
- **Top Bar (`48px`):**
  - Current section title on left; `"LAN CONNECTED"` green pill badge + user avatar pill on right.
- **Center Content Container:**
  - Fluid container (`StackPane`) hosting the currently selected view (`SavedAreaView` or views registered via `ShellHost` by Members 1, 2, 4; shows a clean styled placeholder if a member's view is not yet registered).
- **Optional Right Panel (`240px`):**
  - Managed via `ShellHost.setRightPanel(Node)` so Member 2 can dock Join Requests + Member List when inside a room.

### 5.3 Screen 05 – Saved Area (`SavedAreaView.fxml` & `SavedAreaController`)
- **Header:** `"Saved Area"` title + `"Export selection"` button (enabled when `>= 1` row is checked).
- **3 Metric Cards:**
  1. `Saved messages` (count)
  2. `Saved files` (count)
  3. `Local storage used` (formatted `B` / `KB` / `MB` / `GB`)
- **Filter Toolbar:** Real-time search input + filter pills (`All items`, `Messages`, `Files`).
- **Saved Items List:** Each row displays:
  - Selection checkbox
  - Type badge (`MSG` or uppercase file extension e.g. `PDF`, `ZIP`)
  - Title + snippet / filename
  - Source context + timestamp (`Study Group • 2026-11-28 10:15`)
  - Formatted size (or char count / `"Text"` for messages)
  - `"Open"` button (OS default app via `Desktop.getDesktop().open` with background thread + error fallback for files; clean preview modal for messages)
  - `...` menu button (`Copy HTTP Download Link` for files, `Copy Text` for messages, `Save As...` for files, `Remove`)
- **Bottom Green Info Banner (`--status-online` accent):**
  - `"Saved items are independent snapshots and are not deleted when a room's 7-day history is cleaned up."`

### 5.4 Reusable Component: `CopyHttpLinkButton`
- Standalone JavaFX control (`com.sharewithus.ui.components.CopyHttpLinkButton`) usable in both `SavedAreaView` and Member 3's `GroupFileCard`.
- Accepts either a `savedItemId` (local `DownloadTokenService`) or a `fileId` + `roomHostIp` (delegates to `TokenRequester`, falling back to local `DownloadTokenService` when local user is the host).
- Copies generated `http://<host-ip>:<port>/download?token=<uuid>` to `javafx.scene.input.Clipboard` and shows transient `"Copied!"` confirmation.
