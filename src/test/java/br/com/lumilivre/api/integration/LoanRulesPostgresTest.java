package br.com.lumilivre.api.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import br.com.lumilivre.api.domain.policy.BookAvailabilityPolicy.BookAvailabilityViolationException;
import br.com.lumilivre.api.domain.policy.LoanPolicy.LoanPolicyViolationException;
import br.com.lumilivre.api.dto.book.BookCopyRequest;
import br.com.lumilivre.api.dto.loan.LoanRequest;
import br.com.lumilivre.api.enums.AgeRating;
import br.com.lumilivre.api.enums.BookCopyStatus;
import br.com.lumilivre.api.enums.LoanRequestStatus;
import br.com.lumilivre.api.enums.PenaltyCode;
import br.com.lumilivre.api.enums.ReservationStatus;
import br.com.lumilivre.api.exception.custom.BusinessRuleException;
import br.com.lumilivre.api.model.Book;
import br.com.lumilivre.api.model.BookCopy;
import br.com.lumilivre.api.model.Loan;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.model.Reservation;
import br.com.lumilivre.api.repository.BookCopyRepository;
import br.com.lumilivre.api.repository.BookRepository;
import br.com.lumilivre.api.repository.LoanRepository;
import br.com.lumilivre.api.repository.LoanRequestRepository;
import br.com.lumilivre.api.repository.ReaderRepository;
import br.com.lumilivre.api.repository.ReservationRepository;
import br.com.lumilivre.api.service.BookCopyService;
import br.com.lumilivre.api.service.LoanRequestService;
import br.com.lumilivre.api.service.LoanService;
import br.com.lumilivre.api.service.ReservationService;

