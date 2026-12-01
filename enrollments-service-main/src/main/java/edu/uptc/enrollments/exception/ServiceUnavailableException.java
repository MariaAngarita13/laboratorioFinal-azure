package edu.uptc.enrollments.exception;

/** 503: otro módulo no respondió. Nunca debe verse como 500. */
public class ServiceUnavailableException extends RuntimeException {
    public ServiceUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
