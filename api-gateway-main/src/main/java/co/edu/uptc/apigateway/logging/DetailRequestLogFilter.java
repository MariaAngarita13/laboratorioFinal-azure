package co.edu.uptc.apigateway.logging;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Datalake · el Gateway también registra /api/students/{id}/detail.
 *
 * RequestLogGlobalFilter es un GlobalFilter y solo se ejecuta en las rutas que se reenvían a otro módulo;
 * /detail es un controlador propio del Gateway y quedaba sin línea de log (el embudo mostraba 0 en
 * "ve detalle" y la traza perdía la fila del Gateway). Este WebFilter cubre solo esa ruta:
 * crea o reutiliza el trace_id, lo deja en el encabezado de la petición para el controlador y,
 * al terminar, escribe la línea con el mismo formato que usa el GlobalFilter.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
public class DetailRequestLogFilter implements WebFilter {

    private static final Pattern DETAIL_PATH = Pattern.compile("^/api/students/\\d+/(detail|detalle)$");
    private static final Pattern VALID_TRACE = Pattern.compile("^[A-Za-z0-9_-]{8,64}$");
    private static final String ERROR_ATTR = "log.error";

    private final RequestLogGlobalFilter logger;

    public DetailRequestLogFilter(RequestLogGlobalFilter logger) {
        this.logger = logger;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        ServerHttpRequest original = exchange.getRequest();
        if (!DETAIL_PATH.matcher(original.getPath().value()).matches()) {
            return chain.filter(exchange);
        }

        Instant start = Instant.now();
        long t0 = System.nanoTime();

        String incoming = original.getHeaders().getFirst("x-trace-id");
        String trace = (incoming != null && VALID_TRACE.matcher(incoming).matches())
                ? incoming : UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        ServerHttpRequest withTrace = original.mutate().headers(h -> h.set("x-trace-id", trace)).build();
        exchange.getResponse().getHeaders().set("x-trace-id", trace);
        ServerWebExchange next = exchange.mutate().request(withTrace).build();

        return chain.filter(next)
                .doOnError(e -> next.getAttributes().put(ERROR_ATTR, e))
                .doFinally(signal -> logger.logRequest(next, trace, start, (System.nanoTime() - t0) / 1_000_000));
    }
}
