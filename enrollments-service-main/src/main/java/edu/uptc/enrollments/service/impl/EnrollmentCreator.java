package edu.uptc.enrollments.service.impl;

import edu.uptc.enrollments.client.CourseInfo;
import edu.uptc.enrollments.dto.request.CreateEnrollmentRequest;
import edu.uptc.enrollments.dto.response.EnrollmentResponse;
import edu.uptc.enrollments.entity.Enrollment;
import edu.uptc.enrollments.entity.EnrollmentStatus;
import edu.uptc.enrollments.entity.EnrollmentStatusHistory;
import edu.uptc.enrollments.exception.BusinessRuleException;
import edu.uptc.enrollments.exception.UnprocessableEntityException;
import edu.uptc.enrollments.mapper.EnrollmentMapper;
import edu.uptc.enrollments.repository.CourseSeatRepository;
import edu.uptc.enrollments.repository.EnrollmentRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Optional;

/**
 * Parte transaccional de la inscripción (A2). Todo lo que hay aquí vive en una sola transacción
 * de enrollments_db: el descuento del cupo y la fila de la inscripción se confirman o se deshacen juntos.
 * No hace llamadas HTTP: así no se mantiene una conexión de base de datos abierta esperando a otro módulo.
 */
@Service
public class EnrollmentCreator {

    private final EnrollmentRepository enrollmentRepository;
    private final CourseSeatRepository seatRepository;
    private final EnrollmentMapper enrollmentMapper;

    public EnrollmentCreator(EnrollmentRepository enrollmentRepository,
                             CourseSeatRepository seatRepository,
                             EnrollmentMapper enrollmentMapper) {
        this.enrollmentRepository = enrollmentRepository;
        this.seatRepository = seatRepository;
        this.enrollmentMapper = enrollmentMapper;
    }

    @Transactional
    public Enrollment create(CreateEnrollmentRequest request, String idempotencyKey, CourseInfo course) {
        if (enrollmentRepository.existsByStudentIdAndCourseIdAndPeriod(
                request.studentId(), request.courseId(), request.period())) {
            throw new BusinessRuleException(String.format(
                    "Student %d is already enrolled in course %d for period %s",
                    request.studentId(), request.courseId(), request.period()));
        }

        Enrollment enrollment = enrollmentMapper.toEntity(request);
        enrollment.setIdempotencyKey(idempotencyKey);

        // El cupo se descuenta primero: si no hay, no se gasta ni un id de inscripción.
        if (enrollment.getStatus() == EnrollmentStatus.ACTIVE) {
            takeSeat(course);
        }

        String initialReason = (request.reason() != null && !request.reason().isBlank())
                ? request.reason().trim()
                : "Initial enrollment registration";
        enrollment.addStatusHistory(new EnrollmentStatusHistory(
                enrollment, enrollment.getStatus(), LocalDateTime.now(), initialReason));

        // Si este INSERT falla (restricción única), la transacción se deshace y el cupo vuelve solo.
        return enrollmentRepository.save(enrollment);
    }

    /**
     * Idempotencia: si la clave ya creó una inscripción, devuelve esa misma respuesta.
     * Va en una transacción de solo lectura porque el mapper recorre colecciones perezosas
     * (notas e historial) y el proyecto tiene open-in-view desactivado.
     */
    @Transactional(readOnly = true)
    public Optional<EnrollmentResponse> findReplay(String idempotencyKey, CreateEnrollmentRequest request) {
        return enrollmentRepository.findByIdempotencyKey(idempotencyKey).map(previous -> {
            boolean sameRequest = previous.getStudentId().equals(request.studentId())
                    && previous.getCourseId().equals(request.courseId())
                    && previous.getPeriod().equals(request.period());
            if (!sameRequest) {
                throw new UnprocessableEntityException("La Idempotency-Key ya fue usada con una solicitud distinta");
            }
            return enrollmentMapper.toResponse(previous);
        });
    }

    private void takeSeat(CourseInfo course) {
        Long courseId = course.id();
        int capacity = course.capacity() == null ? 0 : course.capacity();
        long alreadyTaken = enrollmentRepository.countByCourseIdAndStatus(courseId, EnrollmentStatus.ACTIVE);

        seatRepository.initIfAbsent(courseId, capacity, (int) alreadyTaken);
        seatRepository.syncTotal(courseId, capacity);

        if (seatRepository.takeSeat(courseId) == 0) {
            throw new BusinessRuleException("No seats available for course " + courseId);
        }
    }
}
