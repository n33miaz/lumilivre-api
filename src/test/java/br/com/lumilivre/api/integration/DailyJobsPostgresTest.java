package br.com.lumilivre.api.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionOperations;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import br.com.lumilivre.api.config.MessageResolver;
import br.com.lumilivre.api.enums.AgeRating;
import br.com.lumilivre.api.enums.LoanStatus;
import br.com.lumilivre.api.enums.ReservationStatus;
import br.com.lumilivre.api.model.Book;
import br.com.lumilivre.api.model.BookCopy;
import br.com.lumilivre.api.model.Loan;
import br.com.lumilivre.api.model.OutboxEvent.EventType;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.model.Reservation;
import br.com.lumilivre.api.repository.BookCopyRepository;
import br.com.lumilivre.api.repository.BookRepository;
import br.com.lumilivre.api.repository.JobRunRepository;
import br.com.lumilivre.api.repository.LoanRepository;
import br.com.lumilivre.api.repository.ReaderRepository;
import br.com.lumilivre.api.repository.ReservationRepository;
import br.com.lumilivre.api.service.DailyJobRunner;
import br.com.lumilivre.api.service.DueDateNotificationJob;
import br.com.lumilivre.api.service.OutboxPublisherService;
import br.com.lumilivre.api.service.OverdueMarkerJob;
import br.com.lumilivre.api.service.ReaderRecordsService;
import br.com.lumilivre.api.service.ReservationService;
import br.com.lumilivre.api.service.infra.EmailService;
import br.com.lumilivre.api.utils.MutableClock;
import io.micrometer.core.instrument.MeterRegistry;

/** Jobs diarios e fila de e-mail contra o banco: registro do dia, travas e novas tentativas. */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "app.scheduling.enabled=false",
        "lumilivre.storage.provider=local",
        "lumilivre.storage.local.base-dir=./build/storage-integration",
        "spring.flyway.locations=classpath:db/migration",
        "spring.jpa.hibernate.ddl-auto=validate"
})
class DailyJobsPostgresTest {

