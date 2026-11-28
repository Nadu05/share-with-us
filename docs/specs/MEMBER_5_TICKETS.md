# Member 5 Implementation Tickets

Aligned with [`DEVELOPMENT_UNLOCK_SEQUENCE.txt`](../DEVELOPMENT_UNLOCK_SEQUENCE.txt) and [`MEMBER_5_SPEC.md`](./MEMBER_5_SPEC.md).

---

## Stage 1 – Independent Core Unlocks (Unblocks Members 1–4 Immediately)

### `M5-01` Shared CSS Theme & Cross-Member Contracts (`com.sharewithus.common`)
- **Summary:** Create `src/main/resources/styles/theme.css` using `UI_DESIGN_GUIDELINES.md` tokens (`#0F172A`, `#1E293B`, `#334155`, `#3B82F6`, `#22C55E`, `#F59E0B`, `#EF4444`) and define cross-member ports (`UserSession`, `SessionProvider`, `ShellSection`, `ShellHost`, `NetworkLifecycleListener`, `DownloadFileDescriptor`, `DownloadFileResolver`, `TokenRequester`).
- **Acceptance Criteria:**
  - `theme.css` defines reusable classes for app shell, sidebar, nav tabs, primary/secondary/danger buttons, inputs, cards, status pills, and inline error/info banners.
  - All interfaces compile cleanly with Javadoc and zero dependencies on M1–M4 unimplemented packages.

### `M5-02` `User` Entity & `AuthService` (BCrypt + Case-Insensitive Auth + Remember Me)
- **Summary:** Implement `User` JPA entity, `UserRepository`, `AuthService` (`BCryptPasswordEncoder`), and `RememberMeStore` (`java.util.prefs.Preferences` keyed per datasource/profile).
- **Acceptance Criteria:**
  - Registering `"Sam"` succeeds; registering `"sam"` afterward fails with duplicate-username error.
  - Logging in as `"sam"` with `"Sam"`'s password succeeds and returns `UserSession(userId, "Sam", "sam")`.
  - Usernames `< 3` chars (after trim) and passwords `< 6` chars or blank are rejected with validation exceptions.
  - `"Remember on this device"` persists/restores session across restarts until explicit `signOut()`.
  - Unit/SpringBoot tests verify all cases against H2.

### `M5-03` Screen 01 – `AuthView.fxml` & `AuthController` (Split-Screen + Network Ports Card)
- **Summary:** Build the split-screen Auth UI with Log in / Create account toggle, inline validation, `"Remember on this device"`, and expandable `"Network ports"` Advanced Settings card.
- **Acceptance Criteria:**
  - Left brand panel renders `"Share With Us"`, `"PRIVATE BY DESIGN"`, `"Your network. Your conversations."`, and 3 feature points.
  - Right panel toggles cleanly between Log in and Create account, validates inputs inline (`username >= 3`, `password >= 6`), and displays backend auth errors clearly.
  - Expandable `"Advanced settings"` validates port ranges (`1024..65535`) and prevents duplicate ports across TCP `5000`, TLS `5001`, UDP `5002`, HTTP `8080`, updating `AppProperties` prior to network startup.

### `M5-04` `MainApp` & `MainWindow.fxml` Shell + Post-Auth Startup Flow
- **Summary:** Update `MainApp.java`, `MainWindow.fxml`, and `MainWindowController` to manage Auth -> MainWindow navigation, remembered-session auto-login, sidebar nav, top status bar, user profile footer with Sign Out, and `ShellHost` view-mounting container.
- **Acceptance Criteria:**
  - Launching with no remembered session opens `AuthView`; login/registration triggers `NetworkLifecycleListener.onAuthenticated(...)` and transitions to `MainWindow`.
  - Left sidebar shows `Discovery`, `Active Rooms`, `Direct Chats`, `Saved Area`, bottom LAN/port widget, and logged-in user footer with Sign Out.
  - Top bar displays `"LAN CONNECTED"` green badge and user avatar pill.
  - Unregistered tabs (`Discovery`, `Active Rooms`, `Direct Chats`) render styled placeholder panels until Members 1, 2, 4 register views via `ShellHost`.