/** Regras de emprestimo e de reserva que dependem do banco: concorrencia, travas e o que fica gravado. */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "app.scheduling.enabled=false",
        "lumilivre.storage.provider=local",
        "lumilivre.storage.local.base-dir=./build/storage-integration",
        "spring.flyway.locations=classpath:db/migration",
        "spring.jpa.hibernate.ddl-auto=validate"
})
class LoanRulesPostgresTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("lumilivre_loan_rules")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void datasourceProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @Autowired
    private LoanService loanService;

    @Autowired
    private LoanRequestService loanRequestService;

    @Autowired
    private BookCopyService bookCopyService;

    @Autowired
    private LoanRepository loanRepository;

    @Autowired
    private LoanRequestRepository loanRequestRepository;

    @Autowired
    private BookRepository bookRepository;

    @Autowired
    private BookCopyRepository bookCopyRepository;

    @Autowired
    private ReaderRepository readerRepository;

    @Autowired
    private ReservationService reservationService;

    @Autowired
    private ReservationRepository reservationRepository;

    @RepeatedTest(5)
    void twoDesksLendingTheSameCopyEndWithExactlyOneLoan() throws Exception {
        BookCopy copy = newCopy();
        LoanRequest first = loanRequest(newReader(), copy, OffsetDateTime.now().plusDays(14));
        LoanRequest second = loanRequest(newReader(), copy, OffsetDateTime.now().plusDays(14));

        List<Throwable> failures = runTogether(
                () -> loanService.cadastrar(first), () -> loanService.cadastrar(second));

        assertThat(failures).hasSize(1);
        assertThat(failures.get(0)).isInstanceOf(BookAvailabilityViolationException.class);
        assertThat(loanRepository.findByBookCopy_CopyCode(copy.getCopyCode())).hasSize(1);
        assertThat(statusOf(copy)).isEqualTo(BookCopyStatus.BORROWED);
    }

    @RepeatedTest(5)
    void sameRequestSentTwiceEndsWithExactlyOnePendingRequest() throws Exception {
        Reader reader = newReader();
        UUID bookId = newCopy().getBook().getId();
        Callable<String> submit = () ->
                loanRequestService.solicitarEmprestimoPorLivro(reader.getRegistrationNumber(), bookId);

        List<Throwable> failures = runTogether(submit, submit);

        assertThat(failures).hasSize(1);
        assertThat(failures.get(0)).isInstanceOf(BusinessRuleException.class)
                .hasMessageContaining("request.already-pending");
        assertThat(loanRequestRepository.findByReader_RegistrationNumberAndStatus(
                reader.getRegistrationNumber(), LoanRequestStatus.PENDING)).hasSize(1);
    }

    @Test
    void lentCopyCannotBeMadeAvailableByHand() {
        BookCopy copy = newCopy();
        loanService.cadastrar(loanRequest(newReader(), copy, OffsetDateTime.now().plusDays(14)));

        assertThatThrownBy(() -> bookCopyService.atualizar(copy.getCopyCode(), BookCopyRequest.builder()
                .bookId(copy.getBook().getId())
                .copyCode(copy.getCopyCode())
                .status("AVAILABLE")
                .physicalLocation("B-02")
                .build()))
                .isInstanceOf(BusinessRuleException.class)
                .hasMessageContaining("book.copy.cannot-release-active-loan");

        assertThat(statusOf(copy)).isEqualTo(BookCopyStatus.BORROWED);
    }

    @ParameterizedTest
    @CsvSource({"1, , ", "24, , ", "48, WARNING, 7", "240, BLOCK, 30", "2400, BAN, "})
    void lateReturnStoresTheDocumentedPenalty(long hoursLate, PenaltyCode code, Integer suspensionDays) {
        OffsetDateTime now = OffsetDateTime.now();
        Reader reader = newReader();
        BookCopy copy = newCopy();
        Loan loan = loanService.cadastrar(loanRequest(reader, copy, now.minusHours(hoursLate)));

        loanService.concluirEmprestimo(loan.getId());

        Reader stored = readerRepository.findById(reader.getId()).orElseThrow();
        assertThat(stored.getPenaltyCode()).isEqualTo(code);
        if (suspensionDays == null) {
            assertThat(stored.getPenaltyExpiresAt()).isNull();
        } else {
            assertThat(stored.getPenaltyExpiresAt())
                    .isBetween(now.plusDays(suspensionDays), now.plusDays(suspensionDays).plusMinutes(1));
        }
        assertThat(statusOf(copy)).isEqualTo(BookCopyStatus.AVAILABLE);
    }

    @Test
    void heaviestPenaltyBlocksLoansUntilItIsCleared() {
        Reader reader = newReader();
        reader.setPenaltyCode(PenaltyCode.BAN);
        readerRepository.save(reader);
        LoanRequest request = loanRequest(reader, newCopy(), OffsetDateTime.now().plusDays(14));

        assertThatThrownBy(() -> loanService.cadastrar(request))
                .isInstanceOf(LoanPolicyViolationException.class);

        Reader blocked = readerRepository.findById(reader.getId()).orElseThrow();
        blocked.setPenaltyCode(null);
        readerRepository.save(blocked);

        assertThat(loanService.cadastrar(request).getId()).isNotNull();
    }

    @Test
    void aReturnedCopyIsKeptForTheReaderWhoReserved() {
        BookCopy copy = newCopy();
        Loan loan = lend(newReader(), copy);
        Reservation reservation = reserve(copy);

        loanService.concluirEmprestimo(loan.getId());

        assertThat(statusOf(reservation)).isEqualTo(ReservationStatus.READY);
        assertHeldForTheQueue(() -> lend(newReader(), copy));
        assertThat(statusOf(copy)).isEqualTo(BookCopyStatus.AVAILABLE);
    }

    @Test
    void theReservationEndsWhenItsReaderTakesTheBook() {
        BookCopy copy = newCopy();
        Loan loan = lend(newReader(), copy);
        Reader holder = newReader();
        Reservation held = reserve(holder, copy);
        Reservation next = reserve(copy);
        loanService.concluirEmprestimo(loan.getId());

        lend(holder, copy);

        assertThat(statusOf(held)).isEqualTo(ReservationStatus.FULFILLED);
        assertThat(statusOf(next)).isEqualTo(ReservationStatus.WAITING);
    }

    @Test
    void aWaitingReaderWhoTakesAFreeCopyLeavesTheQueue() {
        BookCopy copy = newCopy();
        Reader reader = newReader();
        Reservation reservation = reserve(reader, copy);

        lend(reader, copy);

        assertThat(statusOf(reservation)).isEqualTo(ReservationStatus.FULFILLED);
    }

    @Test
    void oneReservationHoldsOnlyOneOfTwoCopies() {
        BookCopy first = newCopy();
        BookCopy second = newCopy(first.getBook());
        Loan firstLoan = lend(newReader(), first);
        Loan secondLoan = lend(newReader(), second);
        Reader holder = newReader();
        Reservation reservation = reserve(holder, first);
        loanService.concluirEmprestimo(firstLoan.getId());
        loanService.concluirEmprestimo(secondLoan.getId());

        lend(newReader(), first);

        assertHeldForTheQueue(() -> lend(newReader(), second));
        lend(holder, second);
        assertThat(statusOf(reservation)).isEqualTo(ReservationStatus.FULFILLED);
    }

    @RepeatedTest(5)
    void twoDesksCannotTakeTheCopyLeftForTheQueue() throws Exception {
        BookCopy first = newCopy();
        BookCopy second = newCopy(first.getBook());
        Loan loan = lend(newReader(), first);
        reserve(first);
        loanService.concluirEmprestimo(loan.getId());
        Reader one = newReader();
        Reader other = newReader();

        List<Throwable> failures = runTogether(() -> lend(one, first), () -> lend(other, second));

        assertThat(failures).hasSize(1);
        assertThat(failures.get(0)).hasMessage("reservation.policy.copies-held");
    }

    @Test
    void cancellingAReadyReservationCallsTheNextReader() {
        BookCopy copy = newCopy();
        Loan loan = lend(newReader(), copy);
        Reader holder = newReader();
        Reservation held = reserve(holder, copy);
        Reservation next = reserve(copy);
        loanService.concluirEmprestimo(loan.getId());

        reservationService.cancelarReserva(held.getId(), holder.getRegistrationNumber());

        assertThat(statusOf(held)).isEqualTo(ReservationStatus.CANCELLED);
        assertThat(statusOf(next)).isEqualTo(ReservationStatus.READY);
    }

    @ParameterizedTest
    @EnumSource(value = ReservationStatus.class, names = {"FULFILLED", "CANCELLED", "EXPIRED"})
    void aReservationThatEndedCannotBeCancelled(ReservationStatus ended) {
        Reader reader = newReader();
        Reservation reservation = reserve(reader, newCopy());
        reservation.setStatus(ended);
        reservationRepository.save(reservation);

        assertThatThrownBy(() -> reservationService.cancelarReserva(
                reservation.getId(), reader.getRegistrationNumber()))
                .isInstanceOf(BusinessRuleException.class)
                .hasMessage("reservation.already-ended");

        assertThat(statusOf(reservation)).isEqualTo(ended);
    }

    @Test
    void deletingAnOpenLoanCallsTheNextReader() {
        BookCopy copy = newCopy();
        Loan loan = lend(newReader(), copy);
        Reservation reservation = reserve(copy);

        loanService.excluir(loan.getId());

        assertThat(loanRepository.existsById(loan.getId())).isFalse();
        assertThat(statusOf(reservation)).isEqualTo(ReservationStatus.READY);
    }

    @ParameterizedTest
    @CsvSource({"AVAILABLE, READY", "MAINTENANCE, WAITING"})
    void anExpiryCallsTheNextReaderOnlyWithAFreeCopy(BookCopyStatus copyStatus, ReservationStatus expected) {
        BookCopy copy = newCopy();
        Reservation held = reserve(copy);
        Reservation next = reserve(copy);
        held.setStatus(ReservationStatus.READY);
        held.setExpiresAt(OffsetDateTime.now().minusHours(1));
        reservationRepository.save(held);
        copy.setStatus(copyStatus);
        bookCopyRepository.save(copy);

        reservationService.expirarReservasVencidas();

        assertThat(statusOf(held)).isEqualTo(ReservationStatus.EXPIRED);
        assertThat(statusOf(next)).isEqualTo(expected);
    }

    @RepeatedTest(5)
    void twoReservationsAtTheSameMomentGetDifferentPositions() throws Exception {
        BookCopy copy = newCopy();
        Reader one = newReader();
        Reader other = newReader();

        assertThat(runTogether(() -> reserve(one, copy), () -> reserve(other, copy))).isEmpty();

        assertThat(List.of(one, other))
                .flatExtracting(reader -> reservationRepository
                        .findByReader_RegistrationNumberOrderByCreatedAtDesc(reader.getRegistrationNumber()))
                .extracting(Reservation::getQueuePosition)
                .containsExactlyInAnyOrder(1, 2);
    }

    @Test
    void aRequestIsNotApprovedWithACopyHeldForAnotherReader() {
        BookCopy copy = newCopy();
        Loan loan = lend(newReader(), copy);
        reserve(copy);
        loanService.concluirEmprestimo(loan.getId());
        Reader reader = newReader();
        loanRequestService.solicitarEmprestimo(reader.getRegistrationNumber(), copy.getCopyCode());
        UUID requestId = loanRequestRepository.findByReader_RegistrationNumberAndStatus(
                reader.getRegistrationNumber(), LoanRequestStatus.PENDING).get(0).getId();

        assertHeldForTheQueue(() -> loanRequestService.processarSolicitacao(requestId, true));

        assertThat(loanRequestRepository.findById(requestId).orElseThrow().getStatus())
                .isEqualTo(LoanRequestStatus.PENDING);
        assertThat(statusOf(copy)).isEqualTo(BookCopyStatus.AVAILABLE);
    }

    private static void assertHeldForTheQueue(ThrowingCallable attempt) {
        assertThatThrownBy(attempt)
                .isInstanceOf(BookAvailabilityViolationException.class)
                .hasMessage("reservation.policy.copies-held");
    }

    private static List<Throwable> runTogether(Callable<?> first, Callable<?> second) throws Exception {
        CyclicBarrier start = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (Callable<?> task : List.of(first, second)) {
                futures.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
            List<Throwable> failures = new ArrayList<>();
            for (Future<?> future : futures) {
                try {
                    future.get(30, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    failures.add(e.getCause());
                }
            }
            return failures;
        } finally {
            pool.shutdownNow();
        }
    }

    private BookCopyStatus statusOf(BookCopy copy) {
        return bookCopyRepository.findById(copy.getId()).orElseThrow().getStatus();
    }

    private ReservationStatus statusOf(Reservation reservation) {
        return reservationRepository.findById(reservation.getId()).orElseThrow().getStatus();
    }

    private Loan lend(Reader reader, BookCopy copy) {
        return loanService.cadastrar(loanRequest(reader, copy, OffsetDateTime.now().plusDays(14)));
    }

    private Reservation reserve(BookCopy copy) {
        return reserve(newReader(), copy);
    }

    private Reservation reserve(Reader reader, BookCopy copy) {
        return reservationService.criarReserva(reader.getRegistrationNumber(), copy.getBook().getId());
    }

    private BookCopy newCopy() {
        return newCopy(bookRepository.save(Book.builder()
                .title("Livro Teste")
                .publisher("Editora Teste")
                .ageRating(AgeRating.values()[0])
                .build()));
    }

    private BookCopy newCopy(Book book) {
        return bookCopyRepository.save(BookCopy.builder()
                .copyCode("T-" + shortId())
                .book(book)
                .shelfLocation("A-01")
                .build());
    }

    private Reader newReader() {
        String id = shortId();
        Reader reader = new Reader();
        reader.setRegistrationNumber(id);
        reader.setFullName("Leitor Teste");
        reader.setEmail(id + "@lumilivre.test");
        return readerRepository.save(reader);
    }

    private static LoanRequest loanRequest(Reader reader, BookCopy copy, OffsetDateTime dueAt) {
        return LoanRequest.builder()
                .readerRegistrationNumber(reader.getRegistrationNumber())
                .copyCode(copy.getCopyCode())
                .borrowedAt(dueAt.minusDays(14))
                .dueAt(dueAt)
                .build();
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 12);
    }
}
