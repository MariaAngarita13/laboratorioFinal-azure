package edu.uptc.enrollments.exception;

/** 422: la solicitud es válida pero referencia algo que no existe o está INACTIVO. */
public class UnprocessableEntityException extends RuntimeException {
    public UnprocessableEntityException(String message) {
        super(message);
    }
}
