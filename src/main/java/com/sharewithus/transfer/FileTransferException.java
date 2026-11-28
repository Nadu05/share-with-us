package com.sharewithus.transfer;

/**
 * Base exception for file transfer operations.
 */
public class FileTransferException extends RuntimeException {

    public FileTransferException(String message) {
        super(message);
    }

    public FileTransferException(String message, Throwable cause) {
        super(message, cause);
    }
}
