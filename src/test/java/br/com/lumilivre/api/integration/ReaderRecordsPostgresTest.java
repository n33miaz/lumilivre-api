package br.com.lumilivre.api.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import br.com.lumilivre.api.enums.AgeRating;
import br.com.lumilivre.api.enums.LoanRequestStatus;
import br.com.lumilivre.api.enums.LoanStatus;
import br.com.lumilivre.api.enums.PenaltyCode;
import br.com.lumilivre.api.enums.ReservationStatus;
import br.com.lumilivre.api.enums.Role;
import br.com.lumilivre.api.model.AppUser;
import br.com.lumilivre.api.model.Book;
import br.com.lumilivre.api.model.BookCopy;
import br.com.lumilivre.api.model.BookInterest;
import br.com.lumilivre.api.model.Loan;
import br.com.lumilivre.api.model.LoanRequest;
import br.com.lumilivre.api.model.PasswordResetToken;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.model.Reservation;
import br.com.lumilivre.api.repository.AppUserRepository;
import br.com.lumilivre.api.repository.BookCopyRepository;
import br.com.lumilivre.api.repository.BookInterestRepository;
import br.com.lumilivre.api.repository.BookRepository;
import br.com.lumilivre.api.repository.LoanRepository;
import br.com.lumilivre.api.repository.LoanRequestRepository;
import br.com.lumilivre.api.repository.PasswordResetTokenRepository;
import br.com.lumilivre.api.repository.ReaderRepository;
import br.com.lumilivre.api.repository.ReservationRepository;
import br.com.lumilivre.api.service.AuthService;
import br.com.lumilivre.api.service.ReaderRecordsService;
import br.com.lumilivre.api.service.infra.storage.StorageBucket;
import br.com.lumilivre.api.service.infra.storage.StorageException;
import br.com.lumilivre.api.service.infra.storage.StorageProvider;

