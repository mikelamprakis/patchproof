package dev.patchproof.advisory;

public class OsvUnavailableException extends RuntimeException {
    public OsvUnavailableException(String message) {
        super(message);
    }
}
