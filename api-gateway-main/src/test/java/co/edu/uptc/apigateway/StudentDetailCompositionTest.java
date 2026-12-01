package co.edu.uptc.apigateway;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class StudentDetailCompositionTest {

    static MockWebServer students = new MockWebServer();
    static MockWebServer subjects = new MockWebServer();
    static MockWebServer enrollments = new MockWebServer();

    @Autowired
    WebTestClient webTestClient;

    @Value("${jwt.secret:uptc_sistemas_distribuidos_super_secret_jwt_key_2026_lab4!}")
    String jwtSecret;

    private String bearer(String role, Long studentId) {
        var builder = Jwts.builder()
                .subject("tester@uptc.edu.co")
                .claim("role", role)
                .expiration(new Date(System.currentTimeMillis() + 3_600_000));
        if (studentId != null) {
            builder.claim("studentId", studentId);
        }
        return "Bearer " + builder
                .signWith(Keys.hmacShaKeyFor(jwtSecret.getBytes(StandardCharsets.UTF_8)))
                .compact();
    }

    @BeforeAll
    static void start() throws IOException {
        students.start();
        subjects.start();
        enrollments.start();
    }

    @AfterAll
    static void stop() throws IOException {
        students.shutdown();
        subjects.shutdown();
        enrollments.shutdown();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("STUDENTS_SERVICE_URL", () -> "http://localhost:" + students.getPort());
        registry.add("SUBJECTS_SERVICE_URL", () -> "http://localhost:" + subjects.getPort());
        registry.add("ENROLLMENTS_SERVICE_URL", () -> "http://localhost:" + enrollments.getPort());
    }

    @Test
    void composesStudentEnrollmentsCoursesAndTeachers() throws Exception {
        students.enqueue(json(200, "{\"id\":12,\"firstName\":\"Laura\",\"lastName\":\"Gomez\"}"));

        enrollments.enqueue(json(200,
                "{\"content\":[{\"id\":40,\"studentId\":12,\"courseId\":7,\"grade\":4.5}]}"));

        subjects.enqueue(json(200, "{\"id\":7,\"subjectId\":4,\"teacherId\":3}"));
        subjects.enqueue(json(200, "{\"id\":3,\"firstName\":\"Ana\",\"lastName\":\"Ruiz\"}"));

        webTestClient.get()
                .uri("/api/students/12/detail")
                .header(HttpHeaders.AUTHORIZATION, bearer("ADMIN", null))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.student.id").isEqualTo(12)
                .jsonPath("$.enrollments[0].course.id").isEqualTo(7)
                .jsonPath("$.enrollments[0].teacher.id").isEqualTo(3)
                .jsonPath("$.enrollments[0].grade").isEqualTo(4.5);

        assertThat(students.takeRequest(2, TimeUnit.SECONDS).getPath())
                .isEqualTo("/api/students/12");

        assertThat(enrollments.takeRequest(2, TimeUnit.SECONDS).getPath())
                .isEqualTo("/api/enrollments?studentId=12");

        RecordedRequest course = subjects.takeRequest(2, TimeUnit.SECONDS);
        RecordedRequest teacher = subjects.takeRequest(2, TimeUnit.SECONDS);

        assertThat(course.getPath()).isEqualTo("/api/courses/7");
        assertThat(teacher.getPath()).isEqualTo("/api/teachers/3");
    }

    @Test
    void forwardsTraceIdToEveryModuleAndReturnsItInTheResponse() throws Exception {
        students.enqueue(json(200, "{\"id\":12}"));
        enrollments.enqueue(json(200, "{\"content\":[{\"id\":40,\"courseId\":7}]}"));
        subjects.enqueue(json(200, "{\"id\":7,\"teacherId\":3}"));
        subjects.enqueue(json(200, "{\"id\":3}"));

        webTestClient.get()
                .uri("/api/students/12/detail")
                .header(HttpHeaders.AUTHORIZATION, bearer("ADMIN", null))
                .header("x-trace-id", "trace-abc-12345")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("x-trace-id", "trace-abc-12345")
                .expectBody()
                .jsonPath("$.parcial").isEqualTo(false);

        assertThat(students.takeRequest(2, TimeUnit.SECONDS).getHeader("x-trace-id")).isEqualTo("trace-abc-12345");
        assertThat(enrollments.takeRequest(2, TimeUnit.SECONDS).getHeader("x-trace-id")).isEqualTo("trace-abc-12345");
        assertThat(subjects.takeRequest(2, TimeUnit.SECONDS).getHeader("x-trace-id")).isEqualTo("trace-abc-12345");
        assertThat(subjects.takeRequest(2, TimeUnit.SECONDS).getHeader("x-trace-id")).isEqualTo("trace-abc-12345");
    }

    @Test
    void createsATraceIdWhenTheRequestDoesNotCarryOne() throws Exception {
        students.enqueue(json(200, "{\"id\":12}"));
        enrollments.enqueue(json(200, "{\"content\":[]}"));

        String trace = webTestClient.get()
                .uri("/api/students/12/detail")
                .header(HttpHeaders.AUTHORIZATION, bearer("ADMIN", null))
                .exchange()
                .expectStatus().isOk()
                .returnResult(String.class)
                .getResponseHeaders().getFirst("x-trace-id");

        assertThat(trace).isNotBlank();
        assertThat(students.takeRequest(2, TimeUnit.SECONDS).getHeader("x-trace-id")).isEqualTo(trace);
        assertThat(enrollments.takeRequest(2, TimeUnit.SECONDS).getHeader("x-trace-id")).isEqualTo(trace);
    }

    @Test
    void marksResponseAsPartialWhenEnrollmentsModuleFails() throws Exception {
        students.enqueue(json(200, "{\"id\":12}"));
        enrollments.enqueue(json(500, "{\"error\":\"boom\"}"));

        webTestClient.get()
                .uri("/api/students/12/detail")
                .header(HttpHeaders.AUTHORIZATION, bearer("ADMIN", null))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.student.id").isEqualTo(12)
                .jsonPath("$.enrollments").isEmpty()
                .jsonPath("$.parcial").isEqualTo(true);

        students.takeRequest(2, TimeUnit.SECONDS);
        enrollments.takeRequest(2, TimeUnit.SECONDS);
    }

    @Test
    void marksResponseAsPartialWhenACourseNoLongerExists() throws Exception {
        students.enqueue(json(200, "{\"id\":12}"));
        enrollments.enqueue(json(200, "{\"content\":[{\"id\":40,\"courseId\":99}]}"));
        subjects.enqueue(json(404, "{\"message\":\"not found\"}"));

        webTestClient.get()
                .uri("/api/students/12/detail")
                .header(HttpHeaders.AUTHORIZATION, bearer("ADMIN", null))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.enrollments[0].id").isEqualTo(40)
                .jsonPath("$.enrollments[0].course").isEmpty()
                .jsonPath("$.parcial").isEqualTo(true);

        students.takeRequest(2, TimeUnit.SECONDS);
        enrollments.takeRequest(2, TimeUnit.SECONDS);
        subjects.takeRequest(2, TimeUnit.SECONDS);
    }

    @Test
    void returns404WhenTheStudentDoesNotExist() throws Exception {
        students.enqueue(json(404, "{\"message\":\"not found\"}"));

        webTestClient.get()
                .uri("/api/students/9999/detail")
                .header(HttpHeaders.AUTHORIZATION, bearer("ADMIN", null))
                .exchange()
                .expectStatus().isNotFound();

        students.takeRequest(2, TimeUnit.SECONDS);
    }

    @Test
    void rejectsDetailWithoutTokenAndNeverCallsTheModules() {
        int before = students.getRequestCount();

        webTestClient.get()
                .uri("/api/students/12/detail")
                .exchange()
                .expectStatus().isUnauthorized();

        assertThat(students.getRequestCount()).isEqualTo(before);
    }

    @Test
    void rejectsDetailWithInvalidToken() {
        webTestClient.get()
                .uri("/api/students/12/detail")
                .header(HttpHeaders.AUTHORIZATION, "Bearer esto.no.es.un.jwt")
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    void studentCannotSeeAnotherStudentsDetail() {
        int before = students.getRequestCount();

        webTestClient.get()
                .uri("/api/students/12/detail")
                .header(HttpHeaders.AUTHORIZATION, bearer("ESTUDIANTE", 5L))
                .exchange()
                .expectStatus().isForbidden();

        assertThat(students.getRequestCount()).isEqualTo(before);
    }

    @Test
    void studentCanSeeTheirOwnDetail() throws Exception {
        students.enqueue(json(200, "{\"id\":12}"));
        enrollments.enqueue(json(200, "{\"content\":[]}"));

        webTestClient.get()
                .uri("/api/students/12/detail")
                .header(HttpHeaders.AUTHORIZATION, bearer("ESTUDIANTE", 12L))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.student.id").isEqualTo(12);

        students.takeRequest(2, TimeUnit.SECONDS);
        enrollments.takeRequest(2, TimeUnit.SECONDS);
    }

    @Test
    void gatewayWritesItsOwnLogLineForDetail() throws Exception {
        students.enqueue(json(200, "{\"id\":12}"));
        enrollments.enqueue(json(200, "{\"content\":[]}"));

        java.io.PrintStream originalOut = System.out;
        java.io.ByteArrayOutputStream captured = new java.io.ByteArrayOutputStream();
        System.setOut(new java.io.PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            webTestClient.get()
                    .uri("/api/students/12/detail")
                    .header(HttpHeaders.AUTHORIZATION, bearer("ADMIN", null))
                    .header("x-trace-id", "trace-log-98765")
                    .exchange()
                    .expectStatus().isOk();

            String out = "";
            for (int i = 0; i < 40; i++) {
                out = captured.toString(StandardCharsets.UTF_8);
                if (out.contains("trace-log-98765")) break;
                Thread.sleep(50);
            }
            assertThat(out).contains("\"trace_id\":\"trace-log-98765\"");
            assertThat(out).contains("\"path\":\"/api/students/12/detail\"");
            assertThat(out).contains("\"status\":200");
            assertThat(out).contains("\"role\":\"ADMIN\"");
        } finally {
            System.setOut(originalOut);
        }

        students.takeRequest(2, TimeUnit.SECONDS);
        enrollments.takeRequest(2, TimeUnit.SECONDS);
    }

    private static MockResponse json(int status, String body) {
        return new MockResponse()
                .setResponseCode(status)
                .addHeader("Content-Type", "application/json")
                .setBody(body);
    }
}
