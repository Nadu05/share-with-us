# Member 3 – Chunked Group File Transfer, Retention & Ownership Migration (`TCP 5000`)

## 1. Scope Overview
Owns **group file transfers (up to 25 MB)** over the TCP 5000 NIO channel, **SHA-256 integrity verification**, **7-day host retention cleanup**, and **host disconnect / ownership transfer** with state migration.

## 2. Core Network Concept
- **Chunked Streaming Protocol over NIO & State Replication:**
  - Splitting files (<= 25 MB, any file type) into 64 KB `FILE_CHUNK` (`0x05`) frames preceded by a `FILE_META` (`0x04`) header containing `fileName`, `sizeBytes`, and expected `sha256Hash`.
  - Streaming chunks asynchronously via the worker pool without blocking Member 2's NIO `Selector` thread, and verifying the computed SHA-256 digest before persisting/broadcasting.
  - **Host Ownership Migration Protocol (`OWNERSHIP_TRANSFER` `0x08`):** Serializing and transferring the last 7 days of `Message`, `FileRecord`, and `RoomMember` state over TCP to the new host before the old host steps down, plus handling host pause/resume state on unexpected disconnect.

## 3. Responsibilities (JavaFX, Services & Data)
- **`GroupFileService`:** Enforces the 25 MB limit, generates UUID filenames on disk, computes/verifies SHA-256, and coordinates chunked upload/download over TCP 5000.
- **`RetentionCleanupJob`:** Scheduled background task on the host that deletes group `Message` and `FileRecord` entries (and unreferenced disk files) older than 7 days.
- **`OwnershipService`:** Implements host pause/resume detection and the `OWNERSHIP_OFFER` -> history snapshot transfer -> `OWNERSHIP_ACK` -> `HOST_CHANGED` broadcast flow.
- **JavaFX UI Tasks:**
  - Group file upload button, transfer progress bar, and file attachment cards in group chat.
  - "Transfer Ownership & Leave" modal for the Room Host.
- **H2 / JPA Entities:** `FileRecord` (group files with `recipient_id = null`), plus snapshot export/import queries for `Message`, `FileRecord`, and `RoomMember`.

## 4. Interface Contracts with Other Members
- **Consumes from Member 2 (`TCP 5000`):** Registers `0x04` (`FILE_META`), `0x05` (`FILE_CHUNK`), and `0x08` (`OWNERSHIP_TRANSFER`) handlers on `NioControlServer` / `NioControlClient`.
- **Provides to Member 5 (`HTTP 8080` & Saved Area):** Local `stored_path` and `FileRecord` metadata so Member 5 can stream group files via HTTP 8080 or snapshot them into a user's local Saved area before 7-day cleanup.

## 5. Testing & Verification Checklist
- [ ] Upload a 25 MB file to a room and verify SHA-256 matches on all receiving members; verify a 26 MB file is rejected before transfer.
- [ ] Simulate a corrupted chunk and verify SHA-256 check rejects the file.
- [ ] Run the 7-day cleanup job with backdated records and verify old group items are deleted while recent items remain.
- [ ] Transfer ownership from Host A to Member B, verify 7-day history appears on B, and confirm A leaves cleanly.
