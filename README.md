# Share With Us (`share-with-us`)

A JavaFX desktop application for **local Wi-Fi / LAN** group chat and file sharing with **no central server**. Any user on the same network can start a chat room on their own device (becoming the room host), while other users automatically discover rooms on the LAN and request to join. Member 4's Private Chat supports direct TLS text and file transfers, with explicit user approval of peer certificate fingerprints.

## Core Architecture & Protocol Mapping

The networking layer is **hand-built in Java** (no framework manages sockets). Spring Boot is used strictly for local persistence and security helpers (Spring Data JPA, H2 embedded database, BCrypt password hashing).

| Port / Protocol | Engine | Purpose |
| --- | --- | --- |
| **UDP 5002** | `DatagramSocket` | **Discovery & Online Status** — broadcasts room/peer beacons every 2000 ms; marks peers offline after 8000 ms of silence |
| **TCP 5000** | Java NIO (`Selector`) | **Control, Group Chat & Fast File Transfer** — single non-blocking Selector thread + worker pool for DB/disk, length-prefixed framed messages |
| **TCP 5001** | JSSE mutual TLS + AES/GCM | **Private Chat** — direct text and file transfer with user-approved certificate pins, SHA-256 file verification, and per-device private-text history |
| **HTTP 8080** | Raw Java HTTP Server | **Download Links & Future Browser Gateway** — token-based file download links (`GET /download?token=...`) accessible from any browser on the LAN |

## Documentation Index

- **[Finalized Design Document (v1.0)](docs/DESIGN_DOCUMENT.md)** — Complete requirements, finalized decisions, data model, security model, and build plan.
- **[System Architecture & Diagrams](docs/ARCHITECTURE.md)** — LAN host-based topology, internal node architecture, and Mermaid sequence diagrams for all key flows.
- **[Wire Protocols & Port Specification](docs/PROTOCOLS.md)** — Packet formats, NIO framing, current private-chat trust model, HTTP endpoints, and port configurability.
- **[Member 4 Private Chat](docs/members/MEMBER_4_PRIVATE_TLS.md)** — Normal private-chat workflow, peer certificate approval, limitations, and two-instance localhost commands.
- **[UI Design Guidelines](docs/ui/UI_DESIGN_GUIDELINES.md)** — JavaFX 21 design tokens, layout grid, component specs, validation states, and FXML ownership.
- **[Screen Flow & Wireframes](docs/ui/SCREEN_FLOW_AND_WIREFRAMES.md)** — Navigation flow diagram and wireframe specifications for all 5 screens.

Private Chats can be started from a room member list or from room-less Direct Chats. Room member DMs resolve endpoints with TCP 5000 `PEER_LOOKUP`; room-less DMs use the peer's UDP 5002 presence beacon. Presence supplies endpoint data only: TLS fingerprint approval provides the identity check. Private text history stays on the sender and recipient devices.

## Team Workload Matrix (5 Members)

| Member | Core Network Concept | Port / Protocol | Scope Document |
| --- | --- | --- | --- |
| **Member 1** | UDP Broadcast & Heartbeat Timeout State Machine | `UDP 5002` | [MEMBER_1_DISCOVERY.md](docs/members/MEMBER_1_DISCOVERY.md) |
| **Member 2** | Java NIO Single-Selector Event Loop & Length-Prefixed Framing | `TCP 5000` | [MEMBER_2_NIO_CHAT.md](docs/members/MEMBER_2_NIO_CHAT.md) |
| **Member 3** | Chunked Binary Streaming, SHA-256 & Host State Migration | `TCP 5000` | [MEMBER_3_FILE_OWNERSHIP.md](docs/members/MEMBER_3_FILE_OWNERSHIP.md) |
| **Member 4** | Direct P2P JSSE TLS 1.3 + AES-256-GCM Encrypted Transfer | `TCP 5001` | [MEMBER_4_PRIVATE_TLS.md](docs/members/MEMBER_4_PRIVATE_TLS.md) |
| **Member 5** | Raw `ServerSocket` HTTP/1.1 Token Gateway + Local Auth & Saved Area | `HTTP 8080` | [MEMBER_5_HTTP_AUTH.md](docs/members/MEMBER_5_HTTP_AUTH.md) |

