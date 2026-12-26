package br.com.lumilivre.api.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.cache.CacheManager;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.jayway.jsonpath.JsonPath;

import br.com.lumilivre.api.enums.Role;
import br.com.lumilivre.api.model.AppUser;
import br.com.lumilivre.api.security.CustomUserDetails;
import br.com.lumilivre.api.service.AccessLogService;
import br.com.lumilivre.api.service.DueDateNotificationJob;
import br.com.lumilivre.api.service.infra.bookmetadata.BookMetadataChain;
import br.com.lumilivre.api.service.infra.storage.StorageProvider;
import jakarta.persistence.EntityManagerFactory;

/**
 * Teto de comandos SQL de cada rota, com 1 e com 20 linhas em que cada linha tem
 * leitor, curso, turno, modulo, livro e CDD proprios.
 *
 * <p>Uma relacao que volta a ser carregada linha a linha passa do teto com 20 linhas;
 * uma relacao LAZY que a consulta esqueceu de trazer responde 500, porque
 * {@code open-in-view} esta desligado.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "app.scheduling.enabled=false",
        "spring.flyway.locations=classpath:db/migration",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.properties.hibernate.generate_statistics=true",
        // Pagina cortada em memoria vira erro, e nao um aviso no log.
        "spring.jpa.properties.hibernate.query.fail_on_pagination_over_collection_fetch=true"
})
@AutoConfigureMockMvc
class RelationQueriesPostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("lumilivre_relations")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void datasourceProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    private static final int MANY = 20;

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private CacheManager cacheManager;
    @Autowired private DueDateNotificationJob dueDateJob;
    @Autowired private EntityManagerFactory entityManagerFactory;
    // A trilha de acessos grava uma linha por uso; aqui conta so o que a rota le.
    @MockBean private AccessLogService accessLogService;
    @MockBean private StorageProvider storageProvider;
    @MockBean private BookMetadataChain bookMetadataChain;

    /** {@code rows} e o caminho da lista na resposta; "-" para uma ficha ou um PDF. */
    @ParameterizedTest(name = "{0} <= {2}")
    @CsvSource({
            // Livros: as paginas pagam a consulta e o count.
            "/api/books, $.content, 2",
            "/api/books/search?q=Livro, $.content, 2",
            "/api/books/grouped, $.content, 2",
            "/api/books/advanced, $.content, 2",
            "/api/books/public/search?q=Livro, $.content, 2",
            "/api/books/genres/Genero?size=20, $.content, 2",
            "/api/books/catalog, $, 1",
            "/api/books/{book}, -, 2",
            // Exemplares: a existencia do livro e a lista.
            "/api/book-copies/by-book/{book}, $, 2",
            // Leitores.
            "/api/readers, $.content, 2",
            "/api/readers?q=Leitor, $.content, 2",
            "/api/readers/search?name=Leitor, $.content, 2",
            "/api/readers/R1, -, 1",
            "/api/readers/ranking?top=20, $, 2",
            // Leitor, emprestimos, solicitacoes e reservas.
            "/api/readers/R1/export, $.reservations, 4",
            // Emprestimos.
            "/api/loans, $.content, 2",
            "/api/loans/active-and-overdue, $, 1",
            "/api/loans/reader/R1, $, 1",
            "/api/loans/reader/R1/history, $, 1",
            // Solicitacoes.
            "/api/loan-requests, $, 1",
            "/api/loan-requests/pending, $, 1",
            "/api/loan-requests/reader/R1, $, 1",
            // Relatorios em PDF; leitores e livros contam emprestimos e exemplares a parte.
            "/api/reports/loans, -, 1",
            "/api/reports/readers, -, 2",
            "/api/reports/books, -, 2",
            "/api/reports/copies, -, 1"
    })
    void aRouteCostsTheSameWithOneRowOrTwenty(String route, String rows, long ceiling) throws Exception {
        long withOne = statementsOf(route, rows, 1);
        long withMany = statementsOf(route, rows, MANY);

        assertThat(withOne).as("%s com 1 linha", route).isLessThanOrEqualTo(ceiling);
        assertThat(withMany).as("%s com %d linhas", route, MANY).isLessThanOrEqualTo(ceiling);
    }

    /** Cada lembrete custa a sua gravacao; a leitura e uma so. */
    @ParameterizedTest
    @ValueSource(ints = {1, MANY})
    void theDueDateJobReadsEveryLoanInOneStatement(int rows) {
        library(rows);
        Statistics statistics = statistics();

        dueDateJob.enviarLembretes(OffsetDateTime.now());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_event", Integer.class)).isEqualTo(rows);
        assertThat(statistics.getPrepareStatementCount() - statistics.getEntityInsertCount())
                .as("Hibernate reads with %d rows", rows).isEqualTo(1);
    }

    /** As respostas de escrita saem depois da transacao: o que elas mostram tem de vir carregado. */
    @Test
    void theAnswersOfTheWritesStillCarryTheirRelations() throws Exception {
        library(2);
        UUID loan = jdbc.queryForObject("""
                SELECT l.id FROM loan l JOIN reader r ON r.id = l.reader_id
                WHERE r.registration_number = 'R2' AND l.status = 'ACTIVE'
                """, UUID.class);
        String dates = """
                {"readerRegistrationNumber": "R2", "copyCode": "%s", "borrowedAt": "%s", "dueAt": "%s"}
                """;
        OffsetDateTime now = OffsetDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        // O toString omite os segundos no segundo zero, e a API recusaria a data.
        String borrowedAt = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(now);
        String dueAt = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(now.plusDays(5));

        staff(put("/api/loans/" + loan), dates.formatted("L2", borrowedAt, dueAt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bookTitle").value("Livro 2"))
                .andExpect(jsonPath("$.readerName").value("Leitor 2"))
                .andExpect(jsonPath("$.courseName").value("Curso 2"));
        staff(put("/api/loans/" + loan + "/close"), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bookTitle").value("Livro 2"))
                .andExpect(jsonPath("$.courseName").value("Curso 2"));
        staff(post("/api/loans"), dates.formatted("L2", borrowedAt, dueAt))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.bookTitle").value("Livro 2"))
                .andExpect(jsonPath("$.courseName").value("Curso 2"));
        staff(put("/api/readers/R2"), """
                {"fullName": "Leitor 2", "courseId": %d, "studyShiftId": %d, "academicModuleId": %d}
                """.formatted(idOf("course", "Curso 1"), idOf("study_shift", "Turno 1"),
                idOf("academic_module", "Modulo 1")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.courseName").value("Curso 1"))
                .andExpect(jsonPath("$.studyShiftName").value("Turno 1"))
                .andExpect(jsonPath("$.academicModuleName").value("Modulo 1"));
        staff(put("/api/books/" + bookId()), """
                {"title": "Livro 1", "author": "Autor", "publisher": "Editora", "ageRating": "GENERAL",
                 "coverType": "PAPERBACK", "deweyCode": "T.2"}
                """)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deweyCode").value("T.2 - CDD 2"));
        staff(post("/api/reservations"), """
                {"readerRegistrationNumber": "R2", "bookId": "%s"}
                """.formatted(bookId()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.readerName").value("Leitor 2"))
                .andExpect(jsonPath("$.bookTitle").value("Livro 1"));
    }

    private long statementsOf(String route, String rows, int size) throws Exception {
        library(size);
        MockHttpServletRequestBuilder request = get(route.replace("{book}", bookId().toString()));
        Statistics statistics = statistics();

        String body = staff(request, null).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        long statements = statistics.getPrepareStatementCount();
        if (rows.equals("-")) {
            assertThat(body).isNotEmpty();
        } else {
            // Sem isto uma lista vazia passaria de graca. O catalogo tem um bloco por genero.
            assertThat(JsonPath.<Integer>read(body, rows + ".length()")).isGreaterThanOrEqualTo(size);
        }
        return statements;
    }

    private ResultActions staff(MockHttpServletRequestBuilder request, String json) throws Exception {
        AppUser librarian = AppUser.builder().id(UUID.randomUUID()).email("staff@lumilivre.test")
                .role(Role.LIBRARIAN).build();
        if (json != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(json);
        }
        return mockMvc.perform(request.with(user(new CustomUserDetails(librarian))));
    }

    private Statistics statistics() {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.clear();
        return statistics;
    }

    private UUID bookId() {
        return jdbc.queryForObject("SELECT id FROM book WHERE title = 'Livro 1'", UUID.class);
    }

    private Integer idOf(String table, String name) {
        return jdbc.queryForObject("SELECT id FROM " + table + " WHERE name = ?", Integer.class, name);
    }

    /**
     * {@code size} leitores e livros, cada um com as suas relacoes. O leitor 1 ainda tem
     * {@code size} emprestimos abertos, devolvidos, solicitacoes e reservas, e o livro 1
     * tem {@code size} exemplares a mais. Leitor par nao tem conta de acesso.
     */
    private void library(int size) {
        jdbc.execute("TRUNCATE reader, app_user, book, outbox_event CASCADE");
        for (String table : new String[] {"course", "study_shift", "academic_module", "genre", "dewey_classification"}) {
            jdbc.execute("TRUNCATE " + table + " CASCADE");
        }
        cacheManager.getCacheNames().forEach(name -> cacheManager.getCache(name).clear());

        String series = " FROM generate_series(1, " + size + ") i";
        jdbc.execute("INSERT INTO course (name) SELECT 'Curso ' || i" + series);
        jdbc.execute("INSERT INTO study_shift (name) SELECT 'Turno ' || i" + series);
        jdbc.execute("INSERT INTO academic_module (name) SELECT 'Modulo ' || i" + series);
        jdbc.execute("INSERT INTO genre (name) SELECT 'Genero ' || i" + series);
        jdbc.execute("INSERT INTO genre (name) VALUES ('Genero')");
        jdbc.execute("INSERT INTO dewey_classification (code, description) SELECT 'T.' || i, 'CDD ' || i" + series);
        jdbc.execute("""
                INSERT INTO reader (registration_number, full_name, email, course_id, study_shift_id, academic_module_id)
                SELECT 'R' || i, 'Leitor ' || i, 'r' || i || '@lumilivre.test', c.id, s.id, m.id
                """ + series + """
                 JOIN course c ON c.name = 'Curso ' || i
                 JOIN study_shift s ON s.name = 'Turno ' || i
                 JOIN academic_module m ON m.name = 'Modulo ' || i
                """);
        jdbc.execute("""
                INSERT INTO app_user (email, role, reader_id)
                SELECT email, 'READER', id FROM reader WHERE right(registration_number, 1)::int % 2 = 1
                """);
        jdbc.execute("""
                INSERT INTO book (title, author, publisher, age_rating, dewey_code)
                SELECT 'Livro ' || i, 'Autor', 'Editora', 'GENERAL', 'T.' || i
                """ + series);
        jdbc.execute("""
                INSERT INTO book_genre (book_id, genre_id)
                SELECT b.id, g.id FROM book b JOIN genre g
                  ON g.name = 'Genero' OR g.name = replace(b.title, 'Livro', 'Genero')
                """);
        // L: emprestimo de cada leitor; A: aberto do leitor 1; H: historico, solicitacao e estante.
        jdbc.execute("""
                INSERT INTO book_copy (copy_code, book_id, shelf_location, status)
                SELECT k || replace(b.title, 'Livro ', ''), b.id, 'A-01', CASE k WHEN 'H' THEN 'AVAILABLE' ELSE 'BORROWED' END
                FROM book b, unnest(ARRAY['L', 'A', 'H']) k
                """);
        jdbc.execute("INSERT INTO book_copy (copy_code, book_id, shelf_location) SELECT 'X' || i, "
                + "(SELECT id FROM book WHERE title = 'Livro 1'), 'A-02'" + series);
        String ownLoan = "c.copy_code LIKE 'L%' AND r.registration_number = 'R' || substr(c.copy_code, 2)";
        jdbc.execute("""
                INSERT INTO loan (reader_id, book_copy_id, borrowed_at, due_at, status)
                SELECT r.id, c.id, now() - interval '13 days', now() + interval '1 day', 'ACTIVE'
                FROM reader r JOIN book_copy c ON (%s) OR (c.copy_code LIKE 'A%%' AND r.registration_number = 'R1')
                """.formatted(ownLoan));
        jdbc.execute("""
                INSERT INTO loan (reader_id, book_copy_id, borrowed_at, due_at, returned_at, status)
                SELECT r.id, c.id, now() - interval '40 days', now() - interval '30 days', now() - interval '31 days', 'COMPLETED'
                FROM reader r JOIN book_copy c ON c.copy_code LIKE 'H%' AND r.registration_number = 'R1'
                """);
        jdbc.execute("""
                INSERT INTO loan_request (reader_id, book_copy_id, status)
                SELECT r.id, c.id, 'PENDING' FROM reader r JOIN book_copy c ON c.copy_code LIKE 'H%'
                 AND (r.registration_number = 'R1' OR r.registration_number = 'R' || substr(c.copy_code, 2))
                """);
        jdbc.execute("""
                INSERT INTO reservation (reader_id, book_id, status, queue_position)
                SELECT r.id, b.id, 'WAITING', 1 FROM reader r, book b WHERE r.registration_number = 'R1'
                """);
    }
}
