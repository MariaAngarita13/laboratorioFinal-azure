
package co.edu.uptc.apigateway.security;

import io.jsonwebtoken.Claims;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class AuthenticationAndAuthorizationFilter implements GlobalFilter, Ordered {

    private static final List<String> PUBLIC_PATH_PREFIXES = List.of(
            "/api/auth/",
            "/actuator/",
            "/swagger-ui",
            "/v3/api-docs",
            "/webjars/"
    );

    private static final Pattern STUDENT_PATH =
            Pattern.compile("^/api/students/(\\d+)(?:/.*)?$");

    private static final Pattern STUDENT_DETAIL_PATTERN =
            Pattern.compile("^/api/students/(\\d+)/(?:detail|detalle)$");

    private static final List<String> ADMIN_ONLY_PREFIXES = List.of(
            "/api/contacts",
            "/api/documents"
    );

    private final JwtValidator jwtValidator;

    @Value("${gateway.security.enabled:true}")
    private boolean securityEnabled;

    public AuthenticationAndAuthorizationFilter(JwtValidator jwtValidator) {
        this.jwtValidator = jwtValidator;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {

        if (!securityEnabled) {
            return chain.filter(exchange);
        }

        ServerHttpRequest request = exchange.getRequest();
        String path = request.getPath().value();
        HttpMethod method = request.getMethod();

        if (method == HttpMethod.OPTIONS) {
            return chain.filter(exchange);
        }

        for (String publicPrefix : PUBLIC_PATH_PREFIXES) {
            if (path.startsWith(publicPrefix)) {
                return chain.filter(exchange);
            }
        }

        String authHeader = request.getHeaders()
                .getFirst(HttpHeaders.AUTHORIZATION);

        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return onError(exchange, HttpStatus.UNAUTHORIZED,
                    "Missing or invalid Authorization header");
        }

        String token = authHeader.substring(7).trim();
        Claims claims = jwtValidator.validateAndExtract(token);

        if (claims == null) {
            return onError(exchange, HttpStatus.UNAUTHORIZED,
                    "Invalid or expired JWT token");
        }

        String role = claims.get("role", String.class);
        String username = claims.getSubject();

        Object studentIdObj = claims.get("studentId");
        Long tokenStudentId = null;

        if (studentIdObj instanceof Number num) {
            tokenStudentId = num.longValue();
        }

        boolean isAdmin = "ADMIN".equalsIgnoreCase(role);
        boolean isStudent = "ESTUDIANTE".equalsIgnoreCase(role);

        if (!isAdmin && !isStudent) {
            return onError(exchange, HttpStatus.FORBIDDEN,
                    "Access denied: invalid or unauthorized role");
        }

        // Contacts and documents: ADMIN only.
        for (String prefix : ADMIN_ONLY_PREFIXES) {
            if (path.equals(prefix) || path.startsWith(prefix + "/")) {
                if (!isAdmin) {
                    return onError(exchange, HttpStatus.FORBIDDEN,
                            "Access denied: ADMIN role required");
                }
            }
        }

        // Programs: everyone authenticated may read; only ADMIN may modify.
        if (path.equals("/api/programs") || path.startsWith("/api/programs/")) {
            if (isStudent && isWriteMethod(method)) {
                return onError(exchange, HttpStatus.FORBIDDEN,
                        "Access denied: ADMIN role required to modify programs");
            }
        }

        // Subjects: everyone authenticated may read; only ADMIN may modify.
        if (path.equals("/api/subjects") || path.startsWith("/api/subjects/")) {
            if (isStudent && isWriteMethod(method)) {
                return onError(exchange, HttpStatus.FORBIDDEN,
                        "Access denied: ADMIN role required to modify subjects");
            }
        }

        // Courses: everyone authenticated may read; only ADMIN may modify.
        if (path.equals("/api/courses") || path.startsWith("/api/courses/")) {
            if (isStudent && isWriteMethod(method)) {
                return onError(exchange, HttpStatus.FORBIDDEN,
                        "Access denied: ADMIN role required to modify courses");
            }
        }

        // Teachers: everyone authenticated may read; only ADMIN may modify.
        if (path.equals("/api/teachers") || path.startsWith("/api/teachers/")) {
            if (isStudent && isWriteMethod(method)) {
                return onError(exchange, HttpStatus.FORBIDDEN,
                        "Access denied: ADMIN role required to modify teachers");
            }
        }

        // Student detail: ADMIN or the owner only.
        Matcher detailMatcher = STUDENT_DETAIL_PATTERN.matcher(path);

        if (detailMatcher.matches()) {
            Long requestedStudentId = Long.parseLong(detailMatcher.group(1));

            if (isStudent && (tokenStudentId == null
                    || !tokenStudentId.equals(requestedStudentId))) {
                return onError(exchange, HttpStatus.FORBIDDEN,
                        "Students can only access their own detail profile");
            }
        }

        // Student resource: ADMIN or owner only.
        if (path.equals("/api/students") || path.startsWith("/api/students/")) {

            if (isStudent) {
                Matcher studentMatcher = STUDENT_PATH.matcher(path);

                if (isWriteMethod(method)) {
                    return onError(exchange, HttpStatus.FORBIDDEN,
                            "Access denied: ADMIN role required to modify students");
                }

                if (studentMatcher.matches()) {
                    Long requestedStudentId =
                            Long.parseLong(studentMatcher.group(1));

                    if (tokenStudentId == null
                            || !tokenStudentId.equals(requestedStudentId)) {
                        return onError(exchange, HttpStatus.FORBIDDEN,
                                "Students can only access their own information");
                    }
                } else if (path.equals("/api/students")) {
                    return onError(exchange, HttpStatus.FORBIDDEN,
                            "Access denied: ADMIN role required to list students");
                } else {
                    return onError(exchange, HttpStatus.FORBIDDEN,
                            "Access denied");
                }
            }
        }

        // headers().set(...) REEMPLAZA cualquier valor que el cliente haya mandado con el mismo nombre;
        // .header(...) solo lo agregaría y los módulos leerían primero el valor falsificado por el cliente.
        final String userHeader = username != null ? username : "";
        final String studentIdHeader = tokenStudentId != null ? tokenStudentId.toString() : "";
        ServerHttpRequest mutatedRequest = request.mutate()
                .headers(h -> {
                    h.set("X-User-Username", userHeader);
                    h.set("X-User-Role", role);
                    h.set("X-Student-Id", studentIdHeader);
                })
                .build();

        exchange.getAttributes().put(
                "log.username", username != null ? username : "");

        exchange.getAttributes().put("log.role", role);

        return chain.filter(
                exchange.mutate().request(mutatedRequest).build());
    }

    private boolean isWriteMethod(HttpMethod method) {
        return method == HttpMethod.POST
                || method == HttpMethod.PUT
                || method == HttpMethod.PATCH
                || method == HttpMethod.DELETE;
    }

    private Mono<Void> onError(
            ServerWebExchange exchange,
            HttpStatus status,
            String message) {

        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);

        String json = String.format(
                "{\"status\":%d,\"error\":\"%s\",\"message\":\"%s\",\"timestamp\":\"%s\"}",
                status.value(),
                status.getReasonPhrase(),
                message,
                LocalDateTime.now()
        );

        DataBuffer buffer = response.bufferFactory()
                .wrap(json.getBytes(StandardCharsets.UTF_8));

        return response.writeWith(Mono.just(buffer));
    }

    @Override
    public int getOrder() {
        return -100;
    }
}
