package br.com.lumilivre.api.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

import br.com.lumilivre.api.config.MessageResolver;
import br.com.lumilivre.api.domain.policy.BookAvailabilityPolicy.BookAvailabilityViolationException;
import br.com.lumilivre.api.domain.policy.LoanPolicy.LoanPolicyViolationException;
import br.com.lumilivre.api.dto.loan.LoanRequest;
import br.com.lumilivre.api.enums.BookCopyStatus;
import br.com.lumilivre.api.enums.LoanStatus;
import br.com.lumilivre.api.exception.custom.BusinessRuleException;
import br.com.lumilivre.api.enums.PenaltyCode;
import br.com.lumilivre.api.enums.ReservationStatus;
import br.com.lumilivre.api.model.AppUser;
import br.com.lumilivre.api.model.Book;
import br.com.lumilivre.api.model.BookCopy;
import br.com.lumilivre.api.model.Loan;
import br.com.lumilivre.api.model.OutboxEvent.EventType;
import br.com.lumilivre.api.model.Reservation;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.repository.BookCopyRepository;
import br.com.lumilivre.api.repository.LoanRepository;
import br.com.lumilivre.api.repository.ReservationRepository;
import br.com.lumilivre.api.repository.ReaderRepository;

@ExtendWith(MockitoExtension.class)
class LoanServiceTest {

    private static final UUID COPY_ID = UUID.fromString("00000000-0000-0000-0000-000000000020");

    @Mock
    private ReaderRepository readerRepository;

    @Mock
    private BookCopyRepository bookCopyRepository;

    @Mock
    private LoanRepository loanRepository;

    @Mock
    private ReservationRepository reservationRepository;

    @Mock
    private OutboxPublisherService outboxPublisher;

    @Mock
    private MessageResolver messages;

    @InjectMocks
    private LoanService service;

    @Test
    void cadastrarRejectsDueDateBeforeBorrowDate() {
        LoanRequest request = request();
        request.setDueAt(request.getBorrowedAt().minusDays(1));

        assertThatThrownBy(() -> service.cadastrar(request))
                .isInstanceOf(BusinessRuleException.class)
                .hasMessageContaining("loan.return-date.before-borrow-date");

        verify(loanRepository, never()).save(any(Loan.class));
    }

    @Test
    void cadastrarRejectsReaderAtActiveLoanLimit() {
        when(readerRepository.findByRegistrationNumber("12345")).thenReturn(Optional.of(reader()));
        when(loanRepository.countByReader_RegistrationNumberAndStatus("12345", LoanStatus.ACTIVE))
                .thenReturn((long) LoanStatus.values().length);
        when(loanRepository.countByReader_RegistrationNumberAndStatus("12345", LoanStatus.OVERDUE))
                .thenReturn(0L);

        assertThatThrownBy(() -> service.cadastrar(request()))
                .isInstanceOf(LoanPolicyViolationException.class);

        verify(bookCopyRepository, never()).findByCopyCode(any());
        verify(loanRepository, never()).save(any(Loan.class));
    }

    @Test
    void cadastrarRejectsReaderWithActivePenalty() {
        Reader reader = reader();
        reader.setPenaltyExpiresAt(OffsetDateTime.now().plusDays(2));
        when(readerRepository.findByRegistrationNumber("12345")).thenReturn(Optional.of(reader));
        when(loanRepository.countByReader_RegistrationNumberAndStatus(any(), eq(LoanStatus.ACTIVE))).thenReturn(0L);
        when(loanRepository.countByReader_RegistrationNumberAndStatus(any(), eq(LoanStatus.OVERDUE))).thenReturn(0L);

        assertThatThrownBy(() -> service.cadastrar(request()))
                .isInstanceOf(LoanPolicyViolationException.class);

        verify(bookCopyRepository, never()).findByCopyCode(any());
        verify(loanRepository, never()).save(any(Loan.class));
    }

