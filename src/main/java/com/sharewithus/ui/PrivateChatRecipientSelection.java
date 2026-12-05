package com.sharewithus.ui;

import com.sharewithus.common.ShellSection;
import com.sharewithus.transfer.PrivateChatInitiationContext;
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
        set(userId, displayName, ShellSection.DIRECT_CHATS,
                PrivateChatInitiationContext.ROOMLESS_DIRECT_CHAT);
    }

    public void set(String userId, String displayName, ShellSection returnSection) {
        set(userId, displayName, returnSection,
                returnSection == ShellSection.ACTIVE_ROOMS
                        ? PrivateChatInitiationContext.ROOM_PRIVATE_DM
                        : PrivateChatInitiationContext.ROOMLESS_DIRECT_CHAT);
    }

    public void set(String userId, String displayName, ShellSection returnSection,
                    PrivateChatInitiationContext context) {
        pending.set(new PendingNavigation(
                new Selection(userId, displayName, context),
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

    public record Selection(String userId, String displayName,
                            PrivateChatInitiationContext context) {
        public Selection(String userId, String displayName) {
            this(userId, displayName, PrivateChatInitiationContext.ROOMLESS_DIRECT_CHAT);
        }

        public Selection {
            if (context == null) {
                context = PrivateChatInitiationContext.ROOMLESS_DIRECT_CHAT;
            }
        }
    }

    public record PendingNavigation(Selection selection, ShellSection returnSection) { }
}
