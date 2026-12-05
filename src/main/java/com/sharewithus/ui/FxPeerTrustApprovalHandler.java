package com.sharewithus.ui;

import com.sharewithus.common.ShellHost;
import com.sharewithus.common.ShellSection;
import com.sharewithus.discovery.PresenceService;
import com.sharewithus.discovery.model.PeerStatus;
import com.sharewithus.transfer.PeerTrustApprovalHandler;
import com.sharewithus.transfer.PeerTrustStore;
import javafx.application.Platform;
import javafx.scene.control.Alert;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.stage.Modality;
import javafx.stage.Window;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

@Component
public final class FxPeerTrustApprovalHandler implements PeerTrustApprovalHandler {

    private static final Logger log = LoggerFactory.getLogger(FxPeerTrustApprovalHandler.class);
    private final Map<CompletableFuture<Boolean>, Alert> pendingDialogs =
            new ConcurrentHashMap<>();
    private final ObjectProvider<PrivateChatRecipientSelection> recipientSelectionProvider;
    private final ObjectProvider<ShellHost> shellHostProvider;
    private final ObjectProvider<PresenceService> presenceProvider;

    public FxPeerTrustApprovalHandler(
            ObjectProvider<PrivateChatRecipientSelection> recipientSelectionProvider,
            ObjectProvider<ShellHost> shellHostProvider,
            ObjectProvider<PresenceService> presenceProvider) {
        this.recipientSelectionProvider = recipientSelectionProvider;
        this.shellHostProvider = shellHostProvider;
        this.presenceProvider = presenceProvider;
    }

    @Override
    public CompletableFuture<Boolean> requestPeerTrust(
            String claimedUserId, String fingerprint, String previousFingerprint) {
        CompletableFuture<Boolean> approval = new CompletableFuture<>();
        approval.whenComplete((accepted, error) -> {
            closeDialog(approval);
            if (Boolean.TRUE.equals(accepted)) {
                openApprovedPeerChat(claimedUserId);
            }
        });
        if (!runOnFxThread(() -> showDialog(
                approval, claimedUserId, fingerprint, previousFingerprint))) {
            log.warn("Rejecting peer trust request because JavaFX is unavailable");
            approval.complete(false);
        }
        return approval;
    }

    int pendingDialogCount() {
        return pendingDialogs.size();
    }

    private void showDialog(
            CompletableFuture<Boolean> approval,
            String claimedUserId,
            String fingerprint,
            String previousFingerprint) {
        if (approval.isDone()) {
            return;
        }

        boolean replacing = previousFingerprint != null;
        String details = replacing
                ? "The pinned certificate has changed. Compare the new fingerprint through a separate trusted channel before replacing it."
                : "This is first contact. Compare the fingerprint through a separate trusted channel before trusting it. A Discovery username alone does not verify identity.";
        details += "\n\nClaimed user ID: " + claimedUserId
                + "\nPresented SHA-256 fingerprint:\n"
                + PeerTrustStore.formatFingerprint(fingerprint);
        if (replacing) {
            details += "\nPreviously pinned fingerprint:\n"
                    + PeerTrustStore.formatFingerprint(previousFingerprint);
        }

        Alert alert = new Alert(Alert.AlertType.CONFIRMATION);
        alert.setTitle("Verify private-chat peer");
        alert.setHeaderText("Certificate pin approval required");
        alert.setContentText(details);
        alert.initModality(Modality.APPLICATION_MODAL);
        ButtonType trustButton = new ButtonType(
                replacing ? "Replace Pin" : "Trust Certificate",
                ButtonBar.ButtonData.OK_DONE);
        alert.getButtonTypes().setAll(trustButton, ButtonType.CANCEL);
        Window.getWindows().stream()
                .filter(Window::isShowing)
                .findFirst()
                .ifPresent(alert::initOwner);

        pendingDialogs.put(approval, alert);
        alert.setOnHidden(event -> {
            pendingDialogs.remove(approval, alert);
            approval.complete(trustButton.equals(alert.getResult()));
        });
        if (approval.isDone()) {
            closeDialog(approval);
            return;
        }
        try {
            alert.show();
        } catch (RuntimeException e) {
            pendingDialogs.remove(approval, alert);
            approval.completeExceptionally(e);
        }
    }

    /**
     * After an explicit approval, opens the approved peer's Direct Chats
     * conversation through the standard pending-selection navigation contract.
     * The peer ID comes only from the trust request itself — never inferred
     * from the currently open chat.
     */
    void openApprovedPeerChat(String claimedUserId) {
        if (claimedUserId == null || claimedUserId.isBlank()) {
            return;
        }
        String userId = claimedUserId.trim();
        PrivateChatRecipientSelection selection = recipientSelectionProvider.getIfAvailable();
        ShellHost shellHost = shellHostProvider.getIfAvailable();
        if (selection == null || shellHost == null) {
            return;
        }
        selection.set(userId, resolveDisplayName(userId));
        shellHost.navigateTo(ShellSection.DIRECT_CHATS);
    }

    private String resolveDisplayName(String userId) {
        PresenceService presence = presenceProvider.getIfAvailable();
        PeerStatus peer = presence == null ? null
                : presence.getPeerStatus(userId).orElse(null);
        return peer != null && peer.username() != null && !peer.username().isBlank()
                ? peer.username() : userId;
    }

    private void closeDialog(CompletableFuture<Boolean> approval) {
        Alert alert = pendingDialogs.get(approval);
        if (alert == null) {
            return;
        }
        if (!runOnFxThread(() -> {
            if (alert.isShowing()) {
                alert.close();
            } else {
                pendingDialogs.remove(approval, alert);
            }
        })) {
            pendingDialogs.remove(approval, alert);
        }
    }

    private static boolean runOnFxThread(Runnable action) {
        if (Platform.isFxApplicationThread()) {
            action.run();
            return true;
        }
        try {
            Platform.runLater(action);
            return true;
        } catch (IllegalStateException e) {
            return false;
        }
    }
}
