package io.github.flowerjvm.flower.action.runtime.persistence.jdbc;

/**
 * Indicates that durable duplicate reservation state could not be read or changed safely.
 */
public final class DuplicateActionStoreException extends RuntimeException {
    public DuplicateActionStoreException(String message) {
        super(message);
    }

    public DuplicateActionStoreException(String message, Throwable cause) {
        super(message, cause);
    }
}
