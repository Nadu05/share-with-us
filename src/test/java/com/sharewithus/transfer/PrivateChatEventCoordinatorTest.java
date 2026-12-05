package com.sharewithus.transfer;

import com.sharewithus.common.UserSession;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import javax.net.ssl.SSLSocket;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PrivateChatEventCoordinatorTest {

    @SuppressWarnings("unchecked")
    private static ObjectProvider<PeerTrustApprovalHandler> trustProvider() {
        return mock(ObjectProvider.class);
    }

    @Test
    void persistsIncomingTextEvenWhenNoViewObserverIsRegistered() {
        PrivateMessageHistoryService history = mock(PrivateMessageHistoryService.class);
        PrivateChatService service = mock(PrivateChatService.class);
        PrivateChatEventCoordinator coordinator =
                new PrivateChatEventCoordinator(history, trustProvider());
        coordinator.attach(service, new UserSession("recipient", "Recipient", "recipient"));

        coordinator.onPrivateTextReceived(mock(SSLSocket.class), "sender", "hello");

        verify(history).recordReceived("sender", "recipient", "hello");
        verify(service).setStatusListener(coordinator);
        coordinator.detach(service);
    }

    @Test
    void notifiesObserverOfHistoryFailureWithoutReportingMessageAsReceived() {
        PrivateMessageHistoryService history = mock(PrivateMessageHistoryService.class);
        when(history.recordReceived("sender", "recipient", "hello"))
                .thenThrow(new IllegalStateException("database unavailable"));
        PrivateChatService service = mock(PrivateChatService.class);
        PrivateChatService.StatusListener observer = mock(PrivateChatService.StatusListener.class);
        PrivateChatEventCoordinator coordinator =
                new PrivateChatEventCoordinator(history, trustProvider());
        coordinator.attach(service, new UserSession("recipient", "Recipient", "recipient"));
        coordinator.addObserver(observer);
        SSLSocket socket = mock(SSLSocket.class);

        coordinator.onPrivateTextReceived(socket, "sender", "hello");

        verify(observer).onPrivateTextHistoryFailure(
                socket, "sender", "database unavailable");
        verify(observer, never()).onPrivateTextReceived(socket, "sender", "hello");
        coordinator.detach(service);
    }

    @Test
    void detachingCancelsPendingTrustApproval() {
        ObjectProvider<PeerTrustApprovalHandler> provider = trustProvider();
        PeerTrustApprovalHandler handler = mock(PeerTrustApprovalHandler.class);
        CompletableFuture<Boolean> pending = new CompletableFuture<>();
        when(provider.getIfAvailable()).thenReturn(handler);
        when(handler.requestPeerTrust("sender", "fingerprint", null)).thenReturn(pending);
        PrivateChatService service = mock(PrivateChatService.class);
        PrivateChatEventCoordinator coordinator =
                new PrivateChatEventCoordinator(mock(PrivateMessageHistoryService.class), provider);
        coordinator.attach(service, new UserSession("recipient", "Recipient", "recipient"));
        coordinator.requestPeerTrust("sender", "fingerprint", null);

        coordinator.detach(service);

        assertThat(pending).isCancelled();
        verify(service).removeStatusListener(coordinator);
    }
}
