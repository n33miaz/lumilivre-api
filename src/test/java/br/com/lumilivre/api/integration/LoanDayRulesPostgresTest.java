package br.com.lumilivre.api.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cache.CacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import br.com.lumilivre.api.domain.policy.LoanPolicy.LoanPolicyViolationException;
import br.com.lumilivre.api.dto.loan.ActiveLoanItem;
import br.com.lumilivre.api.dto.loan.LoanListItem;
import br.com.lumilivre.api.dto.loan.LoanRequest;
import br.com.lumilivre.api.dto.loan.LoanStatusSummaryResponse;
import br.com.lumilivre.api.enums.AgeRating;
import br.com.lumilivre.api.enums.LoanStatus;
import br.com.lumilivre.api.model.Book;
import br.com.lumilivre.api.model.BookCopy;
import br.com.lumilivre.api.model.Loan;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.repository.BookCopyRepository;
import br.com.lumilivre.api.repository.BookRepository;
import br.com.lumilivre.api.repository.CourseRepository;
import br.com.lumilivre.api.repository.LoanRepository;
import br.com.lumilivre.api.repository.ReaderRepository;
import br.com.lumilivre.api.service.LoanService;
import br.com.lumilivre.api.utils.MutableClock;
import io.micrometer.core.instrument.MeterRegistry;

/** O vencimento conta em dias da biblioteca, seja qual for o fuso do servidor e o da sessao do banco. */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "app.scheduling.enabled=false",
        "lumilivre.storage.provider=local",
        "lumilivre.storage.local.base-dir=./build/storage-integration",
        "spring.flyway.locations=classpath:db/migration",
        "spring.jpa.hibernate.ddl-auto=validate",
        // Tamanho fixo: o teste troca o fuso de todas as sessoes.
        "spring.datasource.hikari.maximum-pool-size=" + LoanDayRulesPostgresTest.SESSIONS,
        "spring.datasource.hikari.minimum-idle=" + LoanDayRulesPostgresTest.SESSIONS
})
class LoanDayRulesPostgresTest {

