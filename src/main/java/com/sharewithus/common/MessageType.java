package com.sharewithus.common;

/**
 * Wire protocol message type codes for TCP 5000 length-prefixed NIO framing.
 */
public enum MessageType {
    JOIN_REQUEST((short) 0x01),
    JOIN_RESPONSE((short) 0x02),
    CHAT_MSG((short) 0x03),
    FILE_META((short) 0x04),
    FILE_CHUNK((short) 0x05),
    PEER_LOOKUP((short) 0x06),
    MEMBER_CONTROL((short) 0x07),
    OWNERSHIP_TRANSFER((short) 0x08),
    TOKEN_REQUEST((short) 0x09);

    private final short code;

    MessageType(short code) {
        this.code = code;
    }

    public short getCode() {
        return code;
    }

    public static MessageType fromCode(short code) {
        for (MessageType type : values()) {
            if (type.code == code) {
                return type;
            }
        }
        throw new IllegalArgumentException("Unknown message type code: 0x" + Integer.toHexString(code));
    }
}
