
package co.edu.uptc.apigateway.cache;

import org.reactivestreams.Publisher;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;

@Component
public class SubjectCacheGlobalFilter implements GlobalFilter, Ordered {

    private static final String X_CACHE_HEADER = "X-Cache";

    private final RedisCacheService redisCacheService;

    public SubjectCacheGlobalFilter(RedisCacheService redisCacheService) {
        this.redisCacheService = redisCacheService;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        String path = request.getPath().value();

        if (!path.startsWith("/api/subjects")) {
            return chain.filter(exchange);
        }

        HttpMethod method = request.getMethod();

        // Invalidar la caché después de operaciones de escritura exitosas.
        if (method == HttpMethod.POST || method == HttpMethod.PUT
                || method == HttpMethod.DELETE || method == HttpMethod.PATCH) {

            return chain.filter(exchange).then(Mono.defer(() -> {
                var status = exchange.getResponse().getStatusCode();

                if (status != null && status.is2xxSuccessful()) {
                    return redisCacheService.invalidateSubjectsCache().then();
                }

                return Mono.empty();
            }));
        }

        if (method != HttpMethod.GET || !redisCacheService.isCacheEnabled()) {
            return chain.filter(exchange);
        }

        // No almacenar descargas de documentos.
        if (path.endsWith("/pdf") || path.endsWith("/pdf-url")
                || path.contains("/documents")) {
            return chain.filter(exchange);
        }

        String rawQuery = request.getURI().getRawQuery();
        String normalizedQuery = rawQuery != null ? rawQuery : "";

        return redisCacheService.getVersion().flatMap(version -> {
            String cacheKey = "subjects:catalog:v" + version
                    + ":" + path + "?" + normalizedQuery;

            return redisCacheService.get(cacheKey)
                    .flatMap(cachedBody -> {
                        // CACHE HIT
                        ServerHttpResponse response = exchange.getResponse();

                        response.setStatusCode(HttpStatus.OK);
                        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                        response.getHeaders().set(X_CACHE_HEADER, "HIT");

                        byte[] bytes = cachedBody.getBytes(StandardCharsets.UTF_8);
                        response.getHeaders().setContentLength(bytes.length);

                        return response.writeWith(
                                Mono.just(response.bufferFactory().wrap(bytes)))
                                .thenReturn(Boolean.TRUE);
                    })
                    .switchIfEmpty(Mono.defer(() -> {
                        // CACHE MISS
                        ServerHttpResponse originalResponse = exchange.getResponse();
                        originalResponse.getHeaders().set(X_CACHE_HEADER, "MISS");

                        DataBufferFactory bufferFactory = originalResponse.bufferFactory();

                        ServerHttpResponseDecorator decoratedResponse =
                                new ServerHttpResponseDecorator(originalResponse) {

                            @Override
                            public Mono<Void> writeWith(
                                    Publisher<? extends DataBuffer> body) {

                                var status = getStatusCode();

                                // Solo almacenar respuestas exitosas.
                                if (status == null || !status.is2xxSuccessful()) {
                                    return super.writeWith(body);
                                }

                                return DataBufferUtils.join(body)
                                        .defaultIfEmpty(
                                                bufferFactory.wrap(new byte[0]))
                                        .flatMap(joinedBuffer -> {
                                            byte[] responseBytes =
                                                    new byte[joinedBuffer.readableByteCount()];

                                            joinedBuffer.read(responseBytes);
                                            DataBufferUtils.release(joinedBuffer);

                                            String responseString = new String(
                                                    responseBytes,
                                                    StandardCharsets.UTF_8);

                                            // Guardar en Redis antes de enviar
                                            // la respuesta al cliente.
                                            return redisCacheService
                                                    .set(cacheKey, responseString)
                                                    .then(Mono.defer(() -> super.writeWith(
                                                            Mono.just(
                                                                    bufferFactory.wrap(
                                                                            responseBytes)))));
                                        });
                            }
                        };

                        return chain.filter(
                                exchange.mutate()
                                        .response(decoratedResponse)
                                        .build())
                                .thenReturn(Boolean.TRUE);
                    }));
        }).then();
    }

    @Override
    public int getOrder() {
        return -1;
    }
}
