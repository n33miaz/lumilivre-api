package br.com.lumilivre.api.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import br.com.lumilivre.api.config.MessageResolver;
import br.com.lumilivre.api.dto.reader.ReaderRequest;
import br.com.lumilivre.api.dto.user.UserRequest;
import br.com.lumilivre.api.enums.AgeRating;
import br.com.lumilivre.api.enums.LoanRequestStatus;
import br.com.lumilivre.api.enums.LoanStatus;
import br.com.lumilivre.api.enums.PenaltyCode;
import br.com.lumilivre.api.enums.ReservationStatus;
import br.com.lumilivre.api.enums.Role;
import br.com.lumilivre.api.exception.custom.BusinessRuleException;
import br.com.lumilivre.api.model.AppUser;
import br.com.lumilivre.api.model.Book;
import br.com.lumilivre.api.model.BookCopy;
import br.com.lumilivre.api.model.BookInterest;
import br.com.lumilivre.api.model.Loan;
import br.com.lumilivre.api.model.LoanRequest;
import br.com.lumilivre.api.model.OutboxEvent.EventType;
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
import br.com.lumilivre.api.security.CustomUserDetails;
import br.com.lumilivre.api.service.AppUserService;
import br.com.lumilivre.api.service.AuthService;
import br.com.lumilivre.api.service.BookInterestService;
import br.com.lumilivre.api.service.DailyJobRunner;
import br.com.lumilivre.api.service.DueDateNotificationJob;
import br.com.lumilivre.api.service.LoanRequestService;
import br.com.lumilivre.api.service.LoanService;
import br.com.lumilivre.api.service.OutboxPublisherService;
import br.com.lumilivre.api.service.ReaderRecordsService;
import br.com.lumilivre.api.service.ReaderService;
import br.com.lumilivre.api.service.ReservationService;
import br.com.lumilivre.api.service.infra.EmailService;
import br.com.lumilivre.api.service.infra.postalcode.PostalAddress;
import br.com.lumilivre.api.service.infra.postalcode.PostalCodeRouter;
import br.com.lumilivre.api.service.infra.storage.LocalFilesystemStorageProvider;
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
    private static final String STORAGE_URL = "https://files.test/storage";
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
    @Autowired private ReaderService readerService;
    @Autowired private LoanService loanService;
    @Autowired private LoanRequestService requestService;
    @Autowired private ReservationService reservationService;
    @Autowired private OutboxPublisherService publisher;
    @Autowired private DailyJobRunner dailyJobs;
    @Autowired private BookInterestService interestService;
    @Autowired private AppUserService userService;
    @MockBean private StorageProvider storage;
    @MockBean private PostalCodeRouter postalCodes;
    @MockBean private EmailService emailService;
    @TempDir private Path folder;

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
        jdbc.execute("TRUNCATE reader, app_user, book, audit_log, access_log, outbox_event, job_run CASCADE");
        jdbc.update("UPDATE library_settings SET library_type = 'STANDARD'");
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

    /** Endereço da época em que o nome original ia para o storage, codificado. */
    @Test
    void aPhotoWithAnOldAddressLeavesTheStorageToo() throws Exception {
        storageIsTheFolder();
        Path file = Files.writeString(Files.createDirectories(folder.resolve("avatars")).resolve("Minha foto 1.png"), "x");
        photoIs(STORAGE_URL + "/avatars/Minha%20foto%201.png");

        anonymize(admin, number).andExpect(status().isNoContent());

        assertThat(file).doesNotExist();
        assertThat(storedPhoto()).isNull();
    }

    @Test
    void anUnknownAddressOfOurStorageStaysAndIsReported() throws Exception {
        storageIsTheFolder();
        String address = STORAGE_URL + "/avatars/photo.png?version=2";
        photoIs(address);

        anonymize(admin, number).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("photo")));

        assertThat(storedPhoto()).isEqualTo(address);
    }

    @Test
    void anAddressOutsideOurStorageIsJustCleared() throws Exception {
        storageIsTheFolder();

        anonymize(admin, number).andExpect(status().isNoContent());

        assertThat(storedPhoto()).isNull();
    }

    enum SharedWith { STAFF_LOGIN, REGISTRATION_NUMBER, CPF, PHONE }

    /** O mesmo valor pode ser de outra pessoa: as linhas dela não mudam de dono. */
    @ParameterizedTest
    @EnumSource(SharedWith.class)
    void aValueThatAlsoBelongsToSomebodyElseStaysInTheLogs(SharedWith shared) throws Exception {
        Reader.ReaderBuilder other = Reader.builder().registrationNumber(shortId()).fullName("Grace Hopper");
        String value = switch (shared) {
            case STAFF_LOGIN -> {
                jdbc.update("UPDATE reader SET email = 'Admin@Staff.test' WHERE id = ?", reader.getId());
                yield "admin@staff.test";
            }
            case REGISTRATION_NUMBER -> {
                other.registrationNumber("ab-778");
                jdbc.update("UPDATE reader SET full_name = ' AB-778 ' WHERE id = ?", reader.getId());
                yield "ab-778";
            }
            case CPF -> {
                other.cpf(CPF);
                jdbc.update("UPDATE reader SET cpf = NULL, phone_number = '529.982.247-25' WHERE id = ?",
                        reader.getId());
                yield CPF;
            }
            case PHONE -> {
                other.phoneNumber("(11) 98765-4321");
                yield PHONE;
            }
        };
        readerRepository.save(other.build());
        accessLog(value, NOW);
        signedIn(value, "ROLE_READER");
        auditLog(value, "refused: " + value, NOW);
        List<String> before = logRows();

        anonymize(admin, number).andExpect(status().isNoContent());

        assertThat(logRows()).containsAll(before);
    }

    /** A conta e o leitor que tinham o valor já não existem, então só a linha diz de quem ele era. */
    @Test
    void onlyRowsThatCanBelongToTheReaderChange() throws Exception {
        signedIn(email, "ROLE_ADMIN");
        signedIn(email, "ROLE_LIBRARIAN");
        signedIn(PHONE, "ROLE_READER");
        jdbc.update("INSERT INTO audit_log (actor, actor_role, target_id, action, result, occurred_at)"
                + " VALUES ('system', 'ROLE_ADMIN', ?, 'COPY_CREATED', 'SUCCESS', ?)", PHONE, NOW);
        List<String> others = logRows();
        signedIn(email, "ROLE_READER");
        accessLog(PHONE, NOW);

        anonymize(admin, number).andExpect(status().isNoContent());

        assertThat(logRows()).containsAll(others);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM access_log WHERE actor = ?", Long.class, number))
                .isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE actor = ?", Long.class, number))
                .isEqualTo(1);
    }

    @Test
    void aPhotoSentDuringTheErasureIsNotKept() {
        String sent = "https://cdn.test/sent.png";
        when(storage.upload(any(), any())).thenAnswer(call -> {
            assertThat(erasure().get(20, TimeUnit.SECONDS)).isEqualTo(204);
            return sent;
        });

        assertThatThrownBy(() -> readerService.uploadFoto(number,
                new MockMultipartFile("file", "photo.png", "image/png", new byte[] {1})))
                .isInstanceOf(BusinessRuleException.class).hasMessage("reader.anonymize.already-erased");

        assertThat(storedPhoto()).isNull();
        verify(storage).delete(sent, StorageBucket.AVATARS);
    }

    enum Creation {
        REQUEST_BY_COPY("book_copy"), REQUEST_BY_BOOK("book_copy"), RESERVATION("book"), INTEREST("book"),
        LOAN("book_copy"), EDIT("library_settings");

        /** Lida depois do leitor e antes da gravação. */
        private final String table;

        Creation(String table) {
            this.table = table;
        }
    }

    /** O pedido lê o leitor e para na tabela travada; a anonimização termina nesse intervalo. */
    @ParameterizedTest
    @EnumSource(Creation.class)
    void whatWasBeingCreatedDuringTheErasureIsRefused(Creation creation) {
        jdbc.update("UPDATE reader SET penalty_code = NULL, penalty_expires_at = NULL");
        UUID book = copy.getBook().getId();
        CompletableFuture<Object> created = transaction.execute(status -> {
            jdbc.execute("LOCK TABLE " + creation.table + " IN ACCESS EXCLUSIVE MODE");
            CompletableFuture<Object> running = CompletableFuture.supplyAsync(() -> switch (creation) {
                case REQUEST_BY_COPY -> requestService.solicitarEmprestimo(number, copy.getCopyCode());
                case REQUEST_BY_BOOK -> requestService.solicitarEmprestimoPorLivro(number, book);
                case RESERVATION -> reservationService.criarReserva(number, book);
                case INTEREST -> asTheReader(() -> interestService.marcar(book));
                case LOAN -> loanService.cadastrar(newLoan());
                case EDIT -> readerService.atualizar(number, edit().build());
            });
            waitForALock(running);
            assertThat(erasure().orTimeout(20, TimeUnit.SECONDS).join()).isEqualTo(204);
            return running;
        });

        if (creation == Creation.LOAN) {
            // Um empréstimo iniciado antes ainda é aceito; só a mensagem fica de fora.
            UUID loan = ((Loan) created.orTimeout(20, TimeUnit.SECONDS).join()).getId();
            assertNothingPersonalIsLeft();
            loanService.concluirEmprestimo(loan);
            assertThat(loanRepository.findById(loan).orElseThrow().getStatus()).isEqualTo(LoanStatus.COMPLETED);
        } else {
            assertThatThrownBy(() -> created.get(20, TimeUnit.SECONDS))
                    .hasRootCauseInstanceOf(BusinessRuleException.class)
                    .hasRootCauseMessage("reader.anonymize.already-erased");
        }
        assertThat(requestRepository.count()).isZero();
        assertThat(reservationRepository.count()).isZero();
        assertThat(interestRepository.count()).isZero();
        assertNothingPersonalIsLeft();
    }

    /** O serviço de CEP pode demorar: a anonimização termina enquanto a edição espera a resposta. */
    @Test
    void anEditThatWaitsForThePostalCodeDoesNotHoldTheReader() {
        when(postalCodes.lookup(any(), any())).thenAnswer(call -> {
            assertThat(erasure().get(20, TimeUnit.SECONDS)).isEqualTo(204);
            return Optional.of(new PostalAddress("01310100", "BR", "Rua Nova", null, "Centro", "Cidade Nova", "SP",
                    null));
        });

        assertThatThrownBy(() -> readerService.atualizar(number, edit().postalCode("01310100").build()))
                .isInstanceOf(BusinessRuleException.class).hasMessage("reader.anonymize.already-erased");

        verify(postalCodes).lookup(any(), any());
        assertNothingPersonalIsLeft();
    }

    /** A equipe pode preencher de novo um cadastro já apagado. */
    @Test
    void anEditStartedAfterTheErasureIsSaved() throws Exception {
        anonymize(admin, number).andExpect(status().isNoContent());

        readerService.atualizar(number, edit().build());

        assertThat(readerRepository.findById(reader.getId()).orElseThrow())
                .extracting(Reader::getFullName, Reader::getPhoneNumber, Reader::getEmail)
                .containsExactly("Ada Byron King", "11900001111", "ada.new@example.test");
    }

    /** Duas edições ao mesmo tempo: a segunda parte do que a primeira gravou, sem repetir a conta. */
    @Test
    void anEditAppliesToTheReaderAsLocked() {
        when(postalCodes.lookup(any(), any())).thenAnswer(call -> {
            jdbc.update("UPDATE reader SET phone_number = '11955554444' WHERE id = ?", reader.getId());
            return Optional.empty();
        });

        readerService.atualizar(number, edit().phoneNumber(PHONE).postalCode("01310100").build());

        assertThat(readerRepository.findById(reader.getId()).orElseThrow().getPhoneNumber()).isEqualTo(PHONE);
    }

    /**
     * A anonimização já segura o leitor e para antes de cancelar o pedido, que a equipe
     * tenta responder: a resposta espera o leitor sem segurar o pedido.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRequestAnsweredDuringTheErasureIsCancelled(boolean accept) {
        jdbc.update("UPDATE reader SET penalty_code = NULL, penalty_expires_at = NULL");
        UUID pending = request(LoanRequestStatus.PENDING).getId();

        List<CompletableFuture<Integer>> both = transaction.execute(status -> {
            jdbc.execute("LOCK TABLE loan IN ACCESS EXCLUSIVE MODE");
            CompletableFuture<Integer> erasure = erasure();
            waitForALock(erasure);
            CompletableFuture<Integer> answer = answer(pending, accept);
            waitForLocks(2, answer);
            return List.of(erasure, answer);
        });

        assertThat(both.get(0).orTimeout(20, TimeUnit.SECONDS).join()).isEqualTo(204);
        assertThat(both.get(1).orTimeout(20, TimeUnit.SECONDS).join()).isEqualTo(422);
        assertThat(statusOf(pending)).isEqualTo(LoanRequestStatus.CANCELLED);
        assertThat(loanRepository.count()).isZero();
        assertThat(outboxBodies()).isEmpty();
        assertNothingPersonalIsLeft();
    }

    /** A resposta já segura o leitor e para antes de gravar a mensagem: a anonimização espera por ela. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anErasureDuringAnAnswerWaitsForIt(boolean accept) {
        jdbc.update("UPDATE reader SET penalty_code = NULL, penalty_expires_at = NULL");
        UUID pending = request(LoanRequestStatus.PENDING).getId();

        List<CompletableFuture<Integer>> both = transaction.execute(status -> {
            jdbc.execute("LOCK TABLE outbox_event IN ACCESS EXCLUSIVE MODE");
            CompletableFuture<Integer> answer = answer(pending, accept);
            waitForALock(answer);
            CompletableFuture<Integer> erasure = erasure();
            waitForLocks(2, erasure);
            return List.of(answer, erasure);
        });

        assertThat(both.get(0).orTimeout(20, TimeUnit.SECONDS).join()).isEqualTo(200);
        // O empréstimo aceito está aberto, e um leitor com empréstimo aberto não é apagado.
        assertThat(both.get(1).orTimeout(20, TimeUnit.SECONDS).join()).isEqualTo(accept ? 400 : 204);
        assertThat(statusOf(pending)).isEqualTo(accept ? LoanRequestStatus.ACCEPTED : LoanRequestStatus.REJECTED);
        if (accept) {
            assertNothingWasErased();
        } else {
            assertThat(outboxBodies()).isEmpty();
            assertNothingPersonalIsLeft();
        }
    }

    /** Dois balcões respondem o mesmo pedido: o segundo espera e encontra o pedido já respondido. */
    @Test
    void aRequestIsAnsweredOnlyOnce() {
        UUID pending = request(LoanRequestStatus.PENDING).getId();

        List<CompletableFuture<Integer>> both = transaction.execute(status -> {
            jdbc.execute("LOCK TABLE outbox_event IN ACCESS EXCLUSIVE MODE");
            CompletableFuture<Integer> first = answer(pending, false);
            waitForALock(first);
            CompletableFuture<Integer> second = answer(pending, false);
            waitForLocks(2, second);
            return List.of(first, second);
        });

        assertThat(both.get(0).orTimeout(20, TimeUnit.SECONDS).join()).isEqualTo(200);
        assertThat(both.get(1).orTimeout(20, TimeUnit.SECONDS).join()).isEqualTo(422);
        assertThat(outboxBodies()).hasSize(1);
    }

    /** O balcão segura o livro e pede o leitor da resposta, que espera o livro: o banco desfaz a resposta. */
    @Test
    void anAnswerEndedByADeadlockIsAConcurrentChange() throws Exception {
        jdbc.update("UPDATE reader SET penalty_code = NULL, penalty_expires_at = NULL");
        UUID pending = request(LoanRequestStatus.PENDING).getId();

        CompletableFuture<MockHttpServletResponse> answer = transaction.execute(status -> {
            // Quem espera há mais tempo confere primeiro, então a resposta é a desfeita.
            jdbc.execute("SET LOCAL deadlock_timeout = '15s'");
            reservationRepository.lockBook(copy.getBook().getId());
            CompletableFuture<MockHttpServletResponse> running =
                    CompletableFuture.supplyAsync(() -> answerResponse(pending, true));
            waitForALock(running);
            jdbc.queryForList("SELECT id FROM reader WHERE id = ? FOR UPDATE", reader.getId());
            return running;
        });

        assertConcurrentChange(answer.get(20, TimeUnit.SECONDS), pending);
        assertThat(answer(pending, true).get(20, TimeUnit.SECONDS)).isEqualTo(200);
    }

    /** O tempo de espera pela trava acaba na resposta a um pedido e na criação de outro, que a pedem de formas diferentes. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aWaitForTheReaderThatTakesTooLongIsAConcurrentChange(boolean creating) throws Exception {
        jdbc.update("UPDATE reader SET penalty_code = NULL, penalty_expires_at = NULL");
        UUID pending = request(LoanRequestStatus.PENDING).getId();
        BookCopy another = newCopy();

        MockHttpServletResponse response = transaction.execute(holder -> {
            jdbc.queryForList("SELECT id FROM reader WHERE id = ? FOR UPDATE", reader.getId());
            return CompletableFuture.supplyAsync(() -> transaction.execute(status -> {
                jdbc.execute("SET LOCAL lock_timeout = '200ms'");
                status.setRollbackOnly();
                return creating
                        ? responseTo(post("/api/loan-requests").param("readerRegistrationNumber", number)
                                .param("copyCode", another.getCopyCode()))
                        : answerResponse(pending, false);
            })).orTimeout(20, TimeUnit.SECONDS).join();
        });

        assertConcurrentChange(response, pending);
        assertThat(requestRepository.count()).isEqualTo(1);
    }

    private void assertConcurrentChange(MockHttpServletResponse response, UUID pending) throws Exception {
        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(response.getContentAsString()).contains("CONCURRENT_CHANGE").doesNotContain("deadlock", "timeout");
        assertThat(statusOf(pending)).isEqualTo(LoanRequestStatus.PENDING);
        assertThat(loanRepository.count()).isZero();
        assertThat(outboxBodies()).isEmpty();
    }

    /** Um empréstimo que ainda vai começar não pode terminar antes do próprio início. */
    @Test
    void aValueOutsideItsLimitsAnswers400WithoutDatabaseDetail() throws Exception {
        UUID future = loan(LoanStatus.ACTIVE).getId();
        jdbc.update("UPDATE loan SET borrowed_at = now() + interval '1 day', due_at = now() + interval '2 days'");

        mockMvc.perform(put("/api/loans/" + future + "/close")
                        .header("Authorization", bearer(librarian)).header("Accept-Language", "en-US"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_VALUE"))
                .andExpect(content().string(not(containsString("ck_"))))
                .andExpect(content().string(not(containsString("constraint"))));

        assertThat(loanRepository.findById(future).orElseThrow().getStatus()).isEqualTo(LoanStatus.ACTIVE);
    }

    /** O lembrete já leu os empréstimos quando o livro volta e o leitor é apagado; o outro leitor recebe o dele. */
    @Test
    void aReminderPreparedBeforeTheErasureIsNotStored() {
        UUID open = loan(LoanStatus.ACTIVE).getId();
        UUID other = readerWith("grace@example.test").getId();
        loanTo(other);
        MessageResolver slow = mock(MessageResolver.class);
        AtomicBoolean erased = new AtomicBoolean();
        when(slow.resolve(any(), any(Locale.class), any(Object[].class))).thenAnswer(call -> {
            if (erased.compareAndSet(false, true)) {
                CompletableFuture.runAsync(() -> jdbc.update(
                        "UPDATE loan SET status = 'COMPLETED', returned_at = now() WHERE id = ?", open)).join();
                assertThat(erasure().get(20, TimeUnit.SECONDS)).isEqualTo(204);
            }
            return "text";
        });

        transaction.executeWithoutResult(status ->
                new DueDateNotificationJob(loanRepository, publisher, slow).enviarLembretes(OffsetDateTime.now()));

        assertThat(jdbc.queryForList("SELECT recipient_email FROM outbox_event", String.class))
                .containsExactly("grace@example.test");
        assertNothingPersonalIsLeft();
    }

    /** O balcão devolve o livro que o leitor espera enquanto o leitor é apagado. */
    @Test
    void theNextReaderErasedDuringAReturnKeepsNoMessage() {
        Reservation waiting = reservation(reader, ReservationStatus.WAITING, 1);
        UUID returned = loanToAnotherReader();

        CompletableFuture<Integer> erasure = transaction.execute(status -> {
            reservationRepository.lockBook(copy.getBook().getId());
            CompletableFuture<Integer> running = erasure();
            waitForALock(running);
            loanService.concluirEmprestimo(returned);
            return running;
        });

        assertThat(erasure.orTimeout(20, TimeUnit.SECONDS).join()).isEqualTo(204);
        assertThat(statusOf(waiting)).isEqualTo(ReservationStatus.CANCELLED);
        assertNothingPersonalIsLeft();
    }

    /** Cada um está na fila do livro que o outro segura: os livros, em ordem fixa, decidem quem vai primeiro. */
    @Test
    void twoReadersThatWaitForEachOtherAreBothErased() {
        Reader other = readerWith("grace@example.test");
        BookCopy second = newCopy();
        reservation(reader, ReservationStatus.READY, 1);
        reservation(other, ReservationStatus.WAITING, 2);
        reservationRepository.save(Reservation.builder().reader(other).book(second.getBook())
                .status(ReservationStatus.READY).queuePosition(1).build());
        reservationRepository.save(Reservation.builder().reader(reader).book(second.getBook())
                .status(ReservationStatus.WAITING).queuePosition(2).build());

        List<CompletableFuture<Integer>> both = transaction.execute(status -> {
            jdbc.queryForList("SELECT id FROM book FOR UPDATE");
            List<CompletableFuture<Integer>> running = List.of(erasure(), erasure(other.getRegistrationNumber()));
            waitForLocks(2, running.get(0));
            return running;
        });

        assertThat(both).allSatisfy(erasure ->
                assertThat(erasure.orTimeout(20, TimeUnit.SECONDS).join()).isEqualTo(204));
        assertThat(columnsWith("grace@example.test")).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation WHERE status <> 'CANCELLED'", Long.class))
                .isZero();
        assertNothingPersonalIsLeft();
    }

    /** A anonimização espera o próximo da fila, e quem o segura passa a esperar por ela. */
    @Test
    void anErasureThatLosesToAnotherChangeAnswersAConflict() throws Exception {
        Reader next = readerWith("grace@example.test");
        reservation(reader, ReservationStatus.READY, 1);
        reservation(next, ReservationStatus.WAITING, 2);

        CompletableFuture<MockHttpServletResponse> erasure = transaction.execute(status -> {
            // Quem espera há mais tempo confere primeiro, então a anonimização é a desfeita.
            jdbc.execute("SET LOCAL deadlock_timeout = '15s'");
            jdbc.queryForList("SELECT id FROM reader WHERE id = ? FOR UPDATE", next.getId());
            CompletableFuture<MockHttpServletResponse> running = erasureResponse(number);
            waitForALock(running);
            jdbc.queryForList("SELECT id FROM reader WHERE id = ? FOR UPDATE", reader.getId());
            return running;
        });

        MockHttpServletResponse response = erasure.get(20, TimeUnit.SECONDS);
        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(response.getContentAsString()).contains("CONCURRENT_CHANGE");
        assertNothingWasErased();
        anonymize(admin, number).andExpect(status().isNoContent());
    }

    /** A equipe troca o endereço da conta, e o link pedido para ele entra na fila, com a anonimização já iniciada. */
    @Test
    void anAccountAddressChangedDuringTheErasureIsErasedToo() {
        String changed = "changed@example.test";

        CompletableFuture<Integer> erasure = transaction.execute(status -> {
            userService.updateUser(account.getId(), UserRequest.builder().email(changed).build());
            authService.solicitarResetSenha(changed);
            CompletableFuture<Integer> running = erasure();
            waitForALock(running);
            return running;
        });

        assertThat(erasure.orTimeout(20, TimeUnit.SECONDS).join()).isEqualTo(204);
        assertThat(columnsWith(changed)).isEmpty();
        assertNothingPersonalIsLeft();
    }

    /** O leitor informou o endereço de alguém da equipe: o link de senha é da conta da equipe. */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void theMessagesOfAStaffAccountWithTheSameAddressStay(CapturedOutput output) throws Exception {
        String shared = admin.getEmail();
        jdbc.update("DELETE FROM app_user WHERE reader_id = ?", reader.getId());
        jdbc.update("UPDATE reader SET email = ? WHERE id = ?", shared, reader.getId());
        outbox(EventType.PASSWORD_RESET, shared.toUpperCase(), "https://app.test/reset");
        outbox(EventType.LOAN_CREATED, shared, "Olá " + NAME + ", seu empréstimo");
        outbox(EventType.REQUEST_ACCEPTED, shared, "Sua reserva");

        anonymize(admin, number).andExpect(status().isNoContent());

        assertThat(outboxBodies()).containsExactly("https://app.test/reset");
        assertThat(output).contains("1 message(s) left in the outbox");
    }

    /** Dois leitores com o mesmo endereço: só o nome no texto diz de quem é a mensagem. */
    @Test
    void theMessagesOfAReaderWithTheSameAddressStay() throws Exception {
        String shared = "family@example.test";
        jdbc.update("UPDATE reader SET email = ? WHERE id = ?", shared, reader.getId());
        account(shared, Role.READER, readerRepository.save(Reader.builder()
                .registrationNumber(shortId()).fullName(NAME + " Filho").build()));
        List<String> others = List.of("Olá " + NAME + " Filho, seu empréstimo", "Sua reserva do livro ''" + NAME + "''",
                "Olá Maria" + NAME + ", seu empréstimo");
        outbox(EventType.LOAN_CREATED, shared, others.get(0));
        outbox(EventType.REQUEST_ACCEPTED, shared, others.get(1));
        outbox(EventType.LOAN_RETURNED, shared, others.get(2));
        outbox(EventType.PASSWORD_RESET, shared, "https://app.test/reset");
        outbox(EventType.LOAN_CREATED, shared, "Olá " + NAME + ", seu empréstimo");
        outbox(EventType.LOAN_RETURNED, shared, "Olá " + NAME.toUpperCase() + ", seu empréstimo");
        outbox(EventType.PASSWORD_RESET, email, "https://app.test/own-reset");

        anonymize(admin, number).andExpect(status().isNoContent());

        assertThat(outboxBodies()).containsExactlyInAnyOrder(
                others.get(0), others.get(1), others.get(2), "https://app.test/reset");
    }

    /** O valor só conta inteiro: dentro de um endereço ou número maior, a linha é de outra pessoa. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "mail | refused \"%s\"           | true",
            "mail | Key (email)=(%s) exists  | true",
            "mail | %s                       | true",
            "mail | not sent to '%s'         | true",
            "mail | already used by %s.      | true",
            "mail | refused \"mari%s\"       | false",
            "mail | refused maria.%s         | false",
            "mail | refused maria+%s         | false",
            "mail | refused maria-%s         | false",
            "mail | refused %s.br            | false",
            "mail | refused %s-school.test   | false",
            "cpf  | Key (cpf)=(%s) exists    | true",
            "cpf  | already used by %s.      | true",
            "cpf  | Key (code)=(9%s) exists  | false",
            "cpf  | Key (code)=(%s0) exists  | false",
    })
    void anErrorTextIsForgottenOnlyWithTheWholeValue(String kind, String text, boolean forgotten) throws Exception {
        String address = "a+d.a_1@example.test";
        jdbc.update("UPDATE reader SET email = ? WHERE id = ?", address, reader.getId());
        String error = text.formatted(kind.equals("mail") ? address.toUpperCase() : CPF);
        auditLog("someone", error, NOW);
        auditLog("someone", "refused aXd.a_1@example.test", NOW);

        anonymize(admin, number).andExpect(status().isNoContent());

        assertThat(jdbc.queryForList("SELECT error_message FROM audit_log WHERE target_id = 'someone'", String.class))
                .containsExactlyInAnyOrder(forgotten ? null : error, "refused aXd.a_1@example.test");
    }

    enum Desk { LOAN, LOAN_AFTER_A_PENALTY, RETURN, DAILY_JOB }

    /** O balcão já segura o livro, ou o leitor, quando a anonimização começa: os dois terminam. */
    @ParameterizedTest
    @EnumSource(Desk.class)
    void theErasureAndTheDeskNeverBlockEachOther(Desk desk) throws Exception {
        jdbc.update("UPDATE reader SET penalty_code = NULL, penalty_expires_at = NULL");
        Reader next = readerRepository.save(Reader.builder()
                .registrationNumber(shortId()).fullName("Grace Hopper").build());
        Reservation own = reservation(reader,
                desk == Desk.RETURN ? ReservationStatus.WAITING : ReservationStatus.READY, 1);
        jdbc.update("UPDATE reservation SET expires_at = now() + CAST(? AS interval)",
                desk == Desk.DAILY_JOB ? "-1 hour" : "1 day");
        Reservation waiting = reservation(next, ReservationStatus.WAITING, 2);
        UUID returned = desk == Desk.RETURN ? loanToAnotherReader() : null;

        CompletableFuture<Integer> erasure = transaction.execute(status -> {
            if (desk == Desk.LOAN_AFTER_A_PENALTY) {
                jdbc.update("UPDATE reader SET penalty_expires_at = NULL WHERE id = ?", reader.getId());
            } else {
                reservationRepository.lockBook(copy.getBook().getId());
            }
            CompletableFuture<Integer> running = erasure();
            waitForALock(running);
            switch (desk) {
                case LOAN, LOAN_AFTER_A_PENALTY -> loanService.cadastrar(newLoan());
                case RETURN -> loanService.concluirEmprestimo(returned);
                case DAILY_JOB -> reservationService.expirarReservasVencidas();
            }
            return running;
        });

        boolean lent = desk == Desk.LOAN || desk == Desk.LOAN_AFTER_A_PENALTY;
        assertThat(erasure.get(20, TimeUnit.SECONDS)).isEqualTo(lent ? 400 : 204);
        assertThat(statusOf(own)).isEqualTo(switch (desk) {
            case LOAN, LOAN_AFTER_A_PENALTY -> ReservationStatus.FULFILLED;
            case RETURN -> ReservationStatus.CANCELLED;
            case DAILY_JOB -> ReservationStatus.EXPIRED;
        });
        assertThat(statusOf(waiting)).isEqualTo(lent ? ReservationStatus.WAITING : ReservationStatus.READY);
    }

    private UUID loanToAnotherReader() {
        Reader other = readerRepository.save(Reader.builder()
                .registrationNumber(shortId()).fullName("Mary Somerville").build());
        return loanTo(other.getId());
    }

    private UUID loanTo(UUID readerId) {
        BookCopy lent = newCopyOfTheSameBook();
        jdbc.update("UPDATE book_copy SET status = 'BORROWED' WHERE id = ?", lent.getId());
        return loanRepository.save(Loan.builder().reader(readerRepository.findById(readerId).orElseThrow())
                .bookCopy(lent).status(LoanStatus.ACTIVE).borrowedAt(OffsetDateTime.now().minusDays(1))
                .dueAt(OffsetDateTime.now().plusDays(1)).build()).getId();
    }

    private Reader readerWith(String address) {
        return readerRepository.save(Reader.builder()
                .registrationNumber(shortId()).fullName("Grace Hopper").email(address).build());
    }

    private br.com.lumilivre.api.dto.loan.LoanRequest newLoan() {
        return br.com.lumilivre.api.dto.loan.LoanRequest.builder().readerRegistrationNumber(number)
                .copyCode(copy.getCopyCode()).borrowedAt(OffsetDateTime.now())
                .dueAt(OffsetDateTime.now().plusDays(14)).build();
    }

    /** Todos os valores pessoais mudam, para que qualquer um que escape apareça. */
    private ReaderRequest.ReaderRequestBuilder edit() {
        return ReaderRequest.builder().fullName("Ada Byron King").cpf("11144477735").phoneNumber("11900001111")
                .email("ada.new@example.test").birthDate(LocalDate.of(2008, 12, 11)).street("Rua Nova")
                .streetNumber(7).addressComplement("Casa 2").district("Bairro Novo").city("Cidade Nova")
                .stateCode("RJ");
    }

    private <T> T asTheReader(Supplier<T> action) {
        CustomUserDetails details = new CustomUserDetails(account);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(details, null, details.getAuthorities()));
        try {
            return action.get();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private void assertNothingPersonalIsLeft() {
        assertThat(readerRepository.findById(reader.getId()).orElseThrow())
                .extracting(Reader::getFullName, Reader::getCpf, Reader::getEmail, Reader::getPhoneNumber,
                        Reader::getBirthDate, Reader::getPostalCode, Reader::getStreet, Reader::getStreetNumber,
                        Reader::getAddressComplement, Reader::getDistrict, Reader::getCity, Reader::getStateCode)
                .containsExactly("Leitor anonimizado", null, null, null, null, null, null, null, null, null, null,
                        null);
        for (String old : List.of(NAME, email, CPF, PHONE)) {
            assertThat(columnsWith(old)).as("columns that still have %s", old).isEmpty();
        }
    }

    /** Três e-mails na fila, o segundo para o leitor, que é apagado enquanto o primeiro sai. */
    @Test
    void anErasureDuringTheSendingDoesNotRepeatAnyEmail() {
        List<String> sent = new CopyOnWriteArrayList<>();
        for (String recipient : List.of("first@example.test", email, "third@example.test")) {
            publisher.publish(EventType.LOAN_CREATED, recipient, "subject", "body");
        }
        doAnswer(call -> {
            sent.add(call.getArgument(0));
            if (sent.size() == 1) {
                assertThat(erasure().get(20, TimeUnit.SECONDS)).isEqualTo(204);
            }
            return null;
        }).when(emailService).enviarEmail(any(), any(), any(), any());

        publisher.processPendingEvents();
        publisher.processPendingEvents();

        assertThat(sent).containsExactly("first@example.test", "third@example.test");
        assertThat(jdbc.queryForList("SELECT recipient_email || ' ' || status FROM outbox_event ORDER BY id",
                String.class)).containsExactly("first@example.test SENT", "third@example.test SENT");
    }

    /** Uma vez por dia, na hora em que o servidor estiver acordado. */
    @Test
    void theDailyRunRemovesExpiredLogs() {
        accessLog("someone", OffsetDateTime.now().minusDays(40));
        accessLog("someone", OffsetDateTime.now());

        dailyJobs.runDueJobs();

        assertThat(jdbc.queryForObject("SELECT count(*) FROM access_log", Long.class)).isEqualTo(1);
        accessLog("someone", OffsetDateTime.now().minusDays(40));
        dailyJobs.runDueJobs();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM access_log", Long.class)).isEqualTo(2);
    }

    /** O job roda na transação do dia, mas cada lote confirma sozinho e não segura a tabela. */
    @Test
    void eachBatchOfLogsIsCommittedOnItsOwn() {
        accessLog("someone", NOW.minusYears(1));

        transaction.executeWithoutResult(status -> {
            recordsService.removeExpiredLogs(NOW);
            status.setRollbackOnly();
        });

        assertThat(jdbc.queryForObject("SELECT count(*) FROM access_log", Long.class)).isZero();
    }

    private void storageIsTheFolder() {
        LocalFilesystemStorageProvider real = new LocalFilesystemStorageProvider();
        ReflectionTestUtils.setField(real, "baseDir", folder.toString());
        ReflectionTestUtils.setField(real, "publicUrl", STORAGE_URL);
        doAnswer(call -> {
            real.delete(call.getArgument(0), call.getArgument(1));
            return null;
        }).when(storage).delete(any(), any());
    }

    private void photoIs(String address) {
        jdbc.update("UPDATE reader SET avatar_url = ? WHERE id = ?", address, reader.getId());
    }

    private String storedPhoto() {
        return readerRepository.findById(reader.getId()).orElseThrow().getAvatarUrl();
    }

    private CompletableFuture<Integer> erasure() {
        return erasure(number);
    }

    private CompletableFuture<Integer> erasure(String registrationNumber) {
        return erasureResponse(registrationNumber).thenApply(MockHttpServletResponse::getStatus);
    }

    private CompletableFuture<MockHttpServletResponse> erasureResponse(String registrationNumber) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return anonymize(admin, registrationNumber, registrationNumber).andReturn().getResponse();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private CompletableFuture<Integer> answer(UUID request, boolean accept) {
        return CompletableFuture.supplyAsync(() -> answerResponse(request, accept).getStatus());
    }

    private MockHttpServletResponse answerResponse(UUID request, boolean accept) {
        return responseTo(post("/api/loan-requests/" + request + "/process").param("accept", String.valueOf(accept)));
    }

    private MockHttpServletResponse responseTo(MockHttpServletRequestBuilder request) {
        try {
            return mockMvc.perform(request.header("Authorization", bearer(librarian))).andReturn().getResponse();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void waitForALock(CompletableFuture<?> running) {
        waitForLocks(1, running);
    }

    private void waitForLocks(int expected, CompletableFuture<?> running) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (sessionsWaitingForALock() < expected) {
            assertThat(running).as("ended before it reached the locked table").isNotDone();
            assertThat(System.nanoTime()).as("never waited").isLessThan(deadline);
            Thread.onSpinWait();
        }
    }

    private void signedIn(String actor, String role) {
        jdbc.update("INSERT INTO access_log (actor, actor_role, event, channel, result, occurred_at)"
                + " VALUES (?, ?, 'LOGIN', 'WEB', 'SUCCESS', ?)", actor, role, NOW);
        jdbc.update("INSERT INTO audit_log (actor, actor_role, action, result, occurred_at)"
                + " VALUES (?, ?, 'REQUEST_CREATED', 'SUCCESS', ?)", actor, role, NOW);
    }

    private List<String> logRows() {
        return jdbc.queryForList("SELECT to_jsonb(a)::text FROM access_log a"
                + " UNION ALL SELECT to_jsonb(a)::text FROM audit_log a", String.class);
    }

    private ResultActions export(AppUser caller) throws Exception {
        return mockMvc.perform(get("/api/readers/" + number + "/export").header("Authorization", bearer(caller)));
    }

    private ResultActions anonymize(AppUser caller, String confirmation) throws Exception {
        return anonymize(caller, number, confirmation);
    }

    private ResultActions anonymize(AppUser caller, String registrationNumber, String confirmation) throws Exception {
        return mockMvc.perform(post("/api/readers/" + registrationNumber + "/anonymize")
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
        return sessionsWaitingForALock() > 0;
    }

    private int sessionsWaitingForALock() {
        return jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity"
                + " WHERE datname = current_database() AND wait_event_type = 'Lock'", Integer.class);
    }

    private ReservationStatus statusOf(Reservation reservation) {
        return reservationRepository.findById(reservation.getId()).orElseThrow().getStatus();
    }

    private LoanRequestStatus statusOf(UUID request) {
        return requestRepository.findById(request).orElseThrow().getStatus();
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

    private void outbox(EventType type, String recipient, String body) {
        jdbc.update("INSERT INTO outbox_event (event_type, recipient_email, subject, body, status)"
                + " VALUES (?, ?, 'subject', ?, 'SENT')", type.name(), recipient, body);
    }

    private List<String> outboxBodies() {
        return jdbc.queryForList("SELECT body FROM outbox_event", String.class);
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
