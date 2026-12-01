package edu.uptc.enrollments.client;

import edu.uptc.enrollments.exception.RemoteResourceNotFoundException;
import edu.uptc.enrollments.exception.ServiceUnavailableException;
import org.slf4j.Logger;
import org.slf4j.MDC;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;

/**
 * B1 · Validar al escribir: pregunta a Estudiantes y Materias antes de guardar.
 * Timeout de 2 s y 1 reintento. 404 -> RemoteResourceNotFoundException; cualquier otra falla -> 503.
 */
@Component
public class DirectoryClient {

    private static final Logger log = LoggerFactory.getLogger(DirectoryClient.class);
    private static final int MAX_ATTEMPTS = 2; // 1 intento + 1 reintento

    private final RestClient students;
    private final RestClient subjects;

    public DirectoryClient(
            @Value("${clients.students.url:http://localhost:8081}") String studentsUrl,
            @Value("${clients.subjects.url:http://localhost:8082}") String subjectsUrl,
            @Value("${clients.timeout-ms:2000}") long timeoutMs) {
        this.students = build(studentsUrl, timeoutMs);
        this.subjects = build(subjectsUrl, timeoutMs);
    }

    private static RestClient build(String baseUrl, long timeoutMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofMillis(timeoutMs));
        factory.setReadTimeout(Duration.ofMillis(timeoutMs));
        return RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    public StudentInfo getStudent(Long id) {
        return fetch(students, "/api/students/{id}", id, StudentInfo.class, "students-service");
    }

    public CourseInfo getCourse(Long id) {
        return fetch(subjects, "/api/courses/{id}", id, CourseInfo.class, "subjects-service");
    }

    private <T> T fetch(RestClient client, String uri, Long id, Class<T> type, String serviceName) {
        RestClientException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                String trace = MDC.get("trace_id"); // lo pone RequestLogFilter; así la traza sigue entre módulos
                RestClient.RequestHeadersSpec<?> spec = client.get().uri(uri, id);
                if (trace != null) {
                    spec = spec.header("x-trace-id", trace);
                }
                T body = spec.retrieve().body(type);
                if (body == null) {
                    throw new RemoteResourceNotFoundException(serviceName + " returned an empty body for id " + id);
                }
                return body;
            } catch (HttpClientErrorException.NotFound e) {
                throw new RemoteResourceNotFoundException(serviceName + ": id " + id + " not found");
            } catch (RestClientException e) {
                last = e;
                log.warn("{} attempt {}/{} failed for id {}: {}", serviceName, attempt, MAX_ATTEMPTS, id, e.getMessage());
            }
        }
        throw new ServiceUnavailableException(serviceName + " is not responding", last);
    }
}
