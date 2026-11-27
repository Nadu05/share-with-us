# Offline Peer-to-Peer (P2P) Wi-Fi File-Sharing Network

A decentralized, zero-internet LAN file-sharing desktop application in Java. Every laptop runs the same symmetric application—acting as both sender and receiver—over a shared Wi-Fi router or mobile hotspot using private IPv4 addresses (`192.168.x.x`).

## Port Map (Per Peer Laptop)

| Port | Protocol | Owner | Responsibility |
| :--- | :--- | :--- | :--- |
| **UDP 5002** | Datagram (`DatagramSocket`) | Member 2 | Peer discovery broadcasts (`PEER_ALIVE`) & live online status |
| **TCP 5000** | Java NIO (`ServerSocketChannel`) | Member 1 | Non-blocking control channel (`OFFER`/`ACCEPT`/`REJECT`) & `FileChannel` transfers |
| **TCP 5001** | JSSE TLS (`SSLServerSocket`) | Member 3 | Encrypted file transfers (`.jks` `KeyStore`, `SSLContext`, AES `Cipher`, SHA-256) |
| **TCP 8080** | Local HTTP (`HttpURLConnection`) | Member 5 | Offline HTTP file-link endpoint (`http://<local-ip>:8080/...`) |

## Documentation Index

- [System Architecture & Concurrency Model](docs/ARCHITECTURE.md)
- [Wire Protocols & Packet Specifications](docs/PROTOCOLS.md)
- [5-Member Module Boundaries & Interface Contracts](docs/MEMBER_CONTRACTS.md)
