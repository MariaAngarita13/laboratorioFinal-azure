package co.edu.uptc.apigateway.security;

import io.jsonwebtoken.Claims;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Seguridad de /api/students/{id}/detail.
 *
 * Los GlobalFilter del Gateway (JWT + RBAC) solo se ejecutan en las rutas que se reenvían a otro módulo;
 * /detail es un controlador propio del Gateway y quedaba fuera. Este guardián aplica las mismas reglas
 * que AuthenticationAndAuthorizationFilter (Regla B): token válido, y un ESTUDIANTE solo ve su propio detalle.
 */
@Component
public class DetailAccessGuard {

    private final JwtValidator jwtValidator;

    @Value("${gateway.security.enabled:true}")
    private boolean securityEnabled;

    public DetailAccessGuard(JwtValidator jwtValidator) {
        this.jwtValidator = jwtValidator;
    }

    /** Lanza 401 (sin token o token inválido) o 403 (estudiante pidiendo el detalle de otro). Devuelve los claims, o null si la seguridad está apagada. */
    public Claims authorize(String authorizationHeader, Long requestedStudentId) {
        if (!securityEnabled) {
            return null;
        }
        if (authorizationHeader == null || !authorizationHeader.startsWith("Bearer ")) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Missing or invalid Authorization header");
        }
        Claims claims = jwtValidator.validateAndExtract(authorizationHeader.substring(7).trim());
        if (claims == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid or expired JWT token");
        }

        String role = claims.get("role", String.class);
        if ("ESTUDIANTE".equalsIgnoreCase(role)) {
            Object raw = claims.get("studentId");
            Long tokenStudentId = (raw instanceof Number n) ? n.longValue() : null;
            if (tokenStudentId == null || !tokenStudentId.equals(requestedStudentId)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                        "Access denied: Students can only view their own detail profile");
            }
        }
        return claims;
    }
}
