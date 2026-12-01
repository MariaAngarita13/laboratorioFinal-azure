package edu.uptc.enrollments.service.impl;

import edu.uptc.enrollments.client.CourseInfo;
import edu.uptc.enrollments.client.DirectoryClient;
import edu.uptc.enrollments.client.StudentInfo;
import edu.uptc.enrollments.dto.common.PagedResponse;
import edu.uptc.enrollments.dto.request.CreateEnrollmentRequest;
import edu.uptc.enrollments.dto.request.UpdateEnrollmentRequest;
import edu.uptc.enrollments.dto.response.EnrollmentDetailResponse;
import edu.uptc.enrollments.dto.response.EnrollmentResponse;
import edu.uptc.enrollments.entity.Enrollment;
import edu.uptc.enrollments.entity.EnrollmentStatus;
import edu.uptc.enrollments.entity.EnrollmentStatusHistory;
import edu.uptc.enrollments.exception.BadRequestException;
import edu.uptc.enrollments.exception.BusinessRuleException;
import edu.uptc.enrollments.exception.RemoteResourceNotFoundException;
import edu.uptc.enrollments.exception.ResourceNotFoundException;
import edu.uptc.enrollments.exception.UnprocessableEntityException;
import edu.uptc.enrollments.repository.CourseSeatRepository;
import edu.uptc.enrollments.service.CreationResult;
import org.springframework.dao.DataIntegrityViolationException;
import edu.uptc.enrollments.mapper.EnrollmentMapper;
import edu.uptc.enrollments.repository.EnrollmentRepository;
import edu.uptc.enrollments.repository.specification.EnrollmentSpecification;
import edu.uptc.enrollments.service.EnrollmentService;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Service
public class EnrollmentServiceImpl implements EnrollmentService {

    private final EnrollmentRepository enrollmentRepository;
    private final EnrollmentMapper enrollmentMapper;
    private final CourseSeatRepository seatRepository;
    private final DirectoryClient directoryClient;
    private final EnrollmentCreator enrollmentCreator;

    public EnrollmentServiceImpl(EnrollmentRepository enrollmentRepository,
                                 EnrollmentMapper enrollmentMapper,
                                 CourseSeatRepository seatRepository,
                                 DirectoryClient directoryClient,
                                 EnrollmentCreator enrollmentCreator) {
        this.enrollmentRepository = enrollmentRepository;
        this.enrollmentMapper = enrollmentMapper;
        this.seatRepository = seatRepository;
        this.directoryClient = directoryClient;
        this.enrollmentCreator = enrollmentCreator;
    }

    /**
     * Orden deliberado (no es @Transactional a este nivel):
     * 1) Idempotency-Key repetida -> devolver el resultado anterior.
     * 2) B1/A1: validar estudiante y curso en sus módulos (404 -> 422, INACTIVO -> 422, caído -> 503).
     * 3) Transacción local: cupo atómico + restricción única + inscripción.
     */
    @Override
    public CreationResult createEnrollment(CreateEnrollmentRequest request, String idempotencyKey) {
        String key = (idempotencyKey == null || idempotencyKey.isBlank()) ? null : idempotencyKey.trim();

        if (key != null) {
            Optional<EnrollmentResponse> previous = enrollmentCreator.findReplay(key, request);
            if (previous.isPresent()) {
                return new CreationResult(previous.get(), true);
            }
        }

        CourseInfo course = validateReferences(request);

        try {
            Enrollment saved = enrollmentCreator.create(request, key, course);
            return new CreationResult(enrollmentMapper.toResponse(saved), false);
        } catch (DataIntegrityViolationException e) {
            // Carrera: otra solicitud con la misma clave (o el mismo estudiante+curso) ganó por milisegundos.
            if (key != null) {
                Optional<EnrollmentResponse> winner = enrollmentCreator.findReplay(key, request);
                if (winner.isPresent()) {
                    return new CreationResult(winner.get(), true);
                }
            }
            throw e; // el manejador global lo convierte en 409
        }
    }

    private CourseInfo validateReferences(CreateEnrollmentRequest request) {
        StudentInfo student;
        try {
            student = directoryClient.getStudent(request.studentId());
        } catch (RemoteResourceNotFoundException e) {
            throw new UnprocessableEntityException("No existe el estudiante " + request.studentId());
        }
        if (student.isInactive()) {
            throw new UnprocessableEntityException("El estudiante " + request.studentId() + " está INACTIVO");
        }

        CourseInfo course;
        try {
            course = directoryClient.getCourse(request.courseId());
        } catch (RemoteResourceNotFoundException e) {
            throw new UnprocessableEntityException("No existe el curso " + request.courseId());
        }
        if (course.isInactive()) {
            throw new UnprocessableEntityException("El curso " + request.courseId() + " está INACTIVO");
        }
        return course;
    }

