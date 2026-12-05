# System Architecture & Design Diagrams

This document illustrates the **LAN Host-Based P2P** architecture, internal node structure, and protocol interaction sequences.

## 1. Overall Wi-Fi / LAN Topology

There is **no central server**. Every device runs the same JavaFX desktop application. Any logged-in user can start a room on their own device (becoming its Host), and multiple independent rooms can exist simultaneously on the same Wi-Fi network.

```mermaid
flowchart TB
    subgraph LAN["Same Wi-Fi / LAN (No Central Server)"]
        direction TB
        UDP["UDP 5002 Broadcast\nDiscovery & Online Status\n(every 2000 ms / 8000 ms timeout)"]

        HostA["Device A (Room 1 Host)\nTCP 5000 | TCP 5001 | HTTP 8080"]
        MemberB["Device B (Member of Room 1 + Room 2 Host)\nTCP 5000 | TCP 5001 | HTTP 8080"]
        MemberC["Device C (Member of Room 1)\nTCP 5000 | TCP 5001"]
        Browser["Browser on LAN\n(Download Links & Future Web UI)"]

        HostA <-->|"UDP 5002"| UDP
        MemberB <-->|"UDP 5002"| UDP
        MemberC <-->|"UDP 5002"| UDP

        MemberB <-->|"TCP 5000 (NIO)\nGroup Chat & Group Files"| HostA
        MemberC <-->|"TCP 5000 (NIO)\nGroup Chat & Group Files"| HostA

        MemberB <-->|"TCP 5001 (Direct P2P TLS + AES/GCM)\nPrivate Encrypted Files & Text"| MemberC

        Browser -->|"HTTP 8080\nGET /download?token=..."| HostA
    end
```

### Topology Key Points
- **Room-level star, network-level mesh:** Within a room, group chat and group files flow through the Room Host (`TCP 5000`). Across the LAN, any user can host their own room, and private transfers (`TCP 5001`) go **directly peer-to-peer** between sender and recipient.
- **Host disconnect behavior:** If Device A goes offline, Room 1 pauses until Device A returns. To leave permanently, Device A transfers ownership (migrating the 7-day history) to another member such as Device B.

---

## 2. Internal Node Architecture (Each Device)

Every device runs the same modular stack. Spring Boot is isolated to local persistence and password hashing; all four network engines are hand-built on Java sockets.

```mermaid
flowchart LR
    UI["JavaFX Desktop UI\n(Rooms, Chat, Transfers, Saved)"]

    subgraph Services["Application Services"]
        Auth["AuthService"]
        Room["RoomService"]
        Chat["ChatService"]
        File["FileService"]
        Pres["PresenceService"]
    end

    subgraph Network["Hand-Built Java Networking (No Framework Sockets)"]
        UDP["UDP 5002\nDatagramSocket\n(Discovery + Heartbeat)"]
        NIO["TCP 5000\nSingle NIO Selector\n+ Worker Pool"]
        TLS["TCP 5001\nJSSE TLS + AES/GCM\n(Direct P2P Private)"]
        HTTP["HTTP 8080\nRaw ServerSocket\n(Download Links / Gateway)"]
    end

    subgraph LocalData["Spring Boot Helpers & Local Storage"]
        JPA["Spring Data JPA + BCrypt"]
        H2["H2 Embedded DB\n(Accounts, Saved, Host Room Data)"]
        Disk["Local Disk\n(UUID Files + Saved Snapshots)"]
    end

    UI --> Services
    Services --> Network
    Services --> JPA
    NIO -->|"Offload DB/Disk"| JPA
    HTTP --> Disk
    JPA --> H2
    JPA --> Disk
```

---

## 3. Sequence Diagrams

### 3.1 Room Discovery & Join Request (UDP 5002 + TCP 5000)

```mermaid
sequenceDiagram
    participant Host as Device A (Room Host)
    participant LAN as Wi-Fi / LAN Broadcast
    participant Peer as Device C (User)

    loop Every 2000 ms
        Host->>LAN: UDP 5002 Beacon (roomId, roomName, hostIP, port 5000, memberCount)
        Peer->>LAN: UDP 5002 Heartbeat (userId, username, tlsPort 5001)
    end

    Note over Peer: Discovers Room 1 automatically
    Peer->>Host: TCP 5000 JOIN_REQUEST (userId, username, inviteCode)
    Host->>Host: UI prompts Host (Accept / Reject)
    Host-->>Peer: TCP 5000 JOIN_ACCEPTED (roomMetadata, memberList, 7-day history)
```

### 3.2 Group Chat & Fast File Transfer (TCP 5000 NIO Selector)

```mermaid
sequenceDiagram
    participant Sender as Member B
    participant Selector as Host NIO Selector (TCP 5000)
    participant Pool as Host Worker Pool + H2/Disk
    participant Room as Other Room Members

    Sender->>Selector: Framed Packet: CHAT_MSG or FILE_CHUNK (<= 25 MB, SHA-256)
    Selector->>Pool: Dispatch to worker thread (non-blocking)
    Pool->>Pool: Verify membership, save to H2 / Disk, check SHA-256
    Pool-->>Selector: Enqueue broadcast frames
    Selector-->>Room: Write framed CHAT_MSG / FILE_NOTIFY to all online members
```

### 3.3 Private Encrypted Transfer (Direct P2P TCP 5001)

```mermaid
sequenceDiagram
    participant Sender as Member B
    participant Host as Room Host (TCP 5000)
    participant Recip as Member C (TCP 5001)

    alt DM started from a room member list
        Sender->>Host: TCP 5000 PEER_LOOKUP (recipientUserId)
        Host-->>Sender: TCP 5000 PEER_INFO (recipientIP, port 5001)
    else Room-less Direct Chats or Discovery DM
        Sender->>Sender: Resolve recipient from UDP 5002 presence beacon (ip, tlsPort)
    end
    Note over Sender,Recip: Direct P2P connection (Host cannot read private data)
    Sender->>Recip: TCP 5001 JSSE TLS Handshake
    Note over Sender,Recip: First contact requires explicit fingerprint approval; subsequent sessions use the pinned certificate
    Sender->>Recip: AES-256-GCM Encrypted Payload + SHA-256 Digest
    Recip->>Recip: Decrypt & Verify SHA-256
    Recip-->>Sender: TCP 5001 TRANSFER_ACK (OK)
    Recip->>Recip: Persist private text on recipient device
    Sender->>Sender: Persist private text in local conversation history
```

### 3.4 HTTP 8080 Download Link & Ownership Transfer

```mermaid
sequenceDiagram
    participant Member as Member C
    participant Host as Device A (Host)
    participant Browser as LAN Browser (HTTP 8080)
    participant NewHost as Member B (New Host)

    Note over Member,Browser: Token-Based File Download
    Member->>Host: TCP 5000 REQUEST_DOWNLOAD_TOKEN (fileId)
    Host-->>Member: Token URL: http://hostIP:8080/download?token=xyz
    Browser->>Host: HTTP GET /download?token=xyz
    Host-->>Browser: HTTP 200 OK (Content-Disposition: attachment)

    Note over Host,NewHost: Ownership Transfer Before Leaving
    Host->>NewHost: TCP 5000 OWNERSHIP_OFFER + 7-day H2 History Snapshot
    NewHost->>NewHost: Import history & start hosting Room 1
    NewHost-->>Host: TCP 5000 OWNERSHIP_ACK
    Host->>NewHost: Broadcast HOST_CHANGED to room & leave
```
