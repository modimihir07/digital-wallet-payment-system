package com.wallet.exception;

/**
 * Thrown when an authenticated caller attempts to access or transfer from
 * a resource they do not own.
 */
public class ForbiddenException extends RuntimeException {

    /**
     * Creates a forbidden exception.
     *
     * @param message detail message
     */
    public ForbiddenException(String message) {
        super(message);
    }
}