    @Override
    @Transactional(readOnly = true)
    public PagedResponse<EnrollmentResponse> getEnrollments(
            Long studentId,
            Long courseId,
            EnrollmentStatus status,
            String period,
            int pageNumber,
            int pageSize,
            String sortBy,
            String sortDirection,
            Boolean unpaged
    ) {
        Specification<Enrollment> spec = EnrollmentSpecification.withFilters(studentId, courseId, status, period);
        Sort.Direction direction = "desc".equalsIgnoreCase(sortDirection) ? Sort.Direction.DESC : Sort.Direction.ASC;
        String validSortBy = (sortBy == null || sortBy.isBlank()) ? "id" : sortBy;
        Sort sort = Sort.by(direction, validSortBy);

        if (Boolean.TRUE.equals(unpaged)) {
            List<Enrollment> list = enrollmentRepository.findAll(spec, sort);
            return PagedResponse.unpaged(enrollmentMapper.toResponseList(list));
        }

        int validPageNumber = Math.max(0, pageNumber);
        int validPageSize = pageSize > 0 ? pageSize : 10;
        Pageable pageable = PageRequest.of(validPageNumber, validPageSize, sort);

        Page<Enrollment> page = enrollmentRepository.findAll(spec, pageable);
        return PagedResponse.fromPage(page.map(enrollmentMapper::toResponse));
    }

    @Override
    @Transactional(readOnly = true)
    public EnrollmentDetailResponse getEnrollmentById(Long id) {
        Enrollment enrollment = enrollmentRepository.findByIdWithDetails(id)
                .orElseThrow(() -> new ResourceNotFoundException("Enrollment with id " + id + " was not found"));
        return enrollmentMapper.toDetailResponse(enrollment);
    }

    @Override
    @Transactional
    public EnrollmentResponse updateEnrollment(Long id, UpdateEnrollmentRequest request) {
        Enrollment enrollment = enrollmentRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Enrollment with id " + id + " was not found"));

        boolean courseChanged = !enrollment.getCourseId().equals(request.courseId());
        boolean studentChanged = !enrollment.getStudentId().equals(request.studentId());
        boolean periodChanged = !enrollment.getPeriod().equals(request.period());

        if ((courseChanged || studentChanged || periodChanged) &&
                enrollmentRepository.existsByStudentIdAndCourseIdAndPeriod(
                        request.studentId(), request.courseId(), request.period())) {
            throw new BusinessRuleException(String.format(
                    "Student %d is already enrolled in course %d for period %s",
                    request.studentId(), request.courseId(), request.period()));
        }

        boolean wasActive = enrollment.getStatus() == EnrollmentStatus.ACTIVE;
        boolean willBeActive = request.status() == EnrollmentStatus.ACTIVE;
        if (courseChanged && (wasActive || willBeActive)) {
            throw new BadRequestException(
                    "The course of an active enrollment cannot be changed; cancel it and create a new enrollment");
        }

        // Automatic Status Audit verification
        if (enrollment.getStatus() != request.status()) {
            if (request.reason() == null || request.reason().isBlank()) {
                throw new BadRequestException("Reason is required when changing enrollment status");
            }
            EnrollmentStatusHistory statusHistory = new EnrollmentStatusHistory(
                    enrollment,
                    request.status(),
                    LocalDateTime.now(),
                    request.reason().trim()
            );
            enrollment.addStatusHistory(statusHistory);
            enrollment.setStatus(request.status());
        }

        if (wasActive && !willBeActive) {
            seatRepository.releaseSeat(enrollment.getCourseId());
        } else if (!wasActive && willBeActive) {
            if (seatRepository.takeSeat(enrollment.getCourseId()) == 0) {
                throw new BusinessRuleException(
                        "No seats available (or seat control not initialised) for course " + enrollment.getCourseId());
            }
        }

        enrollment.setStudentId(request.studentId());
        enrollment.setCourseId(request.courseId());
        enrollment.setPeriod(request.period());
        if (request.enrollmentDate() != null) {
            enrollment.setEnrollmentDate(request.enrollmentDate());
        }

        Enrollment updatedEnrollment = enrollmentRepository.save(enrollment);
        return enrollmentMapper.toResponse(updatedEnrollment);
    }

    @Override
    @Transactional
    public void deleteEnrollment(Long id) {
        Enrollment enrollment = enrollmentRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Enrollment with id " + id + " was not found"));
        if (enrollment.getStatus() == EnrollmentStatus.ACTIVE) {
            seatRepository.releaseSeat(enrollment.getCourseId());
        }
        enrollmentRepository.delete(enrollment);
    }
}
