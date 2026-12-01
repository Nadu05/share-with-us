package com.sharewithus.ui;

import com.sharewithus.common.ShellSection;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Holds the recipient selected for the next Direct Chats conversation, bridging
 * the gap until Member 5's navigation contract can carry a recipient payload.
 *
 * <p>Selection code calls
 * {@link #set(String, String, ShellSection)} with the chosen member's identity
 * and return section immediately before navigating to {@code DIRECT_CHATS}.
 * The view registrar consumes the navigation once; standalone conversation
 * loads retain {@link #consume()} as a compatibility fallback.
 */
@Component
public class PrivateChatRecipientSelection {

    private final AtomicReference<PendingNavigation> pending = new AtomicReference<>();

    public void set(String userId, String displayName) {
        set(userId, displayName, ShellSection.DIRECT_CHATS);
    }

    public void set(String userId, String displayName, ShellSection returnSection) {
        pending.set(new PendingNavigation(
                new Selection(userId, displayName),
                returnSection == null ? ShellSection.DIRECT_CHATS : returnSection));
    }

    /** Returns the pending recipient and its navigation return target, clearing both atomically. */
    public PendingNavigation consumeNavigation() {
        return pending.getAndSet(null);
    }

    /** Returns the pending selection and clears its navigation metadata atomically. */
    public Selection consume() {
        PendingNavigation navigation = consumeNavigation();
        return navigation == null ? null : navigation.selection();
    }

    public record Selection(String userId, String displayName) { }

    public record PendingNavigation(Selection selection, ShellSection returnSection) { }
}
