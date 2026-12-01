package edu.uptc.enrollments.exception;

/** 403: el usuario autenticado no puede actuar sobre este recurso (p. ej. inscribir a otro estudiante). */
public class ForbiddenException extends RuntimeException {
    public ForbiddenException(String message) {
        super(message);
    }
}