---

## Stage 3 – HTTP 8080 Gateway, Saved Area & Reusable Link Component

### `M5-05` `DownloadToken` Entity, `DownloadTokenService` & `LanAddressResolver`
- **Summary:** Implement H2 `DownloadToken` entity/repository, 15-minute multi-use token issuance & validation, `LanAddressResolver`, and default `TokenRequester` / `DownloadFileResolver` wiring.
- **Acceptance Criteria:**
  - Tokens are random UUIDs with `expiresAt = now + app.http.token-ttl-minutes` (default `15`).
  - `LanAddressResolver` selects a non-loopback site-local IPv4 address when available, falling back to `127.0.0.1`.
  - Works for both `SAVED_ITEM` snapshots and `FILE_RECORD` descriptors provided by `DownloadFileResolver` beans.

### `M5-06` Raw `ServerSocket` `HttpGatewayServer` (`HTTP 8080`)
- **Summary:** Build hand-written HTTP/1.1 server on `java.net.ServerSocket` (no Spring Web / Tomcat) with extensible `HttpRouter`, `HttpRequestParser`, `GET`/`HEAD /download?token=<uuid>`, buffered file streaming, and `NetworkLifecycleListener` integration.
- **Acceptance Criteria:**
  - Starts post-auth on configured `app.ports.http` and shuts down cleanly on sign-out / app stop.
  - Valid token returns `200 OK`, `Content-Type`, `Content-Length`, sanitized `Content-Disposition: attachment`, `Cache-Control: no-store`, `Connection: close`, and exact file bytes (headers only for `HEAD`).
  - Invalid/expired token returns `403 Forbidden`; missing/blank token returns `400 Bad Request`; unknown route or missing disk file returns `404 Not Found`; non-GET/HEAD returns `405 Method Not Allowed`.
  - Integration tests verify `200 OK`, `HEAD`, `403 Forbidden`, `400`, `404`, and `405` over real loopback sockets.

### `M5-07` `SavedItem` Entity & `SavedItemService`
- **Summary:** Implement permanent user-scoped `SavedItem` persistence, independent `./data/saved/<uuid>` file snapshot copying, deduplication, metrics, export, and removal.
- **Acceptance Criteria:**
  - Saving a file copies bytes into `./data/saved/<uuid>`; deleting the original file in `./data/files/` (simulating Member 3's 7-day cleanup) leaves the saved snapshot intact and readable.
  - Items are isolated by `userId` and deduplicated when `(userId, sourceItemId)` already exists.
  - `exportSelection` writes selected files and `.txt` message transcripts into a chosen directory.
  - `removeItem` deletes both the H2 row and the `./data/saved/<uuid>` file.

### `M5-08` Screen 05 – `SavedAreaView.fxml`, `SavedAreaController` & `CopyHttpLinkButton`
- **Summary:** Build the Saved Area screen (header + Export selection, 3 metric cards, search + All/Messages/Files filter pills, list rows with Open & `...` menu, and bottom green info banner) plus the reusable `CopyHttpLinkButton` component.
- **Acceptance Criteria:**
  - Metric cards accurately reflect live counts (Saved messages, Saved files, Local storage used).
  - Search and filter pills filter the list in real time.
  - `"Open"` opens files via OS default app (off the FX thread, with user-friendly error alert on failure) and displays a clean preview dialog for messages.
  - `...` menu includes `"Copy HTTP Download Link"` (generates token & copies URL to clipboard), `"Copy Text"` (messages), `"Save As..."` (files), and `"Remove"`.
  - `CopyHttpLinkButton` can be instantiated independently by Member 3 inside `GroupFileCard`.
