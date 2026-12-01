package edu.uptc.enrollments.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record CourseInfo(Long id, String estado, Integer capacity, String period) {
    public boolean isInactive() {
        return "INACTIVO".equalsIgnoreCase(estado);
    }
}
