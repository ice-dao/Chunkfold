package dev.chunkfold.core.anvil;

public final class UnsupportedCompressionException extends RuntimeException {
    private final int scheme;

    public UnsupportedCompressionException(int scheme, String message) {
        super(message);
        this.scheme = scheme;
    }

    public int scheme() {
        return scheme;
    }
}
