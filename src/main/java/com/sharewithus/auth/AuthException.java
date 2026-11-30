package com.sharewithus.auth;

/**
 * Validation or authentication failure carrying the target UI field for inline feedback.
 */
public class AuthException extends RuntimeException {

    public enum Field {
        USERNAME,
        PASSWORD,
        GENERAL
    }

    private final Field field;

    public AuthException(Field field, String message) {
        super(message);
        this.field = field;
    }

    public Field getField() {
        return field;
    }
}
