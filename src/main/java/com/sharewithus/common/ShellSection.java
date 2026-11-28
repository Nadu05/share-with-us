package com.sharewithus.common;

/**
 * Top-level navigation sections hosted inside Member 5's MainWindow shell.
 */
public enum ShellSection {
    DISCOVERY("Discovery", "LAN Room Discovery • UDP 5002"),
    ACTIVE_ROOMS("Active Rooms", "Group Chat & Files • TCP 5000"),
    DIRECT_CHATS("Direct Chats", "Private P2P Encrypted • TCP 5001"),
    SAVED_AREA("Saved Area", "Local Snapshots & HTTP 8080");

    private final String title;
    private final String subtitle;

    ShellSection(String title, String subtitle) {
        this.title = title;
        this.subtitle = subtitle;
    }

    public String getTitle() {
        return title;
    }

    public String getSubtitle() {
        return subtitle;
    }
}
