package edu.uptc.enrollments.service;

import edu.uptc.enrollments.client.CourseInfo;
import edu.uptc.enrollments.dto.request.CreateEnrollmentRequest;
import edu.uptc.enrollments.entity.Enrollment;
import edu.uptc.enrollments.entity.EnrollmentStatus;
import edu.uptc.enrollments.dto.response.EnrollmentResponse;
import edu.uptc.enrollments.exception.BusinessRuleException;
import edu.uptc.enrollments.exception.UnprocessableEntityException;
import edu.uptc.enrollments.mapper.EnrollmentMapper;
import edu.uptc.enrollments.repository.CourseSeatRepository;
import edu.uptc.enrollments.repository.EnrollmentRepository;
import edu.uptc.enrollments.service.impl.EnrollmentCreator;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class EnrollmentCreatorTest {

    private static final CourseInfo COURSE = new CourseInfo(7L, "ACTIVO", 30, "2026-2");

    @Mock
    private EnrollmentRepository enrollmentRepository;
    @Mock
    private CourseSeatRepository seatRepository;
    @Mock
    private EnrollmentMapper enrollmentMapper;

    @InjectMocks
    private EnrollmentCreator creator;

    private CreateEnrollmentRequest request() {
        return new CreateEnrollmentRequest(12L, 7L, "2026-2", EnrollmentStatus.ACTIVE, LocalDate.now(), "Regular semester enrollment");
    }

    private Enrollment entity() {
        return new Enrollment(12L, 7L, "2026-2", EnrollmentStatus.ACTIVE, LocalDate.now());
    }

    @Test
    @DisplayName("Takes the seat with one conditional UPDATE, stores the key and writes the initial history")
    void create_Success_TakesSeatAndSaves() {
        CreateEnrollmentRequest request = request();
        Enrollment entity = entity();
        when(enrollmentRepository.existsByStudentIdAndCourseIdAndPeriod(12L, 7L, "2026-2")).thenReturn(false);
        when(enrollmentMapper.toEntity(request)).thenReturn(entity);
        when(enrollmentRepository.countByCourseIdAndStatus(7L, EnrollmentStatus.ACTIVE)).thenReturn(4L);
        when(seatRepository.takeSeat(7L)).thenReturn(1);
        when(enrollmentRepository.save(entity)).thenReturn(entity);

        Enrollment saved = creator.create(request, "key-1", COURSE);

        assertEquals("key-1", saved.getIdempotencyKey());
        assertEquals(1, saved.getStatusHistory().size());
        assertEquals("Regular semester enrollment", saved.getStatusHistory().get(0).getReason());
        verify(seatRepository).initIfAbsent(7L, 30, 4);
        verify(seatRepository).syncTotal(7L, 30);
        verify(seatRepository).takeSeat(7L);
    }

    @Test
    @DisplayName("0 rows affected by the seat UPDATE -> 409 and nothing is saved")
    void create_NoSeats_ThrowsAndDoesNotSave() {
        CreateEnrollmentRequest request = request();
        when(enrollmentRepository.existsByStudentIdAndCourseIdAndPeriod(12L, 7L, "2026-2")).thenReturn(false);
        when(enrollmentMapper.toEntity(request)).thenReturn(entity());
        when(enrollmentRepository.countByCourseIdAndStatus(7L, EnrollmentStatus.ACTIVE)).thenReturn(30L);
        when(seatRepository.takeSeat(7L)).thenReturn(0);

        BusinessRuleException ex = assertThrows(BusinessRuleException.class, () -> creator.create(request, null, COURSE));

        assertEquals("No seats available for course 7", ex.getMessage());
        verify(enrollmentRepository, never()).save(any(Enrollment.class));
    }

    @Test
    @DisplayName("Duplicate student+course -> 409 before touching the seats")
    void create_Duplicate_Throws() {
        when(enrollmentRepository.existsByStudentIdAndCourseIdAndPeriod(12L, 7L, "2026-2")).thenReturn(true);

        assertThrows(BusinessRuleException.class, () -> creator.create(request(), null, COURSE));

        verify(seatRepository, never()).takeSeat(any());
        verify(enrollmentRepository, never()).save(any(Enrollment.class));
    }

    @Test
    @DisplayName("A non-ACTIVE enrollment (historical record) does not consume a seat")
    void create_CompletedEnrollment_DoesNotTakeSeat() {
        CreateEnrollmentRequest request = new CreateEnrollmentRequest(
                12L, 7L, "2026-1", EnrollmentStatus.COMPLETED, LocalDate.now(), null);
        Enrollment completed = new Enrollment(12L, 7L, "2026-1", EnrollmentStatus.COMPLETED, LocalDate.now());
        when(enrollmentRepository.existsByStudentIdAndCourseIdAndPeriod(12L, 7L, "2026-1")).thenReturn(false);
        when(enrollmentMapper.toEntity(request)).thenReturn(completed);
        when(enrollmentRepository.save(completed)).thenReturn(completed);

        creator.create(request, null, COURSE);

        verify(seatRepository, never()).takeSeat(any());
    }

    @Test
    @DisplayName("findReplay returns the stored enrollment when the key and the request match")
    void findReplay_SameRequest_ReturnsResponse() {
        CreateEnrollmentRequest request = request();
        Enrollment stored = entity();
        EnrollmentResponse response = new EnrollmentResponse(
                1L, 12L, 7L, "2026-2", EnrollmentStatus.ACTIVE, LocalDate.now(), List.of());
        when(enrollmentRepository.findByIdempotencyKey("key-1")).thenReturn(Optional.of(stored));
        when(enrollmentMapper.toResponse(stored)).thenReturn(response);

        Optional<EnrollmentResponse> result = creator.findReplay("key-1", request);

        assertTrue(result.isPresent());
        assertEquals(response, result.get());
    }

    @Test
    @DisplayName("findReplay returns empty when the key was never used")
    void findReplay_UnknownKey_ReturnsEmpty() {
        when(enrollmentRepository.findByIdempotencyKey("nueva")).thenReturn(Optional.empty());

        assertTrue(creator.findReplay("nueva", request()).isEmpty());
    }

    @Test
    @DisplayName("findReplay rejects the same key used with a different request -> 422")
    void findReplay_DifferentRequest_Throws() {
        CreateEnrollmentRequest other = new CreateEnrollmentRequest(
                99L, 7L, "2026-2", EnrollmentStatus.ACTIVE, LocalDate.now(), null);
        when(enrollmentRepository.findByIdempotencyKey("key-1")).thenReturn(Optional.of(entity()));

        assertThrows(UnprocessableEntityException.class, () -> creator.findReplay("key-1", other));
    }
}