    @Test
    void cadastrarRejectsUnavailableBookCopy() {
        when(readerRepository.findByRegistrationNumber("12345")).thenReturn(Optional.of(reader()));
        when(loanRepository.countByReader_RegistrationNumberAndStatus(any(), eq(LoanStatus.ACTIVE))).thenReturn(0L);
        when(loanRepository.countByReader_RegistrationNumberAndStatus(any(), eq(LoanStatus.OVERDUE))).thenReturn(0L);
        when(bookCopyRepository.findByCopyCode("T001")).thenReturn(Optional.of(bookCopy(BookCopyStatus.BORROWED)));

        assertThatThrownBy(() -> service.cadastrar(request()))
                .isInstanceOf(BookAvailabilityViolationException.class);

        verify(loanRepository, never()).save(any(Loan.class));
    }

    @Test
    void cadastrarCreatesActiveLoanMarksCopyBorrowedAndPublishesEmail() {
        Reader reader = reader();
        BookCopy copy = bookCopy(BookCopyStatus.AVAILABLE);
        when(readerRepository.findByRegistrationNumber("12345")).thenReturn(Optional.of(reader));
        when(loanRepository.countByReader_RegistrationNumberAndStatus("12345", LoanStatus.ACTIVE)).thenReturn(0L);
        when(loanRepository.countByReader_RegistrationNumberAndStatus("12345", LoanStatus.OVERDUE)).thenReturn(0L);
        when(bookCopyRepository.findByCopyCode("T001")).thenReturn(Optional.of(copy));
        lenient().when(bookCopyRepository.borrowIfAvailable(copy.getId())).thenReturn(1);
        when(loanRepository.save(any(Loan.class))).thenAnswer(invocation -> invocation.getArgument(0));

        Loan saved = service.cadastrar(request());

        assertThat(saved.getReader()).isSameAs(reader);
        assertThat(saved.getBookCopy()).isSameAs(copy);
        assertThat(saved.getStatus()).isEqualTo(LoanStatus.ACTIVE);
        verify(bookCopyRepository).borrowIfAvailable(copy.getId());
        verify(outboxPublisher).publish(eq(EventType.LOAN_CREATED), eq("leitor@lumilivre.test"), any(), any(), any());
    }

    @Test
    void cadastrarRefusesCopyTakenByAnotherDeskAfterTheRead() {
        when(readerRepository.findByRegistrationNumber("12345")).thenReturn(Optional.of(reader()));
        when(bookCopyRepository.findByCopyCode("T001")).thenReturn(Optional.of(bookCopy(BookCopyStatus.AVAILABLE)));
        lenient().when(bookCopyRepository.borrowIfAvailable(COPY_ID)).thenReturn(0);

        assertThatThrownBy(() -> service.cadastrar(request()))
                .isInstanceOf(BookAvailabilityViolationException.class);

        verify(loanRepository, never()).save(any(Loan.class));
        verify(outboxPublisher, never()).publish(any(), any(), any(), any(), any());
    }

