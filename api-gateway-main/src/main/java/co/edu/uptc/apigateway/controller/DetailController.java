package co.edu.uptc.apigateway.controller;

import co.edu.uptc.apigateway.security.DetailAccessGuard;
import io.jsonwebtoken.Claims;
import org.springframework.web.server.ServerWebExchange;
import co.edu.uptc.apigateway.service.StudentDetailService;
import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpResponse;
import java.util.UUID;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * Gateway-owned Backend-for-Frontend endpoint.
 *
 * Unlike the proxy routes, this endpoint performs orchestration and returns
 * one response assembled from the three domain services.
 */
@RestController
@org.springframework.web.bind.annotation.CrossOrigin(origins = "*")
@Tag(
        name = "Student Detail",
        description = "Composed student information across students, enrollments and subjects services"
)
public class DetailController {

    private final StudentDetailService studentDetailService;
    private final DetailAccessGuard accessGuard;

    public DetailController(StudentDetailService studentDetailService, DetailAccessGuard accessGuard) {
        this.studentDetailService = studentDetailService;
        this.accessGuard = accessGuard;
    }

    @Operation(
            summary = "Get complete student detail",
            description = """
                    Returns one composed JSON document.
                    The Gateway retrieves the student, the student's enrollments,
                    and then the course and teacher associated with each enrollment.
                    """
    )
    @GetMapping({"/api/students/{id}/detail", "/api/students/{id}/detalle"})
    public Mono<JsonNode> getStudentDetail(
            @Parameter(description = "Student identifier", example = "12")
            @PathVariable Long id,
            @RequestHeader(value = "x-trace-id", required = false) String incomingTrace,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            ServerWebExchange exchange,
            ServerHttpResponse response) {

        // Regla B (JWT + un ESTUDIANTE solo ve su propio detalle): este endpoint es del Gateway y los
        // GlobalFilter no lo cubren, así que se valida aquí, antes de llamar a cualquier módulo.
        Claims claims = accessGuard.authorize(authorization, id);
        if (claims != null) {
            // para la línea de log del Gateway (la escribe DetailRequestLogFilter al terminar)
            exchange.getAttributes().put("log.username", claims.getSubject() != null ? claims.getSubject() : "");
            String role = claims.get("role", String.class);
            exchange.getAttributes().put("log.role", role != null ? role : "");
        }

        // Si el filtro de logging ya puso un trace_id lo reutilizamos; si no, lo creamos aquí.
        // Así /detail nunca viaja sin trace_id hacia Estudiantes, Inscripciones y Materias.
        String traceId = (incomingTrace != null && incomingTrace.matches("^[A-Za-z0-9_-]{8,64}$"))
                ? incomingTrace
                : UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        response.getHeaders().set("x-trace-id", traceId);

        return studentDetailService.getStudentDetail(id, traceId);
    }
}
