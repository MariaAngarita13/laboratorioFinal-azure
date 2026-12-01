package edu.uptc.enrollments.service;

import edu.uptc.enrollments.dto.response.EnrollmentResponse;

/** Resultado de crear una inscripción; replayed=true cuando se devolvió el resultado de una Idempotency-Key repetida. */
public record CreationResult(EnrollmentResponse response, boolean replayed) {
}
