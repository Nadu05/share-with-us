package com.sharewithus.auth;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.prefs.Preferences;

/**
 * Persists "Remember on this device" username and userId locally via Java Preferences,
 * keyed by datasource URL so multi-instance testing with separate DBs stays isolated.
 */
@Component
public class RememberMeStore {

    private static final String KEY_LAST_USERNAME = "lastUsername";
    private static final String KEY_REMEMBER_ENABLED = "rememberEnabled";
    private static final String KEY_REMEMBERED_USER_ID = "rememberedUserId";

    private final Preferences prefs;

    @Autowired
    public RememberMeStore(@Value("${spring.datasource.url:jdbc:h2:file:./data/sharewithus}") String datasourceUrl) {
        this(Preferences.userNodeForPackage(RememberMeStore.class).node(profileNodeKey(datasourceUrl)));
    }

    RememberMeStore(Preferences prefs) {
        this.prefs = prefs;
    }

    public void saveRemembered(String userId, String displayName) {
        prefs.put(KEY_LAST_USERNAME, displayName);
        prefs.putBoolean(KEY_REMEMBER_ENABLED, true);
        prefs.put(KEY_REMEMBERED_USER_ID, userId);
    }

    public void saveLastUsernameOnly(String displayName) {
        prefs.put(KEY_LAST_USERNAME, displayName);
        prefs.putBoolean(KEY_REMEMBER_ENABLED, false);
        prefs.remove(KEY_REMEMBERED_USER_ID);
    }

    public void clearRememberedSession() {
        prefs.putBoolean(KEY_REMEMBER_ENABLED, false);
        prefs.remove(KEY_REMEMBERED_USER_ID);
    }

    public Optional<String> getRememberedUserId() {
        if (!prefs.getBoolean(KEY_REMEMBER_ENABLED, false)) {
            return Optional.empty();
        }
        String userId = prefs.get(KEY_REMEMBERED_USER_ID, "").trim();
        return userId.isEmpty() ? Optional.empty() : Optional.of(userId);
    }

    public Optional<String> getLastUsername() {
        String username = prefs.get(KEY_LAST_USERNAME, "").trim();
        return username.isEmpty() ? Optional.empty() : Optional.of(username);
    }

    public boolean isRememberEnabled() {
        return prefs.getBoolean(KEY_REMEMBER_ENABLED, false);
    }

    private static String profileNodeKey(String datasourceUrl) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(datasourceUrl.getBytes(StandardCharsets.UTF_8));
            return "profile-" + HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            return "profile-default";
        }
    }
}
