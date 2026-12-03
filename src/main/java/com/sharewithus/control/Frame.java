package com.sharewithus.control;

import com.sharewithus.common.MessageType;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Decoded wire frame for TCP 5000 length-prefixed NIO communication.
 */
public record Frame(MessageType type, byte[] payload) {

    public Frame {
        Objects.requireNonNull(type, "MessageType must not be null");
        payload = payload != null ? payload : new byte[0];
    }

    public static Frame ofText(MessageType type, String utf8Text) {
        byte[] bytes = utf8Text != null ? utf8Text.getBytes(StandardCharsets.UTF_8) : new byte[0];
        return new Frame(type, bytes);
    }

    public String payloadAsUtf8() {
        return new String(payload, StandardCharsets.UTF_8);
    }
}
