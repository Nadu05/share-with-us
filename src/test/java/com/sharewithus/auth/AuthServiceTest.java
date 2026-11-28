package com.sharewithus.auth;

import com.sharewithus.common.UserSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:auth_service_test;DB_CLOSE_DELAY=-1"
})
class AuthServiceTest {

    @Autowired
    private AuthService authService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private RememberMeStore rememberMeStore;

    @BeforeEach
    void setUp() {
        authService.signOut();
        rememberMeStore.clearRememberedSession();
        userRepository.deleteAll();
    }

    @Test
    void registerSamAndLoginCaseInsensitive() {
        UserSession registered = authService.register("Sam", "secret123", false);

        assertThat(registered.displayName()).isEqualTo("Sam");
        assertThat(registered.usernameNormalized()).isEqualTo("sam");
        assertThat(authService.isAuthenticated()).isTrue();

        authService.signOut();
        assertThat(authService.isAuthenticated()).isFalse();

        UserSession loggedIn = authService.login("sam", "secret123", false);
        assertThat(loggedIn.userId()).isEqualTo(registered.userId());
        assertThat(loggedIn.displayName()).isEqualTo("Sam");
        assertThat(loggedIn.usernameNormalized()).isEqualTo("sam");
    }

    @Test
    void rejectsDuplicateCaseInsensitiveUsername() {
        authService.register("Sam", "secret123", false);

        assertThatThrownBy(() -> authService.register("SAM", "otherpass", false))
                .isInstanceOf(AuthException.class)
                .satisfies(ex -> assertThat(((AuthException) ex).getField())
                        .isEqualTo(AuthException.Field.USERNAME));
    }

    @Test
    void rejectsShortUsernameAndShortOrBlankPassword() {
        assertThatThrownBy(() -> authService.register("Sa", "secret123", false))
                .isInstanceOf(AuthException.class)
                .satisfies(ex -> assertThat(((AuthException) ex).getField())
                        .isEqualTo(AuthException.Field.USERNAME));

        assertThatThrownBy(() -> authService.register("  ab  ", "secret123", false))
                .isInstanceOf(AuthException.class)
                .satisfies(ex -> assertThat(((AuthException) ex).getField())
                        .isEqualTo(AuthException.Field.USERNAME));

        assertThatThrownBy(() -> authService.register("Alice", "12345", false))
                .isInstanceOf(AuthException.class)
                .satisfies(ex -> assertThat(((AuthException) ex).getField())
                        .isEqualTo(AuthException.Field.PASSWORD));

        assertThatThrownBy(() -> authService.register("Alice", "      ", false))
                .isInstanceOf(AuthException.class)
                .satisfies(ex -> assertThat(((AuthException) ex).getField())
                        .isEqualTo(AuthException.Field.PASSWORD));
    }

    @Test
    void rejectsInvalidPasswordOnLogin() {
        authService.register("Alice", "secret123", false);
        authService.signOut();

        assertThatThrownBy(() -> authService.login("alice", "wrongpass", false))
                .isInstanceOf(AuthException.class)
                .satisfies(ex -> assertThat(((AuthException) ex).getField())
                        .isEqualTo(AuthException.Field.GENERAL));
    }

    @Test
    void rememberOnThisDeviceRestoresSessionUntilSignOut() {
        UserSession created = authService.register("Bob", "pass1234", true);
        assertThat(authService.isRememberMeEnabled()).isTrue();

        Optional<UserSession> restored = authService.tryRestoreRememberedSession();
        assertThat(restored).contains(created);

        authService.signOut();
        assertThat(authService.isRememberMeEnabled()).isFalse();
        assertThat(authService.tryRestoreRememberedSession()).isEmpty();
    }

    @Test
    void notifiesSessionListenersOnLoginAndSignOut() {
        AtomicReference<Optional<UserSession>> observed = new AtomicReference<>();
        authService.addSessionListener(observed::set);

        UserSession session = authService.register("Clara", "pass1234", false);
        assertThat(observed.get()).contains(session);

        authService.signOut();
        assertThat(observed.get()).isEmpty();
    }
}
