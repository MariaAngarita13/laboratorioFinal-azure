package edu.uptc.enrollments.service;

import edu.uptc.enrollments.client.CourseInfo;
import edu.uptc.enrollments.client.DirectoryClient;
import edu.uptc.enrollments.client.StudentInfo;
import edu.uptc.enrollments.dto.request.CreateEnrollmentRequest;
import edu.uptc.enrollments.dto.request.UpdateEnrollmentRequest;
import edu.uptc.enrollments.dto.response.EnrollmentDetailResponse;
import edu.uptc.enrollments.dto.response.EnrollmentResponse;
import edu.uptc.enrollments.entity.Enrollment;
import edu.uptc.enrollments.entity.EnrollmentStatus;
import edu.uptc.enrollments.exception.BadRequestException;
import edu.uptc.enrollments.exception.BusinessRuleException;
import edu.uptc.enrollments.exception.RemoteResourceNotFoundException;
import edu.uptc.enrollments.exception.ResourceNotFoundException;
import edu.uptc.enrollments.exception.ServiceUnavailableException;
import edu.uptc.enrollments.exception.UnprocessableEntityException;
import edu.uptc.enrollments.repository.CourseSeatRepository;
import edu.uptc.enrollments.mapper.EnrollmentMapper;
import edu.uptc.enrollments.repository.EnrollmentRepository;
import edu.uptc.enrollments.service.impl.EnrollmentCreator;
import edu.uptc.enrollments.service.impl.EnrollmentServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class EnrollmentServiceTest {

    @Mock
    private EnrollmentRepository enrollmentRepository;

    @Mock
    private EnrollmentMapper enrollmentMapper;

    @Mock
    private CourseSeatRepository seatRepository;

    @Mock
    private DirectoryClient directoryClient;

    @Mock
    private EnrollmentCreator enrollmentCreator;

    @InjectMocks
    private EnrollmentServiceImpl enrollmentService;

    private Enrollment sampleEnrollment;
    private EnrollmentResponse sampleResponse;

    @BeforeEach
    void setUp() {
        sampleEnrollment = new Enrollment(1L, 12L, 7L, "2026-2", EnrollmentStatus.ACTIVE, LocalDate.now());
        sampleResponse = new EnrollmentResponse(1L, 12L, 7L, "2026-2", EnrollmentStatus.ACTIVE, LocalDate.now(), List.of());
    }

    private static final CourseInfo COURSE = new CourseInfo(7L, "ACTIVO", 30, "2026-2");

    private CreateEnrollmentRequest request() {
        return new CreateEnrollmentRequest(12L, 7L, "2026-2", EnrollmentStatus.ACTIVE, LocalDate.now(), "Regular");
    }

    @Test
    @DisplayName("Creates the enrollment after validating student and course in their modules")
    void createEnrollment_Success() {
        CreateEnrollmentRequest request = request();
        when(directoryClient.getStudent(12L)).thenReturn(new StudentInfo(12L, "ACTIVO"));
        when(directoryClient.getCourse(7L)).thenReturn(COURSE);
        when(enrollmentCreator.create(request, "key-1", COURSE)).thenReturn(sampleEnrollment);
        when(enrollmentMapper.toResponse(sampleEnrollment)).thenReturn(sampleResponse);

        CreationResult result = enrollmentService.createEnrollment(request, "key-1");

        assertEquals(sampleResponse, result.response());
        assertEquals(false, result.replayed());
    }

    @Test
    @DisplayName("A repeated Idempotency-Key returns the first result and does not create another enrollment")
    void createEnrollment_RepeatedKey_ReturnsPreviousResult() {
        CreateEnrollmentRequest request = request();
        when(enrollmentCreator.findReplay("key-1", request)).thenReturn(Optional.of(sampleResponse));

        CreationResult result = enrollmentService.createEnrollment(request, "key-1");

        assertTrue(result.replayed());
        assertEquals(sampleResponse, result.response());
        verify(enrollmentCreator, never()).create(any(), any(), any());
        verify(directoryClient, never()).getStudent(any());
    }

    @Test
    @DisplayName("Unknown student -> 422")
    void createEnrollment_StudentNotFound_Throws422() {
        when(directoryClient.getStudent(12L)).thenThrow(new RemoteResourceNotFoundException("students 12"));

        assertThrows(UnprocessableEntityException.class, () -> enrollmentService.createEnrollment(request(), null));
        verify(enrollmentCreator, never()).create(any(), any(), any());
    }

    @Test
    @DisplayName("INACTIVO student -> 422")
    void createEnrollment_StudentInactive_Throws422() {
        when(directoryClient.getStudent(12L)).thenReturn(new StudentInfo(12L, "INACTIVO"));

        assertThrows(UnprocessableEntityException.class, () -> enrollmentService.createEnrollment(request(), null));
        verify(enrollmentCreator, never()).create(any(), any(), any());
    }

    @Test
    @DisplayName("INACTIVO course -> 422")
    void createEnrollment_CourseInactive_Throws422() {
        when(directoryClient.getStudent(12L)).thenReturn(new StudentInfo(12L, "ACTIVO"));
        when(directoryClient.getCourse(7L)).thenReturn(new CourseInfo(7L, "INACTIVO", 30, "2026-2"));

        assertThrows(UnprocessableEntityException.class, () -> enrollmentService.createEnrollment(request(), null));
        verify(enrollmentCreator, never()).create(any(), any(), any());
    }

    @Test
    @DisplayName("A module that does not answer -> 503 (never 500)")
    void createEnrollment_ModuleDown_Throws503() {
        when(directoryClient.getStudent(12L)).thenThrow(new ServiceUnavailableException("students-service is not responding", null));

        assertThrows(ServiceUnavailableException.class, () -> enrollmentService.createEnrollment(request(), null));
        verify(enrollmentCreator, never()).create(any(), any(), any());
    }

    @Test
    @DisplayName("Should update status and record new audit history entry when reason is provided")
    void updateEnrollment_StatusChange_Success_WithReason() {
        UpdateEnrollmentRequest request = new UpdateEnrollmentRequest(
                12L, 7L, "2026-2", EnrollmentStatus.CANCELLED, LocalDate.now(), "Schedule conflict with another subject");

        when(enrollmentRepository.findById(1L)).thenReturn(Optional.of(sampleEnrollment));
        when(enrollmentRepository.save(any(Enrollment.class))).thenReturn(sampleEnrollment);
        when(enrollmentMapper.toResponse(sampleEnrollment)).thenReturn(
                new EnrollmentResponse(1L, 12L, 7L, "2026-2", EnrollmentStatus.CANCELLED, LocalDate.now(), List.of()));

        EnrollmentResponse result = enrollmentService.updateEnrollment(1L, request);

        assertNotNull(result);
        assertEquals(EnrollmentStatus.CANCELLED, result.status());
        assertEquals(1, sampleEnrollment.getStatusHistory().size());
        assertEquals("Schedule conflict with another subject", sampleEnrollment.getStatusHistory().get(0).getReason());
    }

    @Test
    @DisplayName("Should throw BadRequestException when changing status without providing a reason")
    void updateEnrollment_StatusChange_WithoutReason_ThrowsBadRequestException() {
        UpdateEnrollmentRequest request = new UpdateEnrollmentRequest(
                12L, 7L, "2026-2", EnrollmentStatus.CANCELLED, LocalDate.now(), "");

        when(enrollmentRepository.findById(1L)).thenReturn(Optional.of(sampleEnrollment));

        BadRequestException ex = assertThrows(BadRequestException.class, () ->
                enrollmentService.updateEnrollment(1L, request));

        assertEquals("Reason is required when changing enrollment status", ex.getMessage());
    }

    @Test
    @DisplayName("Should throw ResourceNotFoundException when enrollment ID does not exist")
    void getEnrollmentById_NotFound_ThrowsResourceNotFoundException() {
        when(enrollmentRepository.findByIdWithDetails(999L)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () ->
                enrollmentService.getEnrollmentById(999L));
    }
}