/** Exportar e apagar os dados de um leitor pela API inteira, contra o schema de verdade. */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "app.scheduling.enabled=false",
        "spring.flyway.locations=classpath:db/migration",
        "spring.jpa.hibernate.ddl-auto=validate",
        "lumilivre.logs.retention-days=30",
        "lumilivre.rate-limit.auth.capacity=10000"
})
@AutoConfigureMockMvc
class ReaderRecordsPostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("lumilivre_reader_records")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void datasourceProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    private static final String NAME = "Ada Lovelace Byron";
    private static final String CPF = "52998224725";
    private static final String PHONE = "11987654321";
    private static final String PHOTO = "https://cdn.test/ada.png";
    private static final String PASSWORD = "chuva-de-papel-77";
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-06-30T15:00:00Z");

    @Autowired private MockMvc mockMvc;
    @Autowired private ReaderRecordsService recordsService;
    @Autowired private AuthService authService;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private ReaderRepository readerRepository;
    @Autowired private AppUserRepository appUserRepository;
    @Autowired private BookRepository bookRepository;
    @Autowired private BookCopyRepository copyRepository;
    @Autowired private BookInterestRepository interestRepository;
    @Autowired private LoanRepository loanRepository;
    @Autowired private LoanRequestRepository requestRepository;
    @Autowired private ReservationRepository reservationRepository;
    @Autowired private PasswordResetTokenRepository tokenRepository;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate transaction;
    @MockBean private StorageProvider storage;

    private String number;
    private String email;
    private Reader reader;
    private AppUser account;
    private AppUser admin;
    private AppUser librarian;
    private BookCopy copy;

    @BeforeEach
    void aReaderWithAnAccount() {
        // Contêiner só desta classe: cada teste parte do banco vazio.
        jdbc.execute("TRUNCATE reader, app_user, book, audit_log, access_log, outbox_event CASCADE");
        number = shortId();
        email = number + "@example.test";
        reader = readerRepository.save(Reader.builder()
                .registrationNumber(number).fullName(NAME).cpf(CPF).phoneNumber(PHONE).email(email)
                .birthDate(LocalDate.of(2008, 12, 10)).avatarUrl(PHOTO)
                .postalCode("01310100").street("Rua das Flores").addressComplement("Bloco B").district("Centro")
                .city("Cidade Teste").stateCode("SP").streetNumber(42)
                .penaltyCode(PenaltyCode.WARNING).penaltyExpiresAt(OffsetDateTime.now().plusDays(3))
                .build());
        account = account(email, Role.READER, reader);
        admin = account("admin@staff.test", Role.ADMIN, null);
        librarian = account("librarian@staff.test", Role.LIBRARIAN, null);
        copy = newCopy();
    }

    enum History { LOAN, REQUEST, RESERVATION }

    @ParameterizedTest
    @CsvSource({
            "readers, LOAN", "readers, REQUEST", "readers, RESERVATION",
            "books, LOAN", "books, REQUEST", "books, RESERVATION",
            "book-copies, LOAN", "book-copies, REQUEST"
    })
    void deletingARecordWithHistoryAnswers409(String resource, History history) throws Exception {
        switch (history) {
            case LOAN -> loan(LoanStatus.COMPLETED);
            case REQUEST -> request(LoanRequestStatus.REJECTED);
            case RESERVATION -> reservation(reader, ReservationStatus.EXPIRED, 1);
        }
        String id = switch (resource) {
            case "readers" -> number;
            case "books" -> copy.getBook().getId().toString();
            default -> copy.getCopyCode();
        };

        mockMvc.perform(delete("/api/" + resource + "/" + id)
                        .header("Authorization", bearer(librarian)).header("Accept-Language", "en-US"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RECORD_IN_USE"))
                .andExpect(jsonPath("$.message").value(containsString("linked to other records")))
                .andExpect(content().string(not(containsString("fk_"))))
                .andExpect(content().string(not(containsString("constraint"))));

        assertThat(readerRepository.existsById(reader.getId())).isTrue();
        assertThat(appUserRepository.existsById(account.getId())).isTrue();
        assertThat(copyRepository.existsById(copy.getId())).isTrue();
    }

    @Test
    void aReaderExportsEverythingKeptAboutThem() throws Exception {
        loan(LoanStatus.COMPLETED);
        loan(LoanStatus.OVERDUE);
        request(LoanRequestStatus.PENDING);
        reservation(reader, ReservationStatus.WAITING, 2);
        Reader other = readerRepository.save(Reader.builder()
                .registrationNumber(shortId()).fullName("Grace Hopper").build());
        reservation(other, ReservationStatus.WAITING, 1);

        export(account)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.registration.registrationNumber").value(number))
                .andExpect(jsonPath("$.registration.fullName").value(NAME))
                .andExpect(jsonPath("$.registration.cpf").value(CPF))
                .andExpect(jsonPath("$.registration.birthDate").value("2008-12-10"))
                .andExpect(jsonPath("$.contact.email").value(email))
                .andExpect(jsonPath("$.contact.phoneNumber").value(PHONE))
                .andExpect(jsonPath("$.contact.street").value("Rua das Flores"))
                .andExpect(jsonPath("$.loans.length()").value(2))
                .andExpect(jsonPath("$.loans[0].bookTitle").value("Livro Teste"))
                .andExpect(jsonPath("$.requests.length()").value(1))
                .andExpect(jsonPath("$.requests[0].status.code").value("PENDING"))
                .andExpect(jsonPath("$.reservations.length()").value(1))
                .andExpect(jsonPath("$.reservations[0].queuePosition").value(2))
                .andExpect(jsonPath("$.penalties.current.code").value("WARNING"))
                .andExpect(jsonPath("$.penalties.expiresAt").isNotEmpty())
                .andExpect(jsonPath("$.penalties.fromLoans.length()").value(1))
                .andExpect(jsonPath("$.penalties.fromLoans[0].penalty.code").value("WARNING"))
                .andExpect(content().string(not(containsString("Grace Hopper"))))
                .andExpect(content().string(not(containsString("password"))))
                .andExpect(content().string(not(containsString("token"))))
                .andExpect(content().string(not(containsString(account.getPasswordHash()))));
    }

    @Test
    void anotherReaderCannotExport() throws Exception {
        Reader other = readerRepository.save(Reader.builder()
                .registrationNumber(shortId()).fullName("Grace Hopper").build());

        export(account("other@example.test", Role.READER, other)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/readers/" + number + "/export")).andExpect(status().isUnauthorized());
    }

    @Test
    void staffExportsAnyReader() throws Exception {
        export(librarian).andExpect(status().isOk()).andExpect(jsonPath("$.registration.fullName").value(NAME));
        export(admin).andExpect(status().isOk());
        mockMvc.perform(get("/api/readers/99999/export").header("Authorization", bearer(admin)))
                .andExpect(status().isNotFound());
    }

    @ParameterizedTest
    @EnumSource(value = LoanStatus.class, names = {"ACTIVE", "OVERDUE"})
    void anOpenLoanRefusesTheErasure(LoanStatus open) throws Exception {
        loan(open);

        anonymize(admin, number)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("open loan")));

        assertNothingWasErased();
    }

    @Test
    void aLoanBeingRecordedIsSeenByTheErasure() {
        CompletableFuture<Integer> erasure = new CompletableFuture<>();
        transaction.executeWithoutResult(status -> {
            loan(LoanStatus.ACTIVE);
            loanRepository.flush();
            CompletableFuture.runAsync(() -> {
                try {
                    erasure.complete(anonymize(admin, number).andReturn().getResponse().getStatus());
                } catch (Exception e) {
                    erasure.completeExceptionally(e);
                }
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!erasure.isDone() && !someoneWaitsForALock()) {
                assertThat(System.nanoTime()).as("the erasure neither ended nor waited").isLessThan(deadline);
                Thread.onSpinWait();
            }
        });

        assertThat(erasure.join()).isEqualTo(400);
        assertThat(readerRepository.findById(reader.getId()).orElseThrow().getFullName()).isEqualTo(NAME);
    }

    @Test
    void onlyAnAdministratorWithTheRightNumberErases() throws Exception {
        anonymize(librarian, number).andExpect(status().isForbidden());
        anonymize(account, number).andExpect(status().isForbidden());
        anonymize(admin, "99999").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("confirm")));
        mockMvc.perform(post("/api/readers/" + number + "/anonymize").header("Authorization", bearer(admin))
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isBadRequest());

        assertNothingWasErased();
    }

    @Test
    void theErasureLeavesNoPersonalDataAndKeepsTheStatistics() throws Exception {
        loan(LoanStatus.COMPLETED);
        LoanRequest pending = request(LoanRequestStatus.PENDING);
        LoanRequest rejected = request(LoanRequestStatus.REJECTED);
        Reservation waiting = reservation(reader, ReservationStatus.WAITING, 1);
        Reservation expired = reservation(reader, ReservationStatus.EXPIRED, 2);
        interestRepository.save(BookInterest.builder().reader(reader).book(copy.getBook()).build());
        tokenRepository.save(new PasswordResetToken("link-1", account, 30));
        outbox(email.toUpperCase());
        outbox("someone-else@example.test");
        for (String typed : List.of(email, " " + email.toUpperCase() + " ", CPF, "529.982.247-25",
                "(11) 98765-4321", NAME, "someone-else@example.test")) {
            accessLog(typed, NOW);
        }
        auditLog(email, "Key (cpf)=(" + CPF + ") already exists.", NOW);
        String session = bearer(account);
        List<Map<String, Object>> statistics = statistics();

        anonymize(admin, number).andExpect(status().isNoContent());

        Reader erased = readerRepository.findById(reader.getId()).orElseThrow();
        assertThat(erased.getRegistrationNumber()).isEqualTo(number);
        assertThat(erased.getFullName()).isEqualTo("Leitor anonimizado");
        assertThat(erased).extracting(Reader::getCpf, Reader::getEmail, Reader::getPhoneNumber,
                Reader::getBirthDate, Reader::getAvatarUrl, Reader::getPostalCode, Reader::getStreet,
                Reader::getAddressComplement, Reader::getDistrict, Reader::getCity, Reader::getStateCode,
                Reader::getStreetNumber).containsOnlyNulls();
        verify(storage).delete(PHOTO, StorageBucket.AVATARS);

        for (String old : List.of(NAME, CPF, "529.982.247-25", email, PHONE, "98765-4321", PHOTO, "Rua das Flores")) {
            assertThat(columnsWith(old)).as("columns that still have %s", old).isEmpty();
        }
        assertThat(columnsWith("someone-else@example.test"))
                .containsExactlyInAnyOrder("access_log.actor", "outbox_event.recipient_email");

        assertThat(appUserRepository.existsById(account.getId())).isFalse();
        mockMvc.perform(get("/api/readers/" + number).header("Authorization", session))
                .andExpect(status().isUnauthorized());
        for (String login : List.of(email, number)) {
            mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"" + login + "\",\"password\":\"" + PASSWORD + "\"}"))
                    .andExpect(status().isUnauthorized());
        }

        assertThat(statistics()).isEqualTo(statistics);
        assertThat(requestRepository.findById(pending.getId()).orElseThrow().getStatus())
                .isEqualTo(LoanRequestStatus.CANCELLED);
        assertThat(requestRepository.findById(rejected.getId()).orElseThrow().getStatus())
                .isEqualTo(LoanRequestStatus.REJECTED);
        assertThat(statusOf(waiting)).isEqualTo(ReservationStatus.CANCELLED);
        assertThat(statusOf(expired)).isEqualTo(ReservationStatus.EXPIRED);
        assertThat(interestRepository.count()).isZero();
        assertThat(jdbc.queryForList(
                "SELECT actor, target_id, result FROM audit_log WHERE action = 'READER_ANONYMIZED'"))
                .containsExactly(Map.of("actor", "admin@staff.test", "target_id", number, "result", "SUCCESS"));
    }

    @Test
    void repeatingTheErasureChangesNothing() throws Exception {
        loan(LoanStatus.COMPLETED);
        request(LoanRequestStatus.PENDING);
        anonymize(admin, number).andExpect(status().isNoContent());
        List<Map<String, Object>> before = readerRows();

        anonymize(admin, number).andExpect(status().isNoContent());

        assertThat(readerRows()).isEqualTo(before);
        verify(storage).delete(any(), any());
    }

    @Test
    void aReservedCopyGoesToTheNextReaderInTheQueue() throws Exception {
        reservation(reader, ReservationStatus.READY, 1);
        Reader next = readerRepository.save(Reader.builder()
                .registrationNumber(shortId()).fullName("Grace Hopper").email("grace@example.test").build());
        Reservation waiting = reservation(next, ReservationStatus.WAITING, 2);

        anonymize(admin, number).andExpect(status().isNoContent());

        assertThat(statusOf(waiting)).isEqualTo(ReservationStatus.READY);
    }

    /** O endereço da foto fica até o arquivo sair: é o que permite terminar repetindo o pedido. */
    @Test
    void aPhotoThatCouldNotBeRemovedIsReportedAndRetried() throws Exception {
        doThrow(new StorageException("offline")).when(storage).delete(PHOTO, StorageBucket.AVATARS);

        anonymize(admin, number).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("photo")));

        Reader partial = readerRepository.findById(reader.getId()).orElseThrow();
        assertThat(partial.getFullName()).isNotEqualTo(NAME);
        assertThat(partial.getAvatarUrl()).isEqualTo(PHOTO);

        doNothing().when(storage).delete(PHOTO, StorageBucket.AVATARS);
        anonymize(admin, number).andExpect(status().isNoContent());
        assertThat(readerRepository.findById(reader.getId()).orElseThrow().getAvatarUrl()).isNull();
    }

    /** 30 dias antes de 30/06 é 31/05: o dia inteiro fica, no fuso da biblioteca. */
    @ParameterizedTest
    @ValueSource(strings = {"access_log", "audit_log"})
    void logsPastTheLimitDayAreRemoved(String table) {
        OffsetDateTime firstKept = OffsetDateTime.parse("2026-05-31T00:00:00-03:00");
        for (OffsetDateTime at : List.of(NOW, firstKept, firstKept.minusSeconds(1), firstKept.minusYears(1))) {
            accessLog("someone", at);
            auditLog("someone", null, at);
        }

        recordsService.removeExpiredLogs(NOW);

        assertThat(jdbc.queryForList("SELECT occurred_at FROM " + table + " ORDER BY 1", OffsetDateTime.class))
                .extracting(OffsetDateTime::toInstant)
                .containsExactly(firstKept.toInstant(), NOW.toInstant());
    }

    @Test
    void moreThanOneBatchOfLogsIsRemoved() {
        jdbc.update("INSERT INTO access_log (event, channel, result, occurred_at)"
                + " SELECT 'LOGIN', 'WEB', 'SUCCESS', ?::timestamptz FROM generate_series(1, 2500)",
                NOW.minusYears(1));

        assertThat(recordsService.removeExpiredLogs(NOW)).isEqualTo(2500);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM access_log", Long.class)).isZero();
    }

    private ResultActions export(AppUser caller) throws Exception {
        return mockMvc.perform(get("/api/readers/" + number + "/export").header("Authorization", bearer(caller)));
    }

    private ResultActions anonymize(AppUser caller, String confirmation) throws Exception {
        return mockMvc.perform(post("/api/readers/" + number + "/anonymize")
                .header("Authorization", bearer(caller)).header("Accept-Language", "en-US")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"registrationNumber\":\"" + confirmation + "\"}"));
    }

    private void assertNothingWasErased() {
        assertThat(readerRepository.findById(reader.getId()).orElseThrow())
                .extracting(Reader::getFullName, Reader::getCpf, Reader::getAvatarUrl)
                .containsExactly(NAME, CPF, PHOTO);
        assertThat(appUserRepository.existsById(account.getId())).isTrue();
        verify(storage, never()).delete(any(), any());
    }

    /** Todas as colunas de texto do schema, para que uma tabela nova também seja conferida. */
    private List<String> columnsWith(String value) {
        return jdbc.queryForList("""
                SELECT table_name, column_name FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name <> 'flyway_schema_history'
                  AND (data_type IN ('text', 'character varying', 'character') OR udt_name = 'citext')
                """).stream()
                .filter(c -> Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM "
                        + c.get("table_name") + " WHERE strpos(lower(" + c.get("column_name")
                        + "::text), lower(?)) > 0)", Boolean.class, value)))
                .map(c -> c.get("table_name") + "." + c.get("column_name"))
                .toList();
    }

    private List<Map<String, Object>> statistics() {
        return jdbc.queryForList("""
                SELECT b.title, l.status, l.penalty_code, l.borrowed_at, l.returned_at, r.registration_number,
                       COUNT(*) OVER (PARTITION BY l.reader_id) AS loans_of_reader,
                       (SELECT COUNT(*) FROM reader) AS readers
                FROM loan l JOIN book_copy c ON c.id = l.book_copy_id JOIN book b ON b.id = c.book_id
                JOIN reader r ON r.id = l.reader_id ORDER BY l.id
                """);
    }

    private List<Map<String, Object>> readerRows() {
        return jdbc.queryForList("""
                SELECT to_jsonb(r)::text AS reader,
                       (SELECT string_agg(to_jsonb(q)::text, ',' ORDER BY q.id) FROM loan_request q) AS requests,
                       (SELECT string_agg(to_jsonb(l)::text, ',' ORDER BY l.id) FROM loan l) AS loans
                FROM reader r ORDER BY r.id
                """);
    }

    private boolean someoneWaitsForALock() {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM pg_stat_activity"
                        + " WHERE datname = current_database() AND wait_event_type = 'Lock')", Boolean.class));
    }

    private ReservationStatus statusOf(Reservation reservation) {
        return reservationRepository.findById(reservation.getId()).orElseThrow().getStatus();
    }

    private Loan loan(LoanStatus status) {
        OffsetDateTime borrowedAt = OffsetDateTime.now().minusDays(30);
        return loanRepository.save(Loan.builder().reader(reader).bookCopy(newCopyOfTheSameBook()).status(status)
                .borrowedAt(borrowedAt).dueAt(borrowedAt.plusDays(14))
                .returnedAt(status == LoanStatus.COMPLETED ? borrowedAt.plusDays(17) : null)
                .penaltyCode(status == LoanStatus.COMPLETED ? PenaltyCode.WARNING : null)
                .build());
    }

    private LoanRequest request(LoanRequestStatus status) {
        return requestRepository.save(LoanRequest.builder().reader(reader).bookCopy(copy).status(status).build());
    }

    private Reservation reservation(Reader owner, ReservationStatus status, int position) {
        return reservationRepository.save(Reservation.builder()
                .reader(owner).book(copy.getBook()).status(status).queuePosition(position).build());
    }

    private void outbox(String recipient) {
        jdbc.update("INSERT INTO outbox_event (event_type, recipient_email, subject, body, status)"
                + " VALUES ('LOAN_CREATED', ?, 'subject', 'body', 'SENT')", recipient);
    }

    private void accessLog(String actor, OffsetDateTime at) {
        jdbc.update("INSERT INTO access_log (actor, event, channel, result, occurred_at)"
                + " VALUES (?, 'LOGIN_FAILED', 'WEB', 'FAILURE', ?)", actor, at);
    }

    private void auditLog(String target, String error, OffsetDateTime at) {
        jdbc.update("INSERT INTO audit_log (actor, actor_role, target_id, action, result, error_message, occurred_at)"
                + " VALUES ('system', 'ROLE_ADMIN', ?, 'READER_UPDATED', 'FAILURE', ?, ?)", target, error, at);
    }

    private AppUser account(String login, Role role, Reader owner) {
        return appUserRepository.save(AppUser.builder().email(login).role(role).reader(owner)
                .passwordHash(passwordEncoder.encode(PASSWORD)).build());
    }

    private String bearer(AppUser user) {
        return "Bearer " + authService.issueToken(user);
    }

    private BookCopy newCopy() {
        Book book = bookRepository.save(Book.builder()
                .title("Livro Teste").publisher("Editora Teste").ageRating(AgeRating.values()[0]).build());
        return copyRepository.save(BookCopy.builder()
                .copyCode("T-" + shortId()).book(book).shelfLocation("A-01").build());
    }

    /** Um exemplar só tem um empréstimo aberto; o primeiro usa o exemplar do teste. */
    private BookCopy newCopyOfTheSameBook() {
        if (loanRepository.findByBookCopy_CopyCode(copy.getCopyCode()).isEmpty()) {
            return copy;
        }
        return copyRepository.save(BookCopy.builder()
                .copyCode("T-" + shortId()).book(copy.getBook()).shelfLocation("A-01").build());
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 12);
    }
}
