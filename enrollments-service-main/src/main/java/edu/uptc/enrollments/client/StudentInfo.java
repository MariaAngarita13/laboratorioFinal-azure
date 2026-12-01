package edu.uptc.enrollments.client;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public record StudentInfo(Long id, String estado) {
    public boolean isInactive() {
        return "INACTIVO".equalsIgnoreCase(estado);
    }
}