    @Test
    void cadastrarRefusesAvailableCopyThatStillHasAnOpenLoan() {
        when(readerRepository.findByRegistrationNumber("12345")).thenReturn(Optional.of(reader()));
        when(bookCopyRepository.findByCopyCode("T001")).thenReturn(Optional.of(bookCopy(BookCopyStatus.AVAILABLE)));
        lenient().when(bookCopyRepository.borrowIfAvailable(COPY_ID)).thenReturn(1);
        lenient().when(loanRepository.existsByBookCopy_CopyCodeAndStatusIn(
                "T001", List.of(LoanStatus.ACTIVE, LoanStatus.OVERDUE))).thenReturn(true);

        assertThatThrownBy(() -> service.cadastrar(request()))
                .isInstanceOf(BookAvailabilityViolationException.class);

        verify(loanRepository, never()).save(any(Loan.class));
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 8})
    void cadastrarKeepsReaderBlockedUntilStaffReleaseTheHeaviestPenalty(long expiredDaysAgo) {
        Reader reader = reader();
        reader.setPenaltyCode(PenaltyCode.BAN);
        reader.setPenaltyExpiresAt(expiredDaysAgo == 0 ? null : OffsetDateTime.now().minusDays(expiredDaysAgo));
        when(readerRepository.findByRegistrationNumber("12345")).thenReturn(Optional.of(reader));

        assertThatThrownBy(() -> service.cadastrar(request()))
                .isInstanceOf(LoanPolicyViolationException.class)
                .hasMessage("loan.policy-violation.reader-blocked");

        assertThat(reader.getPenaltyCode()).isEqualTo(PenaltyCode.BAN);
        verify(loanRepository, never()).save(any(Loan.class));
    }

    @Test
    void cadastrarLendsToAReaderWithARecordWithoutEndDate() {
        Reader reader = reader();
        reader.setPenaltyCode(PenaltyCode.RECORD);
        when(readerRepository.findByRegistrationNumber("12345")).thenReturn(Optional.of(reader));
        when(bookCopyRepository.findByCopyCode("T001")).thenReturn(Optional.of(bookCopy(BookCopyStatus.AVAILABLE)));
        when(bookCopyRepository.borrowIfAvailable(COPY_ID)).thenReturn(1);
        when(loanRepository.save(any(Loan.class))).thenAnswer(invocation -> invocation.getArgument(0));

        assertThat(service.cadastrar(request()).getStatus()).isEqualTo(LoanStatus.ACTIVE);
        assertThat(reader.getPenaltyCode()).isEqualTo(PenaltyCode.RECORD);
    }

    @Test
    void cadastrarClearsExpiredPenaltyBeforeValidatingNewLoan() {
        Reader reader = reader();
        reader.setPenaltyCode(PenaltyCode.WARNING);
        reader.setPenaltyExpiresAt(OffsetDateTime.now().minusDays(1));
        when(readerRepository.findByRegistrationNumber("12345")).thenReturn(Optional.of(reader));
        when(loanRepository.countByReader_RegistrationNumberAndStatus("12345", LoanStatus.ACTIVE)).thenReturn(0L);
        when(loanRepository.countByReader_RegistrationNumberAndStatus("12345", LoanStatus.OVERDUE)).thenReturn(0L);
        when(bookCopyRepository.findByCopyCode("T001")).thenReturn(Optional.of(bookCopy(BookCopyStatus.AVAILABLE)));
        lenient().when(bookCopyRepository.borrowIfAvailable(COPY_ID)).thenReturn(1);
        when(loanRepository.save(any(Loan.class))).thenAnswer(invocation -> invocation.getArgument(0));

        service.cadastrar(request());

        assertThat(reader.getPenaltyCode()).isNull();
        assertThat(reader.getPenaltyExpiresAt()).isNull();
        verify(readerRepository).save(reader);
    }

    @Test
    void atualizarUpdatesDatesForOpenLoan() {
        UUID id = UUID.randomUUID();
        Loan loan = loan(LoanStatus.ACTIVE, OffsetDateTime.now().plusDays(7));
        LoanRequest request = request();
        request.setBorrowedAt(OffsetDateTime.parse("2026-05-01T10:00:00-03:00"));
        request.setDueAt(OffsetDateTime.parse("2026-05-15T10:00:00-03:00"));
        when(loanRepository.findById(id)).thenReturn(Optional.of(loan));
        when(loanRepository.save(loan)).thenReturn(loan);

        Loan updated = service.atualizar(id, request);

        assertThat(updated.getBorrowedAt()).isEqualTo(OffsetDateTime.parse("2026-05-01T10:00:00-03:00"));
        assertThat(updated.getDueAt()).isEqualTo(OffsetDateTime.parse("2026-05-15T10:00:00-03:00"));
    }

    @Test
    void atualizarReopensOverdueLoanWhenDueDateMovesToTheFuture() {
        Loan loan = loan(LoanStatus.OVERDUE, OffsetDateTime.now().minusDays(3));
        when(loanRepository.findById(loan.getId())).thenReturn(Optional.of(loan));
        when(loanRepository.save(loan)).thenReturn(loan);

        assertThat(service.atualizar(loan.getId(), request()).getStatus()).isEqualTo(LoanStatus.ACTIVE);
    }

    @Test
    void atualizarMarksLoanOverdueWhenDueDateMovesToThePast() {
        Loan loan = loan(LoanStatus.ACTIVE, OffsetDateTime.now().plusDays(3));
        LoanRequest request = request();
        request.setBorrowedAt(OffsetDateTime.now().minusDays(10));
        request.setDueAt(OffsetDateTime.now().minusDays(1));
        when(loanRepository.findById(loan.getId())).thenReturn(Optional.of(loan));
        when(loanRepository.save(loan)).thenReturn(loan);

        assertThat(service.atualizar(loan.getId(), request).getStatus()).isEqualTo(LoanStatus.OVERDUE);
    }

    @Test
    void atualizarRejectsDueDateBeforeBorrowDate() {
        Loan loan = loan(LoanStatus.ACTIVE, OffsetDateTime.now().plusDays(3));
        LoanRequest request = request();
        request.setDueAt(request.getBorrowedAt().minusDays(1));
        lenient().when(loanRepository.findById(loan.getId())).thenReturn(Optional.of(loan));

        assertThatThrownBy(() -> service.atualizar(loan.getId(), request))
                .isInstanceOf(BusinessRuleException.class)
                .hasMessageContaining("loan.return-date.before-borrow-date");
        verify(loanRepository, never()).save(any(Loan.class));
    }

    @Test
    void atualizarRejectsCompletedLoan() {
        UUID id = UUID.randomUUID();
        when(loanRepository.findById(id)).thenReturn(Optional.of(loan(LoanStatus.COMPLETED, OffsetDateTime.now())));

        assertThatThrownBy(() -> service.atualizar(id, request()))
                .isInstanceOf(BusinessRuleException.class)
                .hasMessageContaining("loan.already-completed-cannot-update");
        verify(loanRepository, never()).save(any(Loan.class));
    }

    @Test
    void concluirEmprestimoCompletesLoanAndReleasesCopy() {
        UUID id = UUID.randomUUID();
        Loan loan = loan(LoanStatus.ACTIVE, OffsetDateTime.now().plusDays(1));
        when(loanRepository.findById(id)).thenReturn(Optional.of(loan));
        when(loanRepository.save(loan)).thenReturn(loan);
        when(reservationRepository.findFirstByBook_IdAndStatusOrderByQueuePositionAsc(
                loan.getBookCopy().getBook().getId(), ReservationStatus.WAITING)).thenReturn(Optional.empty());

        Loan completed = service.concluirEmprestimo(id);

        assertThat(completed.getStatus()).isEqualTo(LoanStatus.COMPLETED);
        assertThat(completed.getReturnedAt()).isNotNull();
        assertThat(completed.getBookCopy().getStatus()).isEqualTo(BookCopyStatus.AVAILABLE);
        verify(bookCopyRepository).save(completed.getBookCopy());
        verify(outboxPublisher).publish(eq(EventType.LOAN_RETURNED), eq("leitor@lumilivre.test"), any(), any(), any());
    }

    @Test
    void concluirEmprestimoAppliesLatePenaltyAndPromotesNextReservation() {
        UUID id = UUID.randomUUID();
        Loan loan = loan(LoanStatus.ACTIVE, OffsetDateTime.now().minusDays(6));
        Reservation reservation = Reservation.builder()
                .reader(reader("54321", "next@lumilivre.test"))
                .book(loan.getBookCopy().getBook())
                .status(ReservationStatus.WAITING)
                .queuePosition(1)
                .build();
        when(loanRepository.findById(id)).thenReturn(Optional.of(loan));
        when(loanRepository.save(loan)).thenReturn(loan);
        when(reservationRepository.findFirstByBook_IdAndStatusOrderByQueuePositionAsc(
                loan.getBookCopy().getBook().getId(), ReservationStatus.WAITING)).thenReturn(Optional.of(reservation));

        service.concluirEmprestimo(id);

        assertThat(loan.getPenaltyCode()).isEqualTo(PenaltyCode.SUSPENSION);
        assertThat(loan.getReader().getPenaltyCode()).isEqualTo(PenaltyCode.SUSPENSION);
        assertThat(loan.getReader().getPenaltyExpiresAt()).isAfter(OffsetDateTime.now());
        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.READY);
        assertThat(reservation.getNotifiedAt()).isNotNull();
        assertThat(reservation.getExpiresAt()).isNotNull();
        verify(readerRepository).save(loan.getReader());
        verify(reservationRepository).save(reservation);
        verify(outboxPublisher).publish(eq(EventType.REQUEST_ACCEPTED), eq("next@lumilivre.test"), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 24})
    void concluirEmprestimoUpToOneDayLateDoesNotBlockReader(long hoursLate) {
        Loan loan = returned(OffsetDateTime.now().minusHours(hoursLate), reader());

        assertThat(loan.getReader().getPenaltyCode()).isNull();
        assertThat(loan.getReader().getPenaltyExpiresAt()).isNull();
        verify(readerRepository, never()).save(any());
    }

    @ParameterizedTest
    @CsvSource({"2, WARNING, 7", "6, SUSPENSION, 15", "10, BLOCK, 30"})
    void concluirEmprestimoSuspendsReaderForTheDocumentedPeriod(long daysLate, PenaltyCode code, long days) {
        OffsetDateTime before = OffsetDateTime.now();
        Loan loan = returned(before.minusDays(daysLate), reader());

        assertThat(loan.getPenaltyCode()).isEqualTo(code);
        assertThat(loan.getReader().getPenaltyCode()).isEqualTo(code);
        assertThat(loan.getReader().getPenaltyExpiresAt())
                .isCloseTo(before.plusDays(days), within(1, ChronoUnit.MINUTES));
    }

    @Test
    void concluirEmprestimoOverNinetyDaysLateBlocksReaderWithoutEndDate() {
        Loan loan = returned(OffsetDateTime.now().minusDays(100), reader());

        assertThat(loan.getReader().getPenaltyCode()).isEqualTo(PenaltyCode.BAN);
        assertThat(loan.getReader().getPenaltyExpiresAt()).isNull();
    }

    @Test
    void concluirEmprestimoAppliesNewPenaltyOverAnExpiredHeavierOne() {
        Reader reader = reader();
        reader.setPenaltyCode(PenaltyCode.BLOCK);
        reader.setPenaltyExpiresAt(OffsetDateTime.now().minusDays(1));

        returned(OffsetDateTime.now().minusDays(3), reader);

        assertThat(reader.getPenaltyCode()).isEqualTo(PenaltyCode.WARNING);
        assertThat(reader.getPenaltyExpiresAt()).isAfter(OffsetDateTime.now());
    }

    @Test
    void concluirEmprestimoKeepsAnActiveHeavierPenalty() {
        Reader reader = reader();
        OffsetDateTime expiresAt = OffsetDateTime.now().plusDays(20);
        reader.setPenaltyCode(PenaltyCode.BLOCK);
        reader.setPenaltyExpiresAt(expiresAt);

        returned(OffsetDateTime.now().minusDays(3), reader);

        assertThat(reader.getPenaltyCode()).isEqualTo(PenaltyCode.BLOCK);
        assertThat(reader.getPenaltyExpiresAt()).isEqualTo(expiresAt);
    }

    @Test
    void excluirActiveLoanReleasesCopyBeforeDeletingLoan() {
        UUID id = UUID.randomUUID();
        Loan loan = loan(LoanStatus.ACTIVE, OffsetDateTime.now().plusDays(1));
        loan.getBookCopy().setStatus(BookCopyStatus.BORROWED);
        when(loanRepository.findById(id)).thenReturn(Optional.of(loan));

        service.excluir(id);

        assertThat(loan.getBookCopy().getStatus()).isEqualTo(BookCopyStatus.AVAILABLE);
        verify(bookCopyRepository).save(loan.getBookCopy());
        verify(loanRepository).deleteById(id);
    }

    @Test
    void renovarExtendsDueDateIncrementsCounterAndPublishesEmail() {
        UUID id = UUID.randomUUID();
        OffsetDateTime originalDueAt = OffsetDateTime.now().plusDays(3);
        Loan loan = loan(LoanStatus.ACTIVE, originalDueAt);
        loan.setRenewalCount(1);
        when(loanRepository.findById(id)).thenReturn(Optional.of(loan));
        when(reservationRepository.findFirstByBook_IdAndStatusOrderByQueuePositionAsc(
                loan.getBookCopy().getBook().getId(), ReservationStatus.WAITING)).thenReturn(Optional.empty());
        when(loanRepository.save(loan)).thenReturn(loan);

        Loan renewed = service.renovar(id);

        assertThat(renewed.getDueAt()).isEqualTo(originalDueAt.plusDays(14));
        assertThat(renewed.getRenewalCount()).isEqualTo(2);
        assertThat(renewed.getStatus()).isEqualTo(LoanStatus.ACTIVE);
        verify(outboxPublisher).publish(eq(EventType.REQUEST_ACCEPTED), eq("leitor@lumilivre.test"), any(), any(), any());
    }

    @ParameterizedTest
    @EnumSource(value = LoanStatus.class, names = {"ACTIVE", "OVERDUE"})
    void renovarRejectsOverdueLoan(LoanStatus status) {
        OffsetDateTime dueAt = OffsetDateTime.now().minusHours(1);
        Loan loan = loan(status, dueAt);
        when(loanRepository.findById(loan.getId())).thenReturn(Optional.of(loan));

        assertThatThrownBy(() -> service.renovar(loan.getId()))
                .isInstanceOf(LoanPolicyViolationException.class)
                .hasMessage("loan.policy-violation.overdue-loans-pending");

        assertThat(loan.getDueAt()).isEqualTo(dueAt);
        verify(loanRepository, never()).save(any(Loan.class));
    }

    @Test
    void renovarRejectsReaderBlockedUntilRelease() {
        Loan loan = loan(LoanStatus.ACTIVE, OffsetDateTime.now().plusDays(3));
        loan.getReader().setPenaltyCode(PenaltyCode.BAN);
        when(loanRepository.findById(loan.getId())).thenReturn(Optional.of(loan));

        assertThatThrownBy(() -> service.renovar(loan.getId()))
                .isInstanceOf(LoanPolicyViolationException.class)
                .hasMessage("loan.policy-violation.reader-blocked");
    }

    @Test
    void renovarRejectsWhenAnotherReaderIsFirstInReservationQueue() {
        UUID id = UUID.randomUUID();
        Loan loan = loan(LoanStatus.ACTIVE, OffsetDateTime.now().plusDays(7));
        Reservation reservation = Reservation.builder()
                .reader(reader("54321", "next@lumilivre.test"))
                .book(loan.getBookCopy().getBook())
                .status(ReservationStatus.WAITING)
                .queuePosition(1)
                .build();
        when(loanRepository.findById(id)).thenReturn(Optional.of(loan));
        when(reservationRepository.findFirstByBook_IdAndStatusOrderByQueuePositionAsc(
                loan.getBookCopy().getBook().getId(), ReservationStatus.WAITING)).thenReturn(Optional.of(reservation));

        assertThatThrownBy(() -> service.renovar(id))
                .isInstanceOf(LoanPolicyViolationException.class)
                .hasMessageContaining("loan.renewal.queued-reservation");
        verify(loanRepository, never()).save(any(Loan.class));
    }

    @Test
    void buscarPorTextoBlankDelegatesToAdvancedSearchWithStatusOrdering() {
        var pageable = PageRequest.of(0, 20, Sort.by("status").ascending());
        when(loanRepository.searchAdvancedListItems(
                eq(null), eq(null), eq(null), eq(null), eq(null), eq(null), eq(null), eq(null), any(), any()))
                .thenReturn(new PageImpl<>(List.of()));

        service.buscarPorTexto(" ", pageable);

        ArgumentCaptor<PageRequest> captor = ArgumentCaptor.forClass(PageRequest.class);
        verify(loanRepository).searchAdvancedListItems(
                eq(null), eq(null), eq(null), eq(null), eq(null), eq(null), eq(null), eq(null), any(),
                captor.capture());
        Sort sort = captor.getValue().getSort();
        assertThat(sort.getOrderFor("status")).isNull();
        assertThat(sort.getOrderFor("dueAt")).isNotNull();
        assertThat(sort.toList()).hasSize(2);
    }

    @Test
    void overdueCountersCombineStoredOverdueAndActivePastDueLoans() {
        when(loanRepository.countByStatusIn(List.of(LoanStatus.OVERDUE))).thenReturn(2L);
        when(loanRepository.findByStatusAndDueAtBefore(eq(LoanStatus.ACTIVE), any()))
                .thenReturn(List.of(loan(LoanStatus.ACTIVE, OffsetDateTime.now().minusDays(1))));

        assertThat(service.getContagemAtrasadosReal()).isEqualTo(3);
    }

    @Test
    void statusSummaryAggregatesGlobalCountsWithAdvancedFilterSemantics() {
        // Atrasados = OVERDUE armazenados (5) + ACTIVE já vencidos (3), como no filtro.
        when(loanRepository.countByStatusAndDueAtGreaterThanEqual(eq(LoanStatus.ACTIVE), any())).thenReturn(40L);
        when(loanRepository.countByStatus(LoanStatus.OVERDUE)).thenReturn(5L);
        when(loanRepository.countByStatusAndDueAtBefore(eq(LoanStatus.ACTIVE), any())).thenReturn(3L);
        when(loanRepository.countByDueAtBetween(any(), any())).thenReturn(7L);
        when(loanRepository.countByStatus(LoanStatus.COMPLETED)).thenReturn(112L);
        when(loanRepository.count()).thenReturn(164L);

        var summary = service.getStatusSummary();

        assertThat(summary.all()).isEqualTo(164L);
        assertThat(summary.active()).isEqualTo(40L);
        assertThat(summary.overdue()).isEqualTo(8L);
        assertThat(summary.dueToday()).isEqualTo(7L);
        assertThat(summary.completed()).isEqualTo(112L);
    }

    private Loan returned(OffsetDateTime dueAt, Reader reader) {
        Loan loan = loan(LoanStatus.ACTIVE, dueAt);
        loan.setReader(reader);
        when(loanRepository.findById(loan.getId())).thenReturn(Optional.of(loan));
        when(loanRepository.save(loan)).thenReturn(loan);
        return service.concluirEmprestimo(loan.getId());
    }

    private static LoanRequest request() {
        OffsetDateTime now = OffsetDateTime.now();
        return LoanRequest.builder()
                .readerRegistrationNumber("12345")
                .copyCode("T001")
                .borrowedAt(now)
                .dueAt(now.plusDays(14))
                .build();
    }

    private static Reader reader() {
        return reader("12345", "leitor@lumilivre.test");
    }

    private static Reader reader(String registrationNumber, String email) {
        Reader reader = new Reader();
        reader.setRegistrationNumber(registrationNumber);
        reader.setFullName("Leitor Teste");
        reader.setEmail(email);
        AppUser appUser = AppUser.builder()
                .email(email)
                .role(br.com.lumilivre.api.enums.Role.READER)
                .preferredLocale("en-US")
                .reader(reader)
                .build();
        reader.setAppUser(appUser);
        return reader;
    }

    private static BookCopy bookCopy(BookCopyStatus status) {
        Book book = new Book();
        book.setId(UUID.fromString("00000000-0000-0000-0000-000000000010"));
        book.setTitle("Livro Teste");

        BookCopy copy = new BookCopy();
        copy.setId(COPY_ID);
        copy.setCopyCode("T001");
        copy.setStatus(status);
        copy.setBook(book);
        return copy;
    }

    private static Loan loan(LoanStatus status, OffsetDateTime dueAt) {
        return Loan.builder()
                .id(UUID.randomUUID())
                .reader(reader())
                .bookCopy(bookCopy(BookCopyStatus.BORROWED))
                .borrowedAt(dueAt.minusDays(14))
                .dueAt(dueAt)
                .status(status)
                .build();
    }
}
