package com.sharewithus.transfer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RoomPauseServiceTest {

    private RoomPauseService roomPauseService;

    @BeforeEach
    void setUp() {
        roomPauseService = new RoomPauseService();
    }

    @Test
    void shouldTrackPauseAndResumeLifecycle() {
        String roomId = "room-test-pause";
        assertThat(roomPauseService.isRoomPaused(roomId)).isFalse();

        AtomicBoolean notifiedPaused = new AtomicBoolean(false);
        roomPauseService.addListener((rid, paused) -> {
            if (roomId.equals(rid)) {
                notifiedPaused.set(paused);
            }
        });

        // Pause
        roomPauseService.pauseRoom(roomId);
        assertThat(roomPauseService.isRoomPaused(roomId)).isTrue();
        assertThat(notifiedPaused.get()).isTrue();

        // Validate sending blocked
        assertThatThrownBy(() -> roomPauseService.validateCanSendInRoom(roomId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("waiting for host to reconnect");

        // Resume
        roomPauseService.resumeRoom(roomId);
        assertThat(roomPauseService.isRoomPaused(roomId)).isFalse();
        assertThat(notifiedPaused.get()).isFalse();

        // Sending now allowed
        roomPauseService.validateCanSendInRoom(roomId);
    }
}
