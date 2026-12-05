package com.sharewithus.transfer;

import com.sharewithus.common.UserSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLSocket;

/**
 * Keeps private-chat trust approval and inbound history active for the whole
 * authenticated session while exposing status events to whichever view is open.
 */
@Component
public final class PrivateChatEventCoordinator implements PrivateChatService.StatusListener {

    private static final Logger log = LoggerFactory.getLogger(PrivateChatEventCoordinator.class);

    private final PrivateMessageHistoryService historyService;
    private final ObjectProvider<PeerTrustApprovalHandler> trustApprovalProvider;
    private final CopyOnWriteArraySet<PrivateChatService.StatusListener> observers =
            new CopyOnWriteArraySet<>();
    private final CopyOnWriteArraySet<CompletableFuture<Boolean>> pendingApprovals =
            new CopyOnWriteArraySet<>();
    private final AtomicReference<PrivateChatService> activeService = new AtomicReference<>();
    private volatile String authenticatedUserId;

    public PrivateChatEventCoordinator(
            PrivateMessageHistoryService historyService,
            ObjectProvider<PeerTrustApprovalHandler> trustApprovalProvider) {
        this.historyService = historyService;
        this.trustApprovalProvider = trustApprovalProvider;
    }

    public synchronized void attach(PrivateChatService service, UserSession session) {
        if (service == null || session == null
                || session.userId() == null || session.userId().isBlank()) {
            throw new IllegalArgumentException("An authenticated private-chat session is required");
        }
        PrivateChatService current = activeService.get();
        if (current == service && session.userId().trim().equals(authenticatedUserId)) {
            return;
        }
        if (current != null) {
            throw new IllegalStateException("Private-chat events are already attached to another session");
        }
        authenticatedUserId = session.userId().trim();
        activeService.set(service);
        service.setStatusListener(this);
    }

    public synchronized void detach(PrivateChatService service) {
        if (service == null || !activeService.compareAndSet(service, null)) {
            return;
        }
        service.removeStatusListener(this);
        authenticatedUserId = null;
        for (CompletableFuture<Boolean> approval : pendingApprovals) {
            approval.cancel(false);
        }
        pendingApprovals.clear();
        observers.clear();
    }

    public void addObserver(PrivateChatService.StatusListener observer) {
        if (observer != null) {
            observers.add(observer);
        }
    }

    public void removeObserver(PrivateChatService.StatusListener observer) {
        observers.remove(observer);
    }

    @Override
    public CompletableFuture<Boolean> requestPeerTrust(
            String claimedUserId, String fingerprint, String previousFingerprint) {
        PeerTrustApprovalHandler handler = trustApprovalProvider.getIfAvailable();
        if (handler == null) {
            log.warn("Rejecting peer trust request because the approval UI is unavailable");
            return CompletableFuture.completedFuture(false);
        }
        CompletableFuture<Boolean> approval =
                handler.requestPeerTrust(claimedUserId, fingerprint, previousFingerprint);
        if (approval == null) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("Peer trust approval handler returned no result"));
        }
        pendingApprovals.add(approval);
        approval.whenComplete((accepted, error) -> pendingApprovals.remove(approval));
        return approval;
    }

    @Override
    public void onPrivateTextReceived(SSLSocket socket, String senderId, String text) {
        String recipientId = authenticatedUserId;
        if (recipientId == null || recipientId.isBlank()
                || senderId == null || senderId.isBlank()) {
            onPrivateTextHistoryFailure(socket, senderId,
                    "Authenticated conversation participants are unavailable");
            return;
        }
        try {
            historyService.recordReceived(senderId, recipientId, text);
        } catch (RuntimeException e) {
            log.error("Could not persist an incoming private message", e);
            onPrivateTextHistoryFailure(socket, senderId, safeMessage(e));
            return;
        }
        notifyObservers("incoming text", observer ->
                observer.onPrivateTextReceived(socket, senderId, text));
    }

    @Override
    public void onPrivateTextHistoryFailure(SSLSocket socket, String senderId, String reason) {
        notifyObservers("incoming history failure", observer ->
                observer.onPrivateTextHistoryFailure(socket, senderId, reason));
    }

    @Override public void onConnectionOpened(SSLSocket socket) {
        notifyObservers("connection opened", observer -> observer.onConnectionOpened(socket));
    }
    @Override public void onConnectionClosed(SSLSocket socket) {
        notifyObservers("connection closed", observer -> observer.onConnectionClosed(socket));
    }
    @Override public void onPeerIdentityVerified(SSLSocket socket, String userId, String fingerprint) {
        notifyObservers("peer identity verified",
                observer -> observer.onPeerIdentityVerified(socket, userId, fingerprint));
    }
    @Override public void onTransferInit(SSLSocket socket, PrivateChatService.TransferSummary summary) {
        notifyObservers("transfer initialized",
                observer -> observer.onTransferInit(socket, summary));
    }
    @Override public void onDataChunk(SSLSocket socket, int sequenceNumber) {
        notifyObservers("data chunk", observer -> observer.onDataChunk(socket, sequenceNumber));
    }
    @Override public void onTransferAck(SSLSocket socket, PrivateFrame.AckStatus status) {
        notifyObservers("transfer acknowledgement", observer -> observer.onTransferAck(socket, status));
    }
    @Override public void onTransferComplete(
            SSLSocket socket, PrivateFrame.TransferType type, long encryptedBytes) {
        notifyObservers("transfer complete",
                observer -> observer.onTransferComplete(socket, type, encryptedBytes));
    }
    @Override public void onTransferProgress(
            SSLSocket socket, PrivateChatService.TransferProgress progress) {
        notifyObservers("transfer progress",
                observer -> observer.onTransferProgress(socket, progress));
    }
    @Override public void onPrivateFileReceived(
            SSLSocket socket, PrivateChatService.ReceivedFileSummary summary) {
        notifyObservers("private file received",
                observer -> observer.onPrivateFileReceived(socket, summary));
    }
    @Override public void onProtocolError(SSLSocket socket, String reason) {
        notifyObservers("protocol error", observer -> observer.onProtocolError(socket, reason));
    }

    @PreDestroy
    public void shutdown() {
        PrivateChatService service = activeService.get();
        if (service != null) {
            detach(service);
        }
    }

    private void notifyObservers(
            String event, java.util.function.Consumer<PrivateChatService.StatusListener> callback) {
        for (PrivateChatService.StatusListener observer : observers) {
            try {
                callback.accept(observer);
            } catch (RuntimeException e) {
                log.warn("Private-chat observer failed while handling {}", event, e);
            }
        }
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank()
                ? error.getClass().getSimpleName() : message;
    }
}
