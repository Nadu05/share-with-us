package com.sharewithus.transfer;

import com.sharewithus.common.UserSession;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PrivateChatNetworkLifecycleListenerTest {

    @SuppressWarnings("unchecked")
    private static ObjectProvider<PrivateChatService> mockProvider() {
        return mock(ObjectProvider.class);
    }

    private static UserSession authenticatedSession() {
        return new UserSession("user-1", "Test User", "test-user");
    }

    @Test
    void authenticatedStartsTheListenerOnce() throws Exception {
        ObjectProvider<PrivateChatService> provider = mockProvider();
        PrivateChatService service = mock(PrivateChatService.class);
        PrivateChatEventCoordinator coordinator = mock(PrivateChatEventCoordinator.class);
        when(provider.getObject()).thenReturn(service);
        when(service.isRunning()).thenReturn(false);
        PrivateChatNetworkLifecycleListener lifecycle =
                new PrivateChatNetworkLifecycleListener(provider, coordinator);

        lifecycle.onAuthenticated(authenticatedSession(), null);

        verify(service).startForAuthenticatedUser("user-1");
    }

    @Test
    void authenticatedDoesNotStartAnAlreadyRunningListener() throws Exception {
        ObjectProvider<PrivateChatService> provider = mockProvider();
        PrivateChatService service = mock(PrivateChatService.class);
        PrivateChatEventCoordinator coordinator = mock(PrivateChatEventCoordinator.class);
        when(provider.getObject()).thenReturn(service);
        when(service.isRunning()).thenReturn(true);
        PrivateChatNetworkLifecycleListener lifecycle =
                new PrivateChatNetworkLifecycleListener(provider, coordinator);

        lifecycle.onAuthenticated(authenticatedSession(), null);

        verify(service).startForAuthenticatedUser("user-1");
    }

    @Test
    void missingAuthenticatedIdentityDoesNotInitializeTheService() {
        ObjectProvider<PrivateChatService> provider = mockProvider();
        PrivateChatEventCoordinator coordinator = mock(PrivateChatEventCoordinator.class);
        PrivateChatNetworkLifecycleListener lifecycle =
                new PrivateChatNetworkLifecycleListener(provider, coordinator);

        assertThatThrownBy(() -> lifecycle.onAuthenticated(null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("authenticated user session");
        verify(provider, never()).getObject();
    }

    @Test
    void signOutStopsTheLifecycleOwnedListenerWithoutLookingUpAnotherBean() throws Exception {
        ObjectProvider<PrivateChatService> provider = mockProvider();
        PrivateChatService service = mock(PrivateChatService.class);
        PrivateChatEventCoordinator coordinator = mock(PrivateChatEventCoordinator.class);
        when(provider.getObject()).thenReturn(service);
        when(service.isRunning()).thenReturn(false);
        PrivateChatNetworkLifecycleListener lifecycle =
                new PrivateChatNetworkLifecycleListener(provider, coordinator);

        lifecycle.onAuthenticated(authenticatedSession(), null);
        lifecycle.onSignOut();

        verify(service).startForAuthenticatedUser("user-1");
        verify(service).stop();
        verify(provider, never()).getIfAvailable();
    }

    @Test
    void listenerStartupFailureIsSurfaced() throws Exception {
        ObjectProvider<PrivateChatService> provider = mockProvider();
        PrivateChatService service = mock(PrivateChatService.class);
        PrivateChatEventCoordinator coordinator = mock(PrivateChatEventCoordinator.class);
        when(provider.getObject()).thenReturn(service);
        when(service.isRunning()).thenReturn(false);
        org.mockito.Mockito.doThrow(new IOException("port unavailable"))
                .when(service).startForAuthenticatedUser("user-1");
        PrivateChatNetworkLifecycleListener lifecycle =
                new PrivateChatNetworkLifecycleListener(provider, coordinator);

        assertThatThrownBy(() -> lifecycle.onAuthenticated(authenticatedSession(), null))
                .isInstanceOf(IllegalStateException.class)
                .hasCauseInstanceOf(IOException.class);
    }
}
