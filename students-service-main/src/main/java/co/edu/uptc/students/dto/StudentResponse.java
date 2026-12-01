package co.edu.uptc.students.dto;

public record StudentResponse(
        Long id,
        String firstName,
        String lastName,
        String email,
        Long programId,
        String photoUrl,
        String photoOriginalName,
        String estado) {

    public StudentResponse(Long id, String firstName, String lastName, String email, Long programId,
            String photoUrl, String photoOriginalName) {
        this(id, firstName, lastName, email, programId, photoUrl, photoOriginalName, "ACTIVO");
    }

    public StudentResponse(Long id, String firstName, String lastName, String email, Long programId) {
        this(id, firstName, lastName, email, programId, null, null, "ACTIVO");
    }
}
