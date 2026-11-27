# Member 5 – HTTP Download Gateway, Local Auth & Saved Area (`HTTP 8080`)

## 1. Scope Overview
Owns the **hand-built HTTP/1.1 token download server (`HTTP 8080`)** (also the foundation for the future browser client), **local user authentication (BCrypt)**, and the **permanent Saved area**.

## 2. Core Network Concept
- **Raw Java HTTP/1.1 Server (`ServerSocket`):**
  - Implementing a custom HTTP/1.1 request parser and response writer directly on `java.net.ServerSocket` (configurable port `8080`) without Spring Web / Tomcat.
  - Handling `GET /download?token=<uuid>`: parsing request line and query parameters, validating the token against H2, streaming file bytes with `200 OK`, `Content-Type`, `Content-Length`, and `Content-Disposition: attachment`, or returning `403 Forbidden` / `404 Not Found` for invalid/expired tokens.
  - Designing the HTTP routing layer cleanly so static web assets and browser gateway endpoints can be added later.

## 3. Frontend & Backend Boundaries

### Frontend (JavaFX)
- **Owns:**
  - `MainApp.java` & `MainWindow.fxml` — primary JavaFX application entry point, navigation shell/tabs, and configurable port settings UI.
  - `AuthView.fxml` & `AuthController` — Login and Registration screens (username >= 3 chars, password >= 6 chars).
  - `SavedAreaView.fxml` & `SavedAreaController` — local Saved items browser (messages & files) + "Copy HTTP Download Link" button component.
- **Hosts:** Provides the container shell where Members 1, 2, 3, and 4 mount their views.

### Backend (Network, Services & H2)
- **Owns:**
  - `HttpGatewayServer` — raw `ServerSocket` HTTP/1.1 server on port `8080` (`GET /download?token=...`) + `TOKEN_REQUEST` (`0x09`) handler.
  - `AuthService` — case-insensitive local registration/login (`BCryptPasswordEncoder`).
  - `SavedItemService` — independent local snapshot copy of any visible message or file (no hard storage cap).
  - Spring Boot + H2 embedded DB configuration (`application.properties`, JPA bootstrap).
- **H2 / JPA Entities:** `User`, `DownloadToken`, `SavedItem`.

### Strict Boundary (Does NOT Own)
- Does **not** use Spring Web / Tomcat for HTTP `8080` (must be raw `ServerSocket` HTTP/1.1).
- Does **not** implement UDP `5002`, TCP `5000` NIO, or TCP `5001` TLS networking (Members 1, 2, 3, 4).
- Does **not** manage room membership or host 7-day retention cleanup (Members 2 and 3).

## 4. Interface Contracts with Other Members
- **Consumes from Member 2 (`TCP 5000`):** Uses `TOKEN_REQUEST` (`0x09`) over the NIO control channel so any member can request a download URL from the host.
- **Consumes from Member 3 & Member 4:** Reads `FileRecord.stored_path` and `original_name` to serve HTTP downloads and create Saved area snapshots.
- **Provides to All Members:** Authenticated `User` session (`userId`, `displayName`, `usernameNormalized`) after login.

## 5. Testing & Verification Checklist
- [ ] Register `"Sam"` and verify logging in as `"sam"` succeeds (case-insensitive) and `"Sa"` (2 chars) is rejected.
- [ ] Generate a download link for a file and fetch it from a browser (or `curl`) on `http://<host-ip>:8080/download?token=...`.
- [ ] Verify an invalid or expired token returns `403 Forbidden`.
- [ ] Save a message/file to the Saved area, run Member 3's 7-day cleanup on the host, and verify the Saved item remains intact.