    static final int SESSIONS = 2;
    private static final Pageable PAGE = PageRequest.of(0, 50);
    private static final TimeZone SERVER_ZONE = TimeZone.getDefault();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("lumilivre_loan_days")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void datasourceProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @TestConfiguration
    static class ClockConfig {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(Instant.parse("2026-03-24T13:00:00Z"));
        }
    }

    @Autowired
    private MutableClock clock;

    @Autowired
    private LoanService loanService;

    @Autowired
    private LoanRepository loanRepository;

    @Autowired
    private BookRepository bookRepository;

    @Autowired
    private BookCopyRepository bookCopyRepository;

    @Autowired
    private CourseRepository courseRepository;

    @Autowired
    private ReaderRepository readerRepository;

    @Autowired
    private CacheManager cacheManager;

    @Autowired
    private MeterRegistry metrics;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void emptyLibrary() {
        jdbc.execute("TRUNCATE outbox_event, reservation, loan, book_copy, book, reader CASCADE");
        cacheManager.getCacheNames().forEach(name -> cacheManager.getCache(name).clear());
    }

    @AfterEach
    void restoreZones() throws SQLException {
        TimeZone.setDefault(SERVER_ZONE);
        inEverySession("RESET TIME ZONE");
    }

    @ParameterizedTest
    @CsvSource({
            // 10:00 e 22:00 em Sao Paulo; a segunda ja e o dia seguinte em UTC
            "2026-03-24T13:00:00Z, UTC",
            "2026-03-24T13:00:00Z, America/Sao_Paulo",
            "2026-03-25T01:00:00Z, UTC",
            "2026-03-25T01:00:00Z, America/Sao_Paulo"
    })
    void aLoanDueTodayIsNotOverdueAnywhere(Instant now, String serverZone) {
        at(now, serverZone);
        Loan loan = newLoan(LoanStatus.ACTIVE, "2026-03-24T09:00:00-03:00");

        assertSeenEverywhereAs(LoanStatus.ACTIVE);
        assertThat(loanService.getStatusSummary().dueToday()).isEqualTo(1);
        assertThat(saveUnchanged(loan).getStatus()).isEqualTo(LoanStatus.ACTIVE);
        assertThat(loanService.renovar(loan.getId()).getDueAt().toInstant())
                .isEqualTo(Instant.parse("2026-04-07T12:00:00Z"));
    }

    @ParameterizedTest
    @CsvSource({
            // 00:01 e 22:00 do dia seguinte em Sao Paulo, com o marcador ainda por rodar
            "2026-03-25T03:01:00Z, UTC",
            "2026-03-25T03:01:00Z, America/Sao_Paulo",
            "2026-03-26T01:00:00Z, UTC",
            "2026-03-26T01:00:00Z, America/Sao_Paulo"
    })
    void theSameLoanIsOverdueEverywhereOnTheNextDay(Instant now, String serverZone) {
        at(now, serverZone);
        Loan loan = newLoan(LoanStatus.ACTIVE, "2026-03-24T09:00:00-03:00");

        assertSeenEverywhereAs(LoanStatus.OVERDUE);
        assertThat(loanService.getStatusSummary().dueToday()).isZero();
        assertThatThrownBy(() -> loanService.renovar(loan.getId()))
                .isInstanceOf(LoanPolicyViolationException.class)
                .hasMessage("loan.policy-violation.overdue-loans-pending");
        assertThat(saveUnchanged(loan).getStatus()).isEqualTo(LoanStatus.OVERDUE);
    }

    @ParameterizedTest
    @CsvSource({
            "2026-03-23T09:00:00-03:00, OVERDUE",
            "2026-03-24T09:00:00-03:00, ACTIVE"
    })
    void aCreatedLoanHasTheSameStatusInTheAnswerAndEverywhere(String dueAt, LoanStatus expected) {
        at(Instant.parse("2026-03-24T13:00:00Z"), "UTC");
        OffsetDateTime due = OffsetDateTime.parse(dueAt);
        Reader reader = readerWithoutCourse();
        BookCopy copy = newCopy();

        Loan created = loanService.cadastrar(LoanRequest.builder()
                .readerRegistrationNumber(reader.getRegistrationNumber()).copyCode(copy.getCopyCode())
                .borrowedAt(due.minusDays(14)).dueAt(due).build());

        assertThat(created.getStatus()).isEqualTo(expected);
        assertSeenEverywhereAs(expected);
        assertThat(loanRepository.findForReport(null, null, expected, null, null, null, null))
                .extracting(Loan::getId).containsExactly(created.getId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-03-24T03:00:00Z", "2026-03-24T13:00:00Z", "2026-03-25T01:00:00Z",
            "2026-03-25T02:59:59Z", "2026-03-25T03:00:00Z"})
    void theNumberOfEachTabIsTheTotalOfItsList(Instant now) {
        at(now, "UTC");
        for (String dueAt : new String[] {
                "2026-03-23T23:59:59-03:00", "2026-03-24T00:00:00-03:00", "2026-03-24T09:00:00-03:00",
                "2026-03-24T22:00:00-03:00", "2026-03-24T23:59:59.5-03:00", "2026-03-25T00:00:00-03:00",
                "2026-03-25T23:59:59.5-03:00", "2026-03-26T00:00:00-03:00"}) {
            newLoan(LoanStatus.ACTIVE, dueAt);
            newLoan(LoanStatus.COMPLETED, dueAt);
        }
        newLoan(LoanStatus.OVERDUE, "2026-03-20T09:00:00-03:00");
        newLoan(readerWithoutCourse(), LoanStatus.ACTIVE, "2026-03-24T09:00:00-03:00");
        String today = now.isBefore(Instant.parse("2026-03-25T03:00:00Z")) ? "2026-03-24" : "2026-03-25";

        LoanStatusSummaryResponse tabs = loanService.getStatusSummary();

        assertThat(tabs.all()).isEqualTo(18).isEqualTo(filter(null, null).getTotalElements())
                .isEqualTo(loanService.buscarEmprestimoParaListaAdminV2(PAGE).getTotalElements())
                .isEqualTo(loanService.buscarPorTexto("Livro", PAGE).getTotalElements());
        assertThat(tabs.active()).isPositive().isEqualTo(filter(LoanStatus.ACTIVE, null).getTotalElements());
        assertThat(tabs.overdue()).isPositive().isEqualTo(filter(LoanStatus.OVERDUE, null).getTotalElements())
                .isEqualTo(loanService.buscarApenasAtrasadosV2().size());
        assertThat(tabs.completed()).isEqualTo(8).isEqualTo(filter(LoanStatus.COMPLETED, null).getTotalElements());
        assertThat(tabs.dueToday()).isPositive().isEqualTo(filter(null, today).getTotalElements());
        assertThat(tabs.active() + tabs.overdue() + tabs.completed()).isEqualTo(tabs.all());
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTC", "Asia/Tokyo", "America/Los_Angeles"})
    void aLoanDueAtNightHasTheSameDayInEveryAnswer(String sessionZone) throws SQLException {
        at(Instant.parse("2026-03-25T01:30:00Z"), "UTC");
        inEverySession("SET TIME ZONE '" + sessionZone + "'");
        LocalDate dueDay = LocalDate.of(2026, 3, 24);
        LocalDate borrowDay = LocalDate.of(2026, 3, 10);
        newLoan(LoanStatus.ACTIVE, "2026-03-25T01:00:00Z");

        assertThat(jdbc.queryForObject("SHOW TIME ZONE", String.class)).isEqualTo(sessionZone);
        assertThat(filter(null, "2026-03-24").getTotalElements()).isEqualTo(1);
        assertThat(filter(null, "2026-03-25").getTotalElements()).isZero();
        assertThat(borrowedSince("2026-03-10")).isEqualTo(1);
        assertThat(borrowedSince("2026-03-11")).isZero();
        assertThat(loanService.getStatusSummary().dueToday()).isEqualTo(1);
        assertThat(loanService.buscarAtivosEAtrasadosV2()).singleElement().satisfies(item -> {
            assertThat(item.dueAt()).isEqualTo(dueDay);
            assertThat(item.borrowedAt()).isEqualTo(borrowDay);
        });

        clock.set(Instant.parse("2026-03-25T03:00:00Z"));
        assertThat(loanService.buscarApenasAtrasadosV2()).singleElement().satisfies(item -> {
            assertThat(item.dueAt()).isEqualTo(dueDay);
            assertThat(item.borrowedAt()).isEqualTo(borrowDay);
        });
    }

    private void assertSeenEverywhereAs(LoanStatus status) {
        boolean overdue = status == LoanStatus.OVERDUE;
        LoanStatus other = overdue ? LoanStatus.ACTIVE : LoanStatus.OVERDUE;

        assertThat(loanService.buscarEmprestimoParaListaAdminV2(PAGE))
                .extracting(LoanListItem::status).containsExactly(status);
        assertThat(loanService.buscarPorTexto("Livro", PAGE))
                .extracting(LoanListItem::status).containsExactly(status);
        assertThat(filter(status, null)).extracting(LoanListItem::status).containsExactly(status);
        assertThat(filter(other, null)).isEmpty();
        assertThat(loanService.buscarAtivosEAtrasadosV2())
                .extracting(ActiveLoanItem::status).containsExactly(status);
        assertThat(loanService.buscarApenasAtrasadosV2())
                .extracting(ActiveLoanItem::status).hasSize(overdue ? 1 : 0).allMatch(status::equals);

        LoanStatusSummaryResponse tabs = loanService.getStatusSummary();
        assertThat(tabs.active()).isEqualTo(overdue ? 0 : 1);
        assertThat(tabs.overdue()).isEqualTo(overdue ? 1 : 0);
        assertThat(loanService.getContagemAtrasadosReal()).isEqualTo(tabs.overdue());
        assertThat(metrics.get("loans.active").gauge().value()).isEqualTo(tabs.active());
        assertThat(metrics.get("loans.overdue").gauge().value()).isEqualTo(tabs.overdue());
    }

    private void inEverySession(String sql) throws SQLException {
        List<Connection> sessions = new ArrayList<>();
        try {
            for (int i = 0; i < SESSIONS; i++) {
                sessions.add(dataSource.getConnection());
                try (Statement statement = sessions.get(i).createStatement()) {
                    statement.execute(sql);
                }
            }
        } finally {
            for (Connection session : sessions) {
                session.close();
            }
        }
    }

    private void at(Instant now, String serverZone) {
        clock.set(now);
        TimeZone.setDefault(TimeZone.getTimeZone(serverZone));
    }

    private Page<LoanListItem> filter(LoanStatus status, String dueDay) {
        return loanService.buscarAvancadoV2(status, null, null, null, null, dueDay, dueDay, PAGE);
    }

    private long borrowedSince(String day) {
        return loanService.buscarAvancadoV2(null, null, null, null, day, null, (String) null, PAGE)
                .getTotalElements();
    }

    private Loan saveUnchanged(Loan loan) {
        return loanService.atualizar(loan.getId(), LoanRequest.builder()
                .borrowedAt(loan.getBorrowedAt()).dueAt(loan.getDueAt()).build());
    }

    private Loan newLoan(LoanStatus status, String dueAt) {
        Reader reader = readerWithoutCourse();
        reader.setCourse(courseRepository.findAll().get(0));
        return newLoan(readerRepository.save(reader), status, dueAt);
    }

    private Loan newLoan(Reader reader, LoanStatus status, String dueAt) {
        BookCopy copy = newCopy();
        OffsetDateTime due = OffsetDateTime.parse(dueAt);
        return loanRepository.save(Loan.builder().reader(reader).bookCopy(copy).status(status)
                .borrowedAt(due.minusDays(14)).dueAt(due)
                .returnedAt(status == LoanStatus.COMPLETED ? due : null).build());
    }

    private BookCopy newCopy() {
        Book book = bookRepository.save(Book.builder().title("Livro Teste").publisher("Editora Teste")
                .ageRating(AgeRating.values()[0]).build());
        return bookCopyRepository.save(BookCopy.builder()
                .copyCode("T-" + shortId()).book(book).shelfLocation("A-01").build());
    }

    private Reader readerWithoutCourse() {
        String id = shortId();
        Reader reader = new Reader();
        reader.setRegistrationNumber(id);
        reader.setFullName("Leitor Teste");
        reader.setEmail(id + "@lumilivre.test");
        return readerRepository.save(reader);
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 12);
    }
}
