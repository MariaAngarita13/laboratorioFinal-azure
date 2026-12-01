package edu.uptc.enrollments.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * Control de cupo por curso. Vive en enrollments_db para que el descuento del cupo
 * y la creación de la inscripción compartan UNA transacción (guía A2).
 * El cupo nunca se lee y se escribe desde Java: solo se modifica con UPDATE condicional.
 */
@Entity
@Table(name = "course_seats")
public class CourseSeat {

    @Id
    @Column(name = "course_id")
    private Long courseId;

    @Column(name = "total", nullable = false)
    private Integer total;

    @Column(name = "taken", nullable = false)
    private Integer taken;

    protected CourseSeat() {
    }

    public CourseSeat(Long courseId, Integer total, Integer taken) {
        this.courseId = courseId;
        this.total = total;
        this.taken = taken;
    }

    public Long getCourseId() {
        return courseId;
    }

    public Integer getTotal() {
        return total;
    }

    public Integer getTaken() {
        return taken;
    }
}
