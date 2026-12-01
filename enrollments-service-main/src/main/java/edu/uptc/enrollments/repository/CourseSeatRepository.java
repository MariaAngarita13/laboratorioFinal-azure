package edu.uptc.enrollments.repository;

import edu.uptc.enrollments.entity.CourseSeat;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface CourseSeatRepository extends JpaRepository<CourseSeat, Long> {

    /** Crea la fila de cupo la primera vez que se usa un curso. Si otra solicitud ya la creó, no hace nada. */
    @Modifying(flushAutomatically = true)
    @Query(value = "INSERT INTO course_seats (course_id, total, taken) VALUES (:courseId, :total, :taken) "
            + "ON CONFLICT (course_id) DO NOTHING", nativeQuery = true)
    int initIfAbsent(@Param("courseId") Long courseId, @Param("total") int total, @Param("taken") int taken);

    /** Mantiene el total alineado con la capacidad vigente en Materias. */
    @Modifying(flushAutomatically = true)
    @Query("UPDATE CourseSeat s SET s.total = :total WHERE s.courseId = :courseId AND s.total <> :total")
    int syncTotal(@Param("courseId") Long courseId, @Param("total") int total);

    /** UNA sola sentencia: 0 filas afectadas = sin cupo. Nunca "leo, comparo, escribo". */
    @Modifying(flushAutomatically = true)
    @Query("UPDATE CourseSeat s SET s.taken = s.taken + 1 WHERE s.courseId = :courseId AND s.taken < s.total")
    int takeSeat(@Param("courseId") Long courseId);

    @Modifying(flushAutomatically = true)
    @Query("UPDATE CourseSeat s SET s.taken = s.taken - 1 WHERE s.courseId = :courseId AND s.taken > 0")
    int releaseSeat(@Param("courseId") Long courseId);
}
