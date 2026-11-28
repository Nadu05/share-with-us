package com.sharewithus.auth;

import com.sharewithus.common.SessionProvider;
import com.sharewithus.common.UserSession;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Local authentication and session management (BCrypt + case-insensitive username).
 */
@Service
public class AuthService implements SessionProvider {

    public static final int MIN_USERNAME_LENGTH = 3;
    public static final int MAX_USERNAME_LENGTH = 64;
    public static final int MIN_PASSWORD_LENGTH = 6;

    private final UserRepository userRepository;
    private final RememberMeStore rememberMeStore;
    private final BCryptPasswordEncoder passwordEncoder = new BCryptPasswordEncoder();
    private final List<Consumer<Optional<UserSession>>> sessionListeners = new CopyOnWriteArrayList<>();

    private volatile UserSession currentSession;

    public AuthService(UserRepository userRepository, RememberMeStore rememberMeStore) {
        this.userRepository = userRepository;
        this.rememberMeStore = rememberMeStore;
    }

    @Transactional
    public UserSession register(String rawUsername, String rawPassword, boolean rememberOnDevice) {
        String displayName = validateAndNormalizeDisplayName(rawUsername);
        String password = validatePassword(rawPassword);
        String normalized = displayName.toLowerCase(Locale.ROOT);

        if (userRepository.existsByUsernameNormalized(normalized)) {
            throw new AuthException(AuthException.Field.USERNAME,
                    "An account with that username already exists (usernames are case-insensitive).");
        }

        String hash = passwordEncoder.encode(password);
        User user = userRepository.save(new User(normalized, displayName, hash));
        return establishSession(user, rememberOnDevice);
    }

    @Transactional(readOnly = true)
    public UserSession login(String rawUsername, String rawPassword, boolean rememberOnDevice) {
        String displayName = validateAndNormalizeDisplayName(rawUsername);
        String password = validatePassword(rawPassword);
        String normalized = displayName.toLowerCase(Locale.ROOT);

        User user = userRepository.findByUsernameNormalized(normalized)
                .orElseThrow(() -> new AuthException(AuthException.Field.GENERAL,
                        "Invalid username or password."));

        if (!passwordEncoder.matches(password, user.getPasswordHash())) {
            throw new AuthException(AuthException.Field.GENERAL,
                    "Invalid username or password.");
        }

        return establishSession(user, rememberOnDevice);
    }

    @Transactional(readOnly = true)
    public Optional<UserSession> tryRestoreRememberedSession() {
        Optional<String> rememberedId = rememberMeStore.getRememberedUserId();
        if (rememberedId.isEmpty()) {
            return Optional.empty();
        }
        Optional<User> userOpt = userRepository.findById(rememberedId.get());
        if (userOpt.isEmpty()) {
            rememberMeStore.clearRememberedSession();
            return Optional.empty();
        }
        User user = userOpt.get();
        UserSession session = new UserSession(user.getId(), user.getDisplayName(), user.getUsernameNormalized());
        setCurrentSession(session);
        return Optional.of(session);
    }

    public void signOut() {
        rememberMeStore.clearRememberedSession();
        setCurrentSession(null);
    }

    public Optional<String> getRememberedDisplayUsername() {
        return rememberMeStore.getLastUsername();
    }

    public boolean isRememberMeEnabled() {
        return rememberMeStore.isRememberEnabled();
    }

    @Override
    public Optional<UserSession> getCurrentUser() {
        return Optional.ofNullable(currentSession);
    }

    @Override
    public void addSessionListener(Consumer<Optional<UserSession>> listener) {
        if (listener != null) {
            sessionListeners.add(listener);
        }
    }

    @Override
    public void removeSessionListener(Consumer<Optional<UserSession>> listener) {
        sessionListeners.remove(listener);
    }

    private UserSession establishSession(User user, boolean rememberOnDevice) {
        UserSession session = new UserSession(user.getId(), user.getDisplayName(), user.getUsernameNormalized());
        if (rememberOnDevice) {
            rememberMeStore.saveRemembered(user.getId(), user.getDisplayName());
        } else {
            rememberMeStore.saveLastUsernameOnly(user.getDisplayName());
        }
        setCurrentSession(session);
        return session;
    }

    private void setCurrentSession(UserSession session) {
        this.currentSession = session;
        Optional<UserSession> opt = Optional.ofNullable(session);
        for (Consumer<Optional<UserSession>> listener : sessionListeners) {
            listener.accept(opt);
        }
    }

    private static String validateAndNormalizeDisplayName(String rawUsername) {
        String trimmed = rawUsername == null ? "" : rawUsername.trim();
        if (trimmed.length() < MIN_USERNAME_LENGTH) {
            throw new AuthException(AuthException.Field.USERNAME,
                    "Username must be at least " + MIN_USERNAME_LENGTH + " characters.");
        }
        if (trimmed.length() > MAX_USERNAME_LENGTH) {
            throw new AuthException(AuthException.Field.USERNAME,
                    "Username cannot exceed " + MAX_USERNAME_LENGTH + " characters.");
        }
        if (trimmed.chars().anyMatch(Character::isISOControl)) {
            throw new AuthException(AuthException.Field.USERNAME,
                    "Username cannot contain control characters.");
        }
        return trimmed;
    }

    private static String validatePassword(String rawPassword) {
        if (rawPassword == null || rawPassword.isBlank() || rawPassword.length() < MIN_PASSWORD_LENGTH) {
            throw new AuthException(AuthException.Field.PASSWORD,
                    "Password must be at least " + MIN_PASSWORD_LENGTH + " characters.");
        }
        return rawPassword;
    }
}
