package br.com.lumilivre.api.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import java.util.stream.Stream;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.server.ResponseStatusException;

import br.com.lumilivre.api.security.CustomUserDetailsService;
import br.com.lumilivre.api.security.JwtUtil;
import br.com.lumilivre.api.service.LoanService;

/**
 * Pedido que o servidor não consegue ler é erro de quem chamou: 4xx, com o corpo padrão
 * e um aviso no log. Os envios passam pelo servidor HTTP de verdade, porque o MockMvc
 * não lê o multipart nem aplica o limite de tamanho.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:lumilivre_unreadable;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "spring.servlet.multipart.max-file-size=1KB"
})
@AutoConfigureMockMvc
@WithMockUser(roles = "ADMIN")
class UnreadableRequestStatusTest {

    private static final UUID ID = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final String COUNT = "/api/loans/active-and-overdue/count";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper json;

    @Autowired
    private JwtUtil jwtUtil;

    @LocalServerPort
    private int port;

    @MockBean
    private LoanService loanService;

    @MockBean
    private CustomUserDetailsService userDetailsService;

    private final Logger logger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private final ListAppender<ILoggingEvent> logged = new ListAppender<>();

    @BeforeEach
    void captureLog() {
        logged.start();
        logger.addAppender(logged);
    }

    @AfterEach
    void releaseLog() {
        logger.detachAppender(logged);
    }

    static Stream<Arguments> unreadableRequests() {
        String loan = "/api/loans/" + ID;
        return Stream.of(
                Arguments.of("body that is not JSON", put(loan).contentType(MediaType.APPLICATION_JSON)
                        .content("{not json"), 400),
                Arguments.of("unreadable date", put(loan).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dueAt\":\"31/02/2026\"}"), 400),
                Arguments.of("unknown enum value", put("/api/users/" + ID).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"BOGUS\"}"), 400),
                Arguments.of("empty body", put(loan).contentType(MediaType.APPLICATION_JSON), 400),
                Arguments.of("missing query parameter", delete("/api/reservations/" + ID + "/cancel"), 400),
                Arguments.of("missing upload part", multipart("/api/contents"), 400),
                Arguments.of("upload route without multipart", post("/api/imports/readers")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"), 400),
                Arguments.of("content type not taken", put(loan).contentType(MediaType.TEXT_PLAIN)
                        .content("text"), 415),
                Arguments.of("Accept not served", get(COUNT).accept(MediaType.IMAGE_PNG), 406));
    }

    @ParameterizedTest(name = "{0} answers {2}")
    @MethodSource("unreadableRequests")
    void anUnreadableRequestAnswersItsOwn4xx(String scenario, RequestBuilder request, int status) throws Exception {
        MockHttpServletResponse response = mockMvc.perform(request).andReturn().getResponse();

        assertRefused(status, response.getStatus(), response.getContentAsString());
        assertThat(response.getHeader("Content-Language")).isNotBlank();
    }

    @Test
    void theHeadersOfTheFrameworkAreKept() throws Exception {
        MockHttpServletResponse response = mockMvc.perform(post("/api/contents")
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn().getResponse();

        assertRefused(415, response.getStatus(), response.getContentAsString());
        assertThat(response.getHeader("Accept")).isEqualTo(MediaType.MULTIPART_FORM_DATA_VALUE);
    }

    @Test
    void anUploadAboveTheLimitAnswers413() throws Exception {
        HttpResponse<String> response = upload("multipart/form-data; boundary=x", part("a".repeat(2048)) + "--x--\r\n");

        assertRefused(413, response.statusCode(), response.body());
    }

    @Test
    void anUploadWithoutBoundaryAnswers400() throws Exception {
        HttpResponse<String> response = upload("multipart/form-data", part("a") + "--x--\r\n");

        assertRefused(400, response.statusCode(), response.body());
    }

    @Test
    void anUploadCutInTheMiddleAnswers400() throws Exception {
        HttpResponse<String> response = upload("multipart/form-data; boundary=x", part("a"));

        assertRefused(400, response.statusCode(), response.body());
    }

    static Stream<RuntimeException> serverFailures() {
        return Stream.of(
                new AsyncRequestTimeoutException(),
                new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE),
                new MultipartException("synthetic", new IOException("synthetic disk failure")));
    }

    @ParameterizedTest
    @MethodSource("serverFailures")
    void aServerFailureStays500AndIsLoggedAsAnError(RuntimeException failure) throws Exception {
        when(loanService.getContagemEmprestimosAtivosEAtrasados()).thenThrow(failure);

        assertThat(mockMvc.perform(get(COUNT)).andReturn().getResponse().getStatus()).isEqualTo(500);
        assertThat(logged.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.ERROR);
            assertThat(event.getThrowableProxy()).isNotNull();
        });
    }

    private void assertRefused(int expected, int status, String body) throws Exception {
        assertThat(status).isEqualTo(expected);
        JsonNode error = json.readTree(body);
        assertThat(error.path("status").asInt()).isEqualTo(expected);
        assertThat(error.path("path").asText()).startsWith("/api/");
        assertThat(error.path("error").asText()).isNotBlank();
        assertThat(error.path("message").asText()).isNotBlank();
        assertThat(body).doesNotContain("Exception", "java.", "BOGUS", "LIBRARIAN", "31/02/2026",
                "readerRegistrationNumber", "boundary");
        assertThat(logged.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getThrowableProxy()).isNull();
            assertThat(event.getFormattedMessage()).doesNotContain("\n", "31/02/2026");
        });
    }

    private static String part(String content) {
        return "--x\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.csv\"\r\n\r\n" + content + "\r\n";
    }

    private HttpResponse<String> upload(String contentType, String body) throws Exception {
        UserDetails admin = User.withUsername("admin@example.com").password("synthetic").roles("ADMIN").build();
        when(userDetailsService.loadUserByUsername(admin.getUsername())).thenReturn(admin);
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/imports/readers"))
                        .header("Authorization", "Bearer " + jwtUtil.generateToken(admin, 0))
                        .header("Content-Type", contentType)
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
