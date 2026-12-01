package edu.uptc.enrollments.exception;

/** Otro módulo respondió 404 para el recurso consultado. */
public class RemoteResourceNotFoundException extends RuntimeException {
    public RemoteResourceNotFoundException(String message) {
        super(message);
    }
}
