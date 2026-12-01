package co.edu.uptc.apigateway.logging;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Datalake · Pasos 1 y 2. El Gateway es el origen del trace_id:
 *  - crea el trace_id si la petición no trae x-trace-id,
 *  - lo reenvía en el encabezado x-trace-id a CADA módulo (sin esto, cada módulo inventaría el suyo),
 *  - y escribe su propia línea JSON al terminar (mismos campos que los demás módulos).
 * El cuerpo de la petición no se registra aquí (en WebFlux exigiría guardarlo en memoria); los cuerpos
 * quedan registrados en el módulo que los recibe (p. ej. inscripciones).
 */
@Component
public class RequestLogGlobalFilter implements GlobalFilter, Ordered {

    private static final String ERROR_ATTR = "log.error";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter TS = DateTimeFormatter
            .ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter FILE_HOUR = DateTimeFormatter
            .ofPattern("yyyyMMdd-HH").withZone(ZoneOffset.UTC);
    private static final Pattern VALID_TRACE = Pattern.compile("^[A-Za-z0-9_-]{8,64}$");

    @Value("${datalake.log.service:gateway}")
    private String service;

    @Value("${datalake.log.raw-dir:}")
    private String rawDir;

    @Value("${datalake.log.stdout:true}")
    private boolean stdout;

    private final String instance = System.getenv().getOrDefault("HOSTNAME", "local");

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest original = exchange.getRequest();
        String path = original.getPath().value();
        if (path.startsWith("/actuator") || path.startsWith("/swagger-ui") || path.startsWith("/v3/api-docs")) {
            return chain.filter(exchange);
        }

        Instant start = Instant.now();
        long t0 = System.nanoTime();

        String incoming = original.getHeaders().getFirst("x-trace-id");
        String trace = (incoming != null && VALID_TRACE.matcher(incoming).matches())
                ? incoming : UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        ServerHttpRequest forwarded = original.mutate().headers(h -> h.set("x-trace-id", trace)).build();
        exchange.getResponse().getHeaders().set("x-trace-id", trace);
        ServerWebExchange next = exchange.mutate().request(forwarded).build();

        return chain.filter(next)
                .doOnError(e -> next.getAttributes().put(ERROR_ATTR, e))
                .doFinally(signal -> {
                    try {
                        log(next, original, trace, start, (System.nanoTime() - t0) / 1_000_000);
                    } catch (Exception ignored) {
                        // el log nunca rompe la petición
                    }
                });
    }

    /**
     * Permite que otros componentes del Gateway que NO pasan por los GlobalFilter (por ejemplo el
     * controlador /detail) escriban su línea con exactamente el mismo formato. Nunca lanza excepciones.
     */
    public void logRequest(ServerWebExchange ex, String trace, Instant start, long latencyMs) {
        try {
            log(ex, ex.getRequest(), trace, start, latencyMs);
        } catch (Exception ignored) {
            // el log nunca rompe la petición
        }
    }

    private void log(ServerWebExchange ex, ServerHttpRequest req, String trace, Instant start, long latencyMs) throws Exception {
        Throwable error = (Throwable) ex.getAttributes().get(ERROR_ATTR);
        int status;
        if (error != null) {
            status = (error instanceof ResponseStatusException r) ? r.getStatusCode().value() : 500;
        } else {
            HttpStatusCode sc = ex.getResponse().getStatusCode();
            status = sc != null ? sc.value() : 200;
        }

        String user = (String) ex.getAttributes().get("log.username");
        String role = (String) ex.getAttributes().get("log.role");
        String cache = ex.getResponse().getHeaders().getFirst("X-Cache");

        ObjectNode n = MAPPER.createObjectNode();
        n.put("ts", TS.format(start));
        n.put("service", service);
        n.put("instance", instance);
        n.put("trace_id", trace);
        n.put("method", req.getMethod().name());
        n.put("path", req.getPath().value());
        n.put("query", req.getURI().getRawQuery());
        n.put("status", status);
        n.put("latency_ms", latencyMs);
        n.put("user_id", (user == null || user.isBlank()) ? null : user);
        n.put("role", (role == null || role.isBlank()) ? null : role);
        n.put("idempotency_key", req.getHeaders().getFirst("Idempotency-Key"));
        n.put("error_type", errorType(status, ex));
        n.putNull("request_body");
        if (cache != null) {
            n.putObject("response_body").put("cache", cache);
        }

        String line = MAPPER.writeValueAsString(n);
        if (stdout) {
            System.out.println(line);
        }
        if (rawDir != null && !rawDir.isBlank()) {
            appendToFile(line, start);
        }
    }

    private static String errorType(int status, ServerWebExchange ex) {
        if ("true".equals(ex.getResponse().getHeaders().getFirst("Idempotent-Replayed"))) {
            return "IdempotentReplay";
        }
        return switch (status) {
            case 401 -> "NoAutenticado";
            case 403 -> "SinPermiso";
            case 502, 503 -> "ModuloNoDisponible";
            case 504 -> "TimeoutModulo";
            default -> status >= 500 ? "ErrorInterno" : null;
        };
    }

    private void appendToFile(String line, Instant ts) {
        try {
            Path file = Path.of(rawDir, service + "-" + instance + "-" + FILE_HOUR.format(ts) + ".jsonl");
            synchronized (RequestLogGlobalFilter.class) {
                Files.createDirectories(file.getParent());
                Files.writeString(file, line + "\n", StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
        } catch (Exception ignored) {
            // si el volumen no existe, queda al menos la salida estándar
        }
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