    private static final Instant START = Instant.parse("2026-05-10T21:00:00Z");

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("lumilivre_daily_jobs")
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
            return new MutableClock(START);
        }
    }

    @MockitoBean
    private EmailService emailService;

    @Autowired
    private MutableClock clock;

    @Autowired
    private DailyJobRunner runner;

    @Autowired
    private OutboxPublisherService publisher;

    @Autowired
    private OverdueMarkerJob overdueMarker;

    @Autowired
    private ReaderRecordsService readerRecords;

    @Autowired
    private JobRunRepository jobRuns;

    @Autowired
    private MeterRegistry metrics;

    @Autowired
    private LoanRepository loanRepository;

    @Autowired
    private ReservationService reservationService;

    @Autowired
    private ReservationRepository reservationRepository;

    @Autowired
    private BookRepository bookRepository;

    @Autowired
    private BookCopyRepository bookCopyRepository;

    @Autowired
    private ReaderRepository readerRepository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TransactionOperations transaction;

    private final ConcurrentLinkedQueue<String> delivered = new ConcurrentLinkedQueue<>();

    @BeforeEach
    void cleanStart() {
        jdbc.execute("TRUNCATE job_run, outbox_event, reservation, loan, book_copy, book, reader CASCADE");
        clock.set(START);
        smtpUp();
    }

    @Test
    void aStartAtNightRunsTheDayOnceAndMidnightInSaoPauloOpensTheNext() {
        Reader late = newReader("late@lumilivre.test");
        Loan loan = newLoan(late, "2026-05-01T12:00:00Z");
        newLoan(late, "2026-05-02T12:00:00Z");
        newLoan(newReader(null), "2026-05-01T12:00:00Z");
        Reservation expired = expiredReservation(newReader(null));

        runner.runDueJobs();

        assertThat(loanRepository.findById(loan.getId()).orElseThrow().getStatus()).isEqualTo(LoanStatus.OVERDUE);
        assertThat(reservationRepository.findById(expired.getId()).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.EXPIRED);
        assertThat(recipients()).containsExactly("late@lumilivre.test");
        assertThat(jobDays()).hasSize(4).containsOnly(LocalDate.of(2026, 5, 10));

        clock.set(Instant.parse("2026-05-11T02:59:00Z"));
        runner.runDueJobs();
        assertThat(recipients()).hasSize(1);

        clock.set(Instant.parse("2026-05-11T03:00:00Z"));
        runner.runDueJobs();
        assertThat(recipients()).hasSize(2);
        assertThat(jobDays()).hasSize(4).containsOnly(LocalDate.of(2026, 5, 11));
    }

    @RepeatedTest(5)
    void twoInstancesStartingTogetherRunTheDayOnce() throws Exception {
        newLoan(newReader("late@lumilivre.test"), "2026-05-01T12:00:00Z");

        together(runner::runDueJobs);

        assertThat(recipients()).containsExactly("late@lumilivre.test");
        assertThat(jobDays()).hasSize(4).containsOnly(LocalDate.of(2026, 5, 10));
    }

    @Test
    void aFailedRunLeavesNothingBehindAndIsTriedAgain() {
        newLoan(newReader("first@lumilivre.test"), "2026-05-01T12:00:00Z");
        newLoan(newReader("second@lumilivre.test"), "2026-05-01T12:00:00Z");
        jdbc.execute("ALTER TABLE outbox_event ADD CONSTRAINT ck_test_refuse "
                + "CHECK (recipient_email <> 'second@lumilivre.test')");
        try {
            runner.runDueJobs();
        } finally {
            jdbc.execute("ALTER TABLE outbox_event DROP CONSTRAINT ck_test_refuse");
        }
        assertThat(recipients()).isEmpty();
        assertThat(jobDays()).hasSize(3);

        clock.advance(Duration.ofHours(1));
        runner.runDueJobs();

        assertThat(recipients()).containsExactlyInAnyOrder("first@lumilivre.test", "second@lumilivre.test");
        assertThat(jobDays()).hasSize(4);
    }

    @Test
    void aReturnCommittedDuringTheRunStaysAReturn() throws Exception {
        Loan loan = newLoan(newReader(null), "2026-05-01T12:00:00Z");

        runJobsWhileStaffCommits(
                "UPDATE loan SET status = 'COMPLETED', returned_at = '2026-05-10T20:59:00Z' WHERE id = ?", loan.getId());

        Loan stored = loanRepository.findById(loan.getId()).orElseThrow();
        assertThat(stored.getStatus()).isEqualTo(LoanStatus.COMPLETED);
        assertThat(stored.getReturnedAt().toInstant()).isEqualTo(Instant.parse("2026-05-10T20:59:00Z"));
    }

    @Test
    void aReservationCancelledDuringTheRunStaysCancelledAndCallsNobody() throws Exception {
        Reservation cancelled = expiredReservation(newReader(null));
        Reservation next = reservationRepository.save(Reservation.builder()
                .reader(newReader("next@lumilivre.test")).book(cancelled.getBook()).queuePosition(2).build());

        runJobsWhileStaffCommits("UPDATE reservation SET status = 'CANCELLED' WHERE id = ?", cancelled.getId());

        assertThat(reservationRepository.findById(cancelled.getId()).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.CANCELLED);
        assertThat(reservationRepository.findById(next.getId()).orElseThrow().getStatus())
                .isEqualTo(ReservationStatus.WAITING);
        assertThat(recipients()).isEmpty();
    }

    @Test
    void theJobPassesOverAReaderWhoIsCancellingAndCallsTheNext() throws Exception {
        Queue queue = queueWithExpiredPickup();

        whileUncommitted(() -> cancel(queue.second()), runner::runDueJobs);

        assertCopyWentToTheThirdReader(queue);
        assertThat(recipients()).containsExactly(queue.third().getReader().getEmail());
    }

    @Test
    void aReaderCalledByTheJobWhoCancelsLeavesTheCopyToTheNext() throws Exception {
        Queue queue = queueWithExpiredPickup();

        whileUncommitted(runner::runDueJobs, () -> cancel(queue.second()));

        assertCopyWentToTheThirdReader(queue);
        assertThat(recipients()).containsExactly(
                queue.second().getReader().getEmail(), queue.third().getReader().getEmail());
    }

    @Test
    void aLoanDueTodayIsOverdueOnlyOnTheNextDay() {
        Reader reader = newReader(null);
        Loan loan = newLoan(reader, "2026-05-10T12:00:00Z");

        runner.runDueJobs();

        assertThat(loanRepository.findActiveLoansForReader(reader.getRegistrationNumber()))
                .extracting(Loan::getId).containsExactly(loan.getId());
        OffsetDateTime before = loanRepository.findById(loan.getId()).orElseThrow().getUpdatedAt();

        clock.set(Instant.parse("2026-05-11T03:00:00Z"));
        runner.runDueJobs();

        Loan stored = loanRepository.findById(loan.getId()).orElseThrow();
        assertThat(stored.getStatus()).isEqualTo(LoanStatus.OVERDUE);
        assertThat(stored.getUpdatedAt()).isAfter(before);
    }

    @Test
    void aReminderDroppedOnPurposeIsNotAFailedDelivery() {
        publisher.publish(EventType.LOAN_REMINDER, "leitor@lumilivre.test", "Assunto", "Corpo");
        clock.advance(Duration.ofDays(1));

        publisher.processPendingEvents();

        assertThat(delivered).isEmpty();
        assertThat(statuses()).containsExactly("DEAD_LETTER");
    }

    @Test
    void aReminderWrittenWhileMidnightPassesBelongsToTheDayOfTheRun() {
        newLoan(newReader("late@lumilivre.test"), "2026-05-10T12:00:00Z");
        MessageResolver slow = mock(MessageResolver.class);
        when(slow.resolve(any(), any(Locale.class), any())).thenReturn("Devolva hoje");
        when(slow.resolve(any(), any(Locale.class))).thenAnswer(call -> {
            clock.set(Instant.parse("2026-05-11T03:00:01Z"));
            return "Assunto";
        });
        clock.set(Instant.parse("2026-05-11T02:59:59Z"));

        new DailyJobRunner(overdueMarker, reservationService,
                new DueDateNotificationJob(loanRepository, publisher, slow),
                readerRecords, jobRuns, transaction, clock).runDueJobs();
        publisher.processPendingEvents();

        assertThat(delivered).isEmpty();
        assertThat(statuses()).containsExactly("DEAD_LETTER");

        runner.runDueJobs();
        publisher.processPendingEvents();

        assertThat(delivered).containsExactly("late@lumilivre.test");
    }

    @Test
    void mailThatExpiredAfterAFailedTryCountsAsFailed() {
        doThrow(new IllegalStateException("smtp fora"))
                .when(emailService).enviarEmailResetSenha(any(), any(), any());
        publisher.publish(EventType.PASSWORD_RESET, "reset@lumilivre.test", "Assunto", "https://lumilivre.test/r");
        publisher.processPendingEvents();
        publisher.publish(EventType.LOAN_REMINDER, "leitor@lumilivre.test", "Assunto", "Corpo");
        assertThat(failedMail()).isZero();

        clock.advance(Duration.ofDays(1));
        publisher.processPendingEvents();

        // O lembrete venceu sem nenhuma tentativa: foi trocado, nao falhou.
        assertThat(statuses()).containsExactly("DEAD_LETTER", "DEAD_LETTER");
        assertThat(failedMail()).isEqualTo(1);
    }

    private double failedMail() {
        return metrics.get("outbox.failed").gauge().value();
    }

    @Test
    void mailWaitsForAnSmtpServerThatIsDownForTwoHours() {
        publisher.publish(EventType.LOAN_CREATED, "leitor@lumilivre.test", "Assunto", "Corpo");
        doThrow(new IllegalStateException("smtp fora"))
                .when(emailService).enviarEmail(any(), any(), any(), any());
        advancing(Duration.ofHours(2));
        assertThat(statuses()).containsExactly("PENDING");

        smtpUp();
        advancing(Duration.ofHours(6));

        assertThat(delivered).containsExactly("leitor@lumilivre.test");
        assertThat(statuses()).containsExactly("SENT");
    }

    @Test
    void oneBadRecipientDoesNotStopTheNext() {
        for (String name : List.of("ruim", "bom", "outro")) {
            publisher.publish(EventType.LOAN_CREATED, name + "@lumilivre.test", "Assunto", "Corpo");
        }
        doThrow(new IllegalStateException("recusado"))
                .when(emailService).enviarEmail(eq("ruim@lumilivre.test"), any(), any(), any());

        publisher.processPendingEvents();

        assertThat(delivered).containsExactly("bom@lumilivre.test", "outro@lumilivre.test");
        assertThat(statuses()).containsExactly("PENDING", "SENT", "SENT");
    }

    @RepeatedTest(5)
    void twoPublishersNeverSendTheSameEventTwice() throws Exception {
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            expected.add("leitor" + i + "@lumilivre.test");
            publisher.publish(EventType.LOAN_CREATED, expected.get(i), "Assunto", "Corpo");
        }
        doAnswer(call -> {
            Thread.sleep(20);
            return delivered.add(call.getArgument(0));
        }).when(emailService).enviarEmail(any(), any(), any(), any());

        together(publisher::processPendingEvents);

        assertThat(delivered).containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    void aPasswordResetGoesAheadOfOlderMail() {
        publisher.publish(EventType.LOAN_CREATED, "antigo@lumilivre.test", "Assunto", "Corpo");
        clock.advance(Duration.ofMinutes(1));
        publisher.publish(EventType.PASSWORD_RESET, "reset@lumilivre.test", "Assunto", "https://lumilivre.test/r");
        doAnswer(call -> delivered.add(call.getArgument(0)))
                .when(emailService).enviarEmailResetSenha(any(), any(), any());

        publisher.processPendingEvents();

        assertThat(delivered).containsExactly("reset@lumilivre.test", "antigo@lumilivre.test");
    }

    private void smtpUp() {
        delivered.clear();
        doAnswer(call -> delivered.add(call.getArgument(0)))
                .when(emailService).enviarEmail(any(), any(), any(), any());
    }

    private void advancing(Duration total) {
        for (long minute = 0; minute < total.toMinutes(); minute++) {
            publisher.processPendingEvents();
            clock.advance(Duration.ofMinutes(1));
        }
    }

    /** A equipe altera a linha e so confirma depois que o job, que ja leu o estado antigo, espera por ela. */
    private void runJobsWhileStaffCommits(String change, UUID id) throws Exception {
        whileUncommitted(() -> jdbc.update(change, id), runner::runDueJobs);
    }

    /** A primeira transacao so confirma quando a segunda ja espera por uma linha dela. */
    private void whileUncommitted(Runnable first, Runnable second) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> waiting = transaction.execute(status -> {
                first.run();
                Future<?> running = pool.submit(second);
                waitForBlockedStatement();
                return running;
            });
            waiting.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    private void cancel(Reservation reservation) {
        reservationService.cancelarReserva(reservation.getId(), reservation.getReader().getRegistrationNumber());
    }

    private void assertCopyWentToTheThirdReader(Queue queue) {
        assertThat(List.of(queue.first(), queue.second(), queue.third()))
                .extracting(r -> reservationRepository.findById(r.getId()).orElseThrow().getStatus())
                .containsExactly(ReservationStatus.EXPIRED, ReservationStatus.CANCELLED, ReservationStatus.READY);
    }

    private void waitForBlockedStatement() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE NOT granted", Long.class) == 0) {
            assertThat(System.nanoTime()).as("no statement ever waited for a locked row").isLessThan(deadline);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
    }

    private static void together(Runnable task) throws Exception {
        CyclicBarrier start = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    task.run();
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private List<String> recipients() {
        return jdbc.queryForList("SELECT recipient_email FROM outbox_event ORDER BY id", String.class);
    }

    private List<String> statuses() {
        return jdbc.queryForList("SELECT status FROM outbox_event ORDER BY id", String.class);
    }

    private List<LocalDate> jobDays() {
        return jdbc.queryForList(
                "SELECT last_success_on FROM job_run WHERE last_success_on IS NOT NULL", LocalDate.class);
    }

    private Loan newLoan(Reader reader, String dueAt) {
        OffsetDateTime due = OffsetDateTime.parse(dueAt);
        BookCopy copy = bookCopyRepository.save(BookCopy.builder()
                .copyCode("T-" + shortId())
                .book(newBook())
                .shelfLocation("A-01")
                .build());
        return loanRepository.save(Loan.builder()
                .reader(reader)
                .bookCopy(copy)
                .borrowedAt(due.minusDays(14))
                .dueAt(due)
                .status(LoanStatus.ACTIVE)
                .build());
    }

    private Reservation expiredReservation(Reader reader) {
        Reservation reservation = Reservation.builder().reader(reader).book(newBook()).queuePosition(1).build();
        reservation.setStatus(ReservationStatus.READY);
        reservation.setExpiresAt(OffsetDateTime.parse("2026-05-09T12:00:00Z"));
        return reservationRepository.save(reservation);
    }

    /** Um exemplar livre: o prazo do primeiro venceu e outros dois leitores esperam. */
    private Queue queueWithExpiredPickup() {
        Reservation first = expiredReservation(newReader(null));
        bookCopyRepository.save(BookCopy.builder()
                .copyCode("T-" + shortId())
                .book(first.getBook())
                .shelfLocation("A-01")
                .build());
        return new Queue(first, waiting(first.getBook(), "second@lumilivre.test", 2),
                waiting(first.getBook(), "third@lumilivre.test", 3));
    }

    private Reservation waiting(Book book, String email, int position) {
        return reservationRepository.save(Reservation.builder()
                .reader(newReader(email)).book(book).queuePosition(position).build());
    }

    private record Queue(Reservation first, Reservation second, Reservation third) {}

    private Book newBook() {
        return bookRepository.save(Book.builder()
                .title("Livro Teste")
                .publisher("Editora Teste")
                .ageRating(AgeRating.values()[0])
                .build());
    }

    private Reader newReader(String email) {
        Reader reader = new Reader();
        reader.setRegistrationNumber(shortId());
        reader.setFullName("Leitor Teste");
        reader.setEmail(email);
        return readerRepository.save(reader);
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 12);
    }
}
