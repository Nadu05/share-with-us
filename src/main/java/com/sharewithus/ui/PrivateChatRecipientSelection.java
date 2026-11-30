package com.sharewithus.ui;

import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Holds the recipient selected for the next Direct Chats view, bridging the
 * gap until Member 5's navigation contract can carry a recipient payload.
 *
 * <p>Usage contract (for Member 5/Member 2 selection code): call
 * {@link #set} with the chosen member's identity immediately before
 * navigating to {@code DIRECT_CHATS}; the freshly loaded
 * {@link PrivateChatController} consumes it once via {@link #consume()}.
 * A stale selection is cleared on consumption so reopening Direct Chats
 * without a new selection shows "none selected" rather than a wrong peer.</p>
 */
@Component
public class PrivateChatRecipientSelection {

    private final AtomicReference<Selection> pending = new AtomicReference<>();

    public void set(String userId, String displayName) {
        pending.set(new Selection(userId, displayName));
    }

    /** Returns the pending selection and clears it atomically. */
    public Selection consume() {
        return pending.getAndSet(null);
    }

    public record Selection(String userId, String displayName) { }
}
