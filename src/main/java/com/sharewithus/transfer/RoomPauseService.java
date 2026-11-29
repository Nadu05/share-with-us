package com.sharewithus.transfer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Tracks room pause and resume states during unexpected host disconnects and reconnections.
 * Prevents group chat and file transfers while the host is disconnected.
 */
@Service
public class RoomPauseService {

    private static final Logger log = LoggerFactory.getLogger(RoomPauseService.class);

    public interface RoomPauseListener {
        void onRoomPauseStateChanged(String roomId, boolean isPaused);
    }

    private final Map<String, Boolean> pausedRooms = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<RoomPauseListener> listeners = new CopyOnWriteArrayList<>();

    public void addListener(RoomPauseListener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void removeListener(RoomPauseListener listener) {
        listeners.remove(listener);
    }

    public boolean isRoomPaused(String roomId) {
        if (roomId == null) {
            return false;
        }
        return Boolean.TRUE.equals(pausedRooms.get(roomId.trim()));
    }

    /**
     * Called when host unexpectedly disconnects.
     * Transitions room into paused state, preventing group sends.
     */
    public void pauseRoom(String roomId) {
        Objects.requireNonNull(roomId, "roomId must not be null");
        String cleanId = roomId.trim();
        Boolean previous = pausedRooms.put(cleanId, true);
        if (!Boolean.TRUE.equals(previous)) {
            log.warn("Room {} is PAUSED: Host disconnected. Group sends suspended.", cleanId);
            notifyListeners(cleanId, true);
        }
    }

    /**
     * Called when host reconnects.
     * Resumes normal room operations.
     */
    public void resumeRoom(String roomId) {
        Objects.requireNonNull(roomId, "roomId must not be null");
        String cleanId = roomId.trim();
        Boolean removed = pausedRooms.remove(cleanId);
        if (Boolean.TRUE.equals(removed)) {
            log.info("Room {} is RESUMED: Host reconnected.", cleanId);
            notifyListeners(cleanId, false);
        }
    }

    /**
     * Validates that group transfers or messages can be sent.
     * Throws IllegalStateException if the room is currently paused.
     */
    public void validateCanSendInRoom(String roomId) {
        if (isRoomPaused(roomId)) {
            throw new IllegalStateException("Room " + roomId + " is currently paused: waiting for host to reconnect.");
        }
    }

    private void notifyListeners(String roomId, boolean isPaused) {
        for (RoomPauseListener listener : listeners) {
            try {
                listener.onRoomPauseStateChanged(roomId, isPaused);
            } catch (Exception ex) {
                log.warn("Error notifying RoomPauseListener: {}", ex.getMessage());
            }
        }
    }
}