## Development Environment Setup Guide (From Scratch)

Follow these steps to set up the project locally from a fresh machine before starting implementation.

### 1. Prerequisites
Install the following tools and verify them in your terminal:

- **Java Development Kit (JDK) 21** (e.g., Eclipse Temurin / OpenJDK 21)
  ```bash
  java -version   # Should show version "21.x.x"
  ```
- **Apache Maven 3.9+**
  ```bash
  mvn -version    # Should show Maven 3.9.x and Java 21
  ```
- **Git**
  ```bash
  git --version
  ```
- **IDE (Recommended):** IntelliJ IDEA (Community or Ultimate) or VS Code with the *Extension Pack for Java* and *Maven for Java*.

### 2. Clone the Repository & Check Out Your Branch
```bash
git clone https://github.com/Nadu05/share-with-us.git
cd share-with-us
```

Check out your assigned branch (see the Team Workload Matrix above):
- Member 1: `git checkout member-1/discovery`
- Member 2: `git checkout member-2/nio-chat`
- Member 3: `git checkout member-3/file-ownership`
- Member 4: `git checkout member-4/private-tls`
- Member 5: `git checkout member-5/http-auth`

### 3. Verify Dependencies, Tests, and JavaFX Launch
Maven will automatically download JavaFX 21, Spring Data JPA, H2, and BCrypt on the first run:
```bash
# 1. Compile and run the initial Spring/config tests
mvn clean test

# 2. Launch the JavaFX desktop shell
mvn javafx:run
```
If the window opens showing **"Share With Us – Initial Setup Ready"**, your environment is ready.

> **Linux Note:** If you are running in a headless/SSH environment, use `xvfb-run mvn javafx:run`.
> **IDE Note:** In IntelliJ IDEA, open `pom.xml` as a Maven project and run `ShareWithUsApplication.main()`.

### 4. Running Multiple Instances on One Machine (Local Testing)
For a Member 4 two-client localhost test, run these commands in two PowerShell terminals from the repository. The second instance uses different ports, a separate H2 database, and separate storage, keystore, and peer-trust paths. Discovery is explicitly directed to the other instance's UDP port. First-contact fingerprint approval requires comparing the fingerprint with the other user over a separate trusted channel.

**Terminal 1 (default ports):**

```powershell
mvn javafx:run "-Djavafx.args=--app.discovery.peer-ports=5012 --spring.datasource.url=jdbc:h2:file:./data/peer1/db --app.storage.dir=./data/peer1/files --app.saved.dir=./data/peer1/saved --app.security.keystore-path=./data/peer1/security/private-peer.p12 --app.security.peer-trust-path=./data/peer1/security/peer-trust.properties"
```

**Terminal 2 (alternate ports):**

```powershell
mvn javafx:run "-Djavafx.args=--app.ports.control=5010 --app.ports.tls=5011 --app.ports.discovery=5012 --app.ports.http=8081 --app.discovery.peer-ports=5002 --spring.datasource.url=jdbc:h2:file:./data/peer2/db --app.storage.dir=./data/peer2/files --app.saved.dir=./data/peer2/saved --app.security.keystore-path=./data/peer2/security/private-peer.p12 --app.security.peer-trust-path=./data/peer2/security/peer-trust.properties"
```

Register/sign in to a local user in each instance, select the other online user, and send text or a file. Approve a first connection only after comparing the displayed certificate fingerprint through a separate trusted channel. See [Member 4 Private Chat](docs/members/MEMBER_4_PRIVATE_TLS.md) for the workflow and limitations.

### 5. LAN / Wi-Fi Firewall Rules (Testing Across Devices)
When testing across multiple laptops on the same Wi-Fi network, allow inbound/outbound traffic on:
- **UDP `5002`** (LAN discovery & heartbeats)
- **TCP `5000`** (NIO control & group chat/files)
- **TCP `5001`** (Direct P2P TLS)
- **TCP `8080`** (HTTP download links)

### 6. Branch & PR Workflow
1. Always commit your work to your own `member-*` branch.
2. Pull updates from `dev` regularly (`git pull origin dev`) to stay in sync with shared interfaces.
3. Open a Pull Request from your `member-*` branch into `dev` once your checklist items pass.
4. Merge `dev` into `main` only after integration testing across all 5 modules.
