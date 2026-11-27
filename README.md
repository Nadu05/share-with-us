# Group Chat & File Sharing App (LAN P2P)

A JavaFX desktop application for **local Wi-Fi / LAN** group chat and file sharing with **no central server**. Any user on the same network can start a chat room on their own device (becoming the room host), while other users automatically discover rooms on the LAN, request to join, and exchange group or private messages and files.

## Core Architecture & Protocol Mapping

The networking layer is **hand-built in Java** (no framework manages sockets). Spring Boot is used strictly for local persistence and security helpers (Spring Data JPA, H2 embedded database, BCrypt password hashing).

| Port / Protocol | Engine | Purpose |
| --- | --- | --- |
| **UDP 5002** | `DatagramSocket` | **Discovery & Online Status** — broadcasts room/peer beacons every 2000 ms; marks peers offline after 8000 ms of silence |
| **TCP 5000** | Java NIO (`Selector`) | **Control, Group Chat & Fast File Transfer** — single non-blocking Selector thread + worker pool for DB/disk, length-prefixed framed messages |
| **TCP 5001** | JSSE TLS + AES/GCM | **Private Encrypted Files & Direct Messages** — direct P2P connection to recipient's IP:5001 with SHA-256 verification (host cannot read private content) |
| **HTTP 8080** | Raw Java HTTP Server | **Download Links & Future Browser Gateway** — token-based file download links (`GET /download?token=...`) accessible from any browser on the LAN |

## Documentation Index

- **[Finalized Design Document (v1.0)](docs/DESIGN_DOCUMENT.md)** — Complete requirements, finalized decisions, data model, security model, and build plan.
- **[System Architecture & Diagrams](docs/ARCHITECTURE.md)** — LAN host-based topology, internal node architecture, and Mermaid sequence diagrams for all key flows.
- **[Wire Protocols & Port Specification](docs/PROTOCOLS.md)** — Packet formats, NIO framing, TLS/AES-GCM handshake, HTTP endpoints, and port configurability.
