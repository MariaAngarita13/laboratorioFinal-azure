package co.edu.uptc.students.logging;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingRequestWrapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Datalake · Paso 1 y 2 (guía): escribe UNA línea JSON por petición, al terminar de responder.
 *
 * - trace_id: usa el encabezado x-trace-id que reenvía el Gateway; si no llega, crea uno.
 * - Destino: salida estándar (para el servicio de logs de la nube) y, si LOG_RAW_DIR está definido,
 *   un archivo JSONL por servicio/instancia/hora que el recolector (collector.py) convierte en Parquet.
 * - El log NUNCA debe romper la petición: todo error al registrar se ignora.
 * - Privacidad (doble barrera, la política completa la aplica collector.py): no se registra el cuerpo de
 *   /auth/*, se eliminan claves como password/token/correo, y los cuerpos que no son JSON no se guardan.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class RequestLogFilter extends OncePerRequestFilter {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter TS = DateTimeFormatter
            .ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter FILE_HOUR = DateTimeFormatter
            .ofPattern("yyyyMMdd-HH").withZone(ZoneOffset.UTC);
    private static final Pattern VALID_TRACE = Pattern.compile("^[A-Za-z0-9_-]{8,64}$");
    private static final int MAX_BODY_BYTES = 8192;
    private static final Set<String> BANNED_KEYS = Set.of(
            "password", "contrasena", "clave", "token", "authorization", "access_token", "refresh_token",
            "documento", "cedula", "correo", "email", "telefono");

    @Value("${datalake.log.service:unknown}")
    private String service;

    @Value("${datalake.log.raw-dir:}")
    private String rawDir;

    @Value("${datalake.log.stdout:true}")
    private boolean stdout;

    private final String instance = System.getenv().getOrDefault("HOSTNAME", "local");

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri.startsWith("/actuator") || uri.startsWith("/swagger-ui") || uri.startsWith("/v3/api-docs");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Instant start = Instant.now();
        long t0 = System.nanoTime();

        String incoming = request.getHeader("x-trace-id");
        String trace = (incoming != null && VALID_TRACE.matcher(incoming).matches())
                ? incoming : UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        response.setHeader("x-trace-id", trace);
        MDC.put("trace_id", trace); // lo usan los clientes HTTP internos para reenviar el encabezado

        String contentType = request.getContentType() == null ? "" : request.getContentType().toLowerCase(Locale.ROOT);
        boolean isJson = contentType.contains("json");
        HttpServletRequest effective = isJson ? new ContentCachingRequestWrapper(request, MAX_BODY_BYTES) : request;

        int status = 500;
        try {
            chain.doFilter(effective, response);
            status = response.getStatus();
        } finally {
            try {
                log(effective, response, trace, start, (System.nanoTime() - t0) / 1_000_000, status, contentType, isJson);
            } catch (Exception ignored) {
                // el log nunca rompe la petición
            }
            MDC.remove("trace_id");
        }
    }

    private void log(HttpServletRequest request, HttpServletResponse response, String trace, Instant start,
                     long latencyMs, int status, String contentType, boolean isJson) throws IOException {
        String path = request.getRequestURI();
        boolean authPath = path.contains("/auth/");

        JsonNode parsed = null;
        if (isJson && request instanceof ContentCachingRequestWrapper wrapper) {
            byte[] bytes = wrapper.getContentAsByteArray();
            if (bytes.length > 0) {
                try {
                    parsed = MAPPER.readTree(bytes);
                } catch (Exception e) {
                    parsed = new TextNode("<no-json>");
                }
            }
        }

        String userId = blankToNull(request.getHeader("X-User-Username"));
        if (userId == null && path.endsWith("/auth/login") && parsed != null && parsed.has("username")) {
            userId = parsed.get("username").asText(null); // solo para pseudonimizar; el cuerpo de /login no se registra
        }

        String errorType = (String) request.getAttribute("errorType");
        if (errorType == null && "true".equals(response.getHeader("Idempotent-Replayed"))) {
            errorType = "IdempotentReplay";
        }

        ObjectNode n = MAPPER.createObjectNode();
        n.put("ts", TS.format(start));
        n.put("service", service);
        n.put("instance", instance);
        n.put("trace_id", trace);
        n.put("method", request.getMethod());
        n.put("path", path);
        n.put("query", request.getQueryString());
        n.put("status", status);
        n.put("latency_ms", latencyMs);
        n.put("user_id", userId);
        n.put("role", blankToNull(request.getHeader("X-User-Role")));
        n.put("idempotency_key", blankToNull(request.getHeader("Idempotency-Key")));
        n.put("error_type", errorType);

        if (authPath || parsed == null) {
            if (!authPath && !contentType.isEmpty() && !contentType.contains("json")) {
                n.put("request_body", "<no-json>"); // multipart, texto, etc.: no se guarda
            } else {
                n.putNull("request_body");
            }
        } else if (parsed.isTextual()) {
            n.put("request_body", parsed.asText());
        } else if (parsed.isObject() && request instanceof ContentCachingRequestWrapper w
                && w.getContentAsByteArray().length >= MAX_BODY_BYTES) {
            n.put("request_body", "<too-large>");
        } else {
            n.set("request_body", sanitize(parsed));
        }

        String line = MAPPER.writeValueAsString(n);
        if (stdout) {
            System.out.println(line);
        }
        if (rawDir != null && !rawDir.isBlank()) {
            appendToFile(line, start);
        }
    }

    /** Elimina, a cualquier profundidad, las claves prohibidas (la política completa vive en el recolector). */
    private static JsonNode sanitize(JsonNode node) {
        if (node.isObject()) {
            ObjectNode copy = MAPPER.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> it = node.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                if (!BANNED_KEYS.contains(e.getKey().toLowerCase(Locale.ROOT))) {
                    copy.set(e.getKey(), sanitize(e.getValue()));
                }
            }
            return copy;
        }
        if (node.isArray()) {
            ArrayNode copy = MAPPER.createArrayNode();
            node.forEach(child -> copy.add(sanitize(child)));
            return copy;
        }
        return node;
    }

    private void appendToFile(String line, Instant ts) {
        try {
            Path file = Path.of(rawDir, service + "-" + instance + "-" + FILE_HOUR.format(ts) + ".jsonl");
            synchronized (RequestLogFilter.class) {
                Files.createDirectories(file.getParent());
                Files.writeString(file, line + "\n", StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
        } catch (Exception ignored) {
            // si el volumen no existe o no se puede escribir, queda al menos la salida estándar
        }
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s;
    }
}
