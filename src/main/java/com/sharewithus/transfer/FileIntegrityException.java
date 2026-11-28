package com.sharewithus.transfer;

/**
 * Thrown when SHA-256 integrity verification fails on received file data.
 */
public class FileIntegrityException extends FileTransferException {

    private final String expectedHash;
    private final String actualHash;

    public FileIntegrityException(String message, String expectedHash, String actualHash) {
        super(message);
        this.expectedHash = expectedHash;
        this.actualHash = actualHash;
    }

    public String getExpectedHash() {
        return expectedHash;
    }

    public String getActualHash() {
        return actualHash;
    }
}
