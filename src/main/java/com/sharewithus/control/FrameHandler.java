package com.sharewithus.control;

/**
 * Callback interface for handling decoded TCP 5000 frames on a worker thread.
 * Members 3, 4, and 5 register implementations for their assigned MessageType codes.
 */
@FunctionalInterface
public interface FrameHandler {
    void handle(PeerSession session, Frame frame);
}
