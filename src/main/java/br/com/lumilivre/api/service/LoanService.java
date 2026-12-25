package br.com.lumilivre.api.service;

import static br.com.lumilivre.api.config.CacheNames.DASHBOARD_ACTIVE_OVERDUE_COUNT;
import static br.com.lumilivre.api.config.CacheNames.DASHBOARD_OVERDUE_COUNT;
import static br.com.lumilivre.api.config.CacheNames.DASHBOARD_OVERDUE_LIST;
import static br.com.lumilivre.api.config.CacheNames.DASHBOARD_STATS;

import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.JpaSort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import br.com.lumilivre.api.config.MessageResolver;
import br.com.lumilivre.api.domain.policy.BookAvailabilityPolicy.BookAvailabilityViolationException;
import br.com.lumilivre.api.domain.policy.LoanPolicy;
import br.com.lumilivre.api.domain.policy.PenaltyPolicy;
import br.com.lumilivre.api.dto.loan.ActiveLoanItem;
import br.com.lumilivre.api.dto.loan.LoanListItem;
import br.com.lumilivre.api.dto.loan.LoanRequest;
import br.com.lumilivre.api.dto.loan.LoanStatusSummaryResponse;
import br.com.lumilivre.api.enums.LoanStatus;
import br.com.lumilivre.api.enums.BookCopyStatus;
import br.com.lumilivre.api.enums.PenaltyCode;
import br.com.lumilivre.api.enums.ReservationStatus;
import br.com.lumilivre.api.exception.custom.ResourceNotFoundException;
import br.com.lumilivre.api.exception.custom.BusinessRuleException;
import br.com.lumilivre.api.model.BookCopy;
import br.com.lumilivre.api.model.Loan;
import br.com.lumilivre.api.model.OutboxEvent.EventType;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.repository.BookCopyRepository;
import br.com.lumilivre.api.repository.LoanRepository;
import br.com.lumilivre.api.repository.ReservationRepository;
import br.com.lumilivre.api.repository.ReaderRepository;
import br.com.lumilivre.api.security.Auditable;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class LoanService {

    private static final String STATUS_ORDER_EXPR =
            "(CASE WHEN e.status = 'COMPLETED' THEN 1 ELSE 0 END)";

    private final ReaderRepository readerRepository;
    private final BookCopyRepository bookCopyRepository;
    private final LoanRepository loanRepository;
    private final ReservationRepository reservationRepository;
    private final ReservationService reservationService;
    private final OutboxPublisherService outboxPublisher;
    private final MessageResolver messages;
    private final Clock clock;

    @Value("${lumilivre.loan.penalty.warning-days:" + PenaltyPolicy.WARNING_DAYS + "}")
    private int warningDays = PenaltyPolicy.WARNING_DAYS;

    @Value("${lumilivre.loan.penalty.suspension-days:" + PenaltyPolicy.SUSPENSION_DAYS + "}")
    private int suspensionDays = PenaltyPolicy.SUSPENSION_DAYS;

    @Value("${lumilivre.loan.penalty.block-days:" + PenaltyPolicy.BLOCK_DAYS + "}")
    private int blockDays = PenaltyPolicy.BLOCK_DAYS;

    @Auditable(action = "LOAN_CREATED", targetParam = "#request.readerRegistrationNumber")
    @Transactional
    @CacheEvict(value = {
            DASHBOARD_STATS,
            DASHBOARD_ACTIVE_OVERDUE_COUNT,
            DASHBOARD_OVERDUE_COUNT,
            DASHBOARD_OVERDUE_LIST
    }, allEntries = true)
    public Loan cadastrar(LoanRequest request) {
        validarDatas(request);

        Reader reader = readerRepository.findByRegistrationNumber(request.getReaderRegistrationNumber())
                .orElseThrow(() -> ResourceNotFoundException.ofKey("reader.not-found"));

        OffsetDateTime now = OffsetDateTime.now(clock);
        LoanPolicy.validateReaderNotBlocked(reader.getPenaltyCode());
        if (reader.getPenaltyExpiresAt() != null && reader.getPenaltyExpiresAt().isBefore(now)) {
            reader.setPenaltyCode(null);
            reader.setPenaltyExpiresAt(null);
            readerRepository.save(reader);
        }

        long activeLoans = loanRepository.countByReader_RegistrationNumberAndStatus(
                reader.getRegistrationNumber(), LoanStatus.ACTIVE)
                + loanRepository.countByReader_RegistrationNumberAndStatus(
                        reader.getRegistrationNumber(), LoanStatus.OVERDUE);

        LoanPolicy.validateNewLoan(activeLoans, reader.getPenaltyExpiresAt());

        BookCopy bookCopy = bookCopyRepository.findByCopyCode(request.getCopyCode())
                .orElseThrow(() -> ResourceNotFoundException.ofKey("book.copy.not-found"));

        UUID bookId = bookCopy.getBook().getId();
        reservationRepository.lockBook(bookId);

        // O UPDATE segura a linha do exemplar ate o commit, entao a segunda
        // conferencia ja enxerga qualquer emprestimo gravado por outro balcao.
        if (bookCopyRepository.borrowIfAvailable(bookCopy.getId()) == 0
                || loanRepository.existsByBookCopy_CopyCodeAndStatusIn(bookCopy.getCopyCode(),
                        List.of(LoanStatus.ACTIVE, LoanStatus.OVERDUE))) {
            throw new BookAvailabilityViolationException("book.copy.not-available", BookCopyStatus.BORROWED);
        }

        reservationService.atenderReserva(reader.getRegistrationNumber(), bookId);

        Loan loan = Loan.builder()
                .reader(reader)
                .bookCopy(bookCopy)
                .borrowedAt(request.getBorrowedAt())
                .dueAt(request.getDueAt())
                .status(LoanPolicy.openStatus(request.getDueAt(), PenaltyPolicy.libraryDay(now)))
                .build();

        Loan saved = loanRepository.save(loan);

        enviarEmailEmprestimo(reader, bookCopy, request);

        return saved;
    }

    @Transactional
    @CacheEvict(value = {
            DASHBOARD_STATS,
            DASHBOARD_ACTIVE_OVERDUE_COUNT,
            DASHBOARD_OVERDUE_COUNT,
            DASHBOARD_OVERDUE_LIST
    }, allEntries = true)
    public Loan atualizar(UUID id, LoanRequest request) {
        Loan loan = loanRepository.findById(id)
                .orElseThrow(() -> ResourceNotFoundException.ofKey("loan.not-found"));

        if (loan.getStatus() == LoanStatus.COMPLETED) {
            throw BusinessRuleException.ofKey("loan.already-completed-cannot-update");
        }

        validarDatas(request);

        loan.setBorrowedAt(request.getBorrowedAt());
        loan.setDueAt(request.getDueAt());
        loan.setStatus(LoanPolicy.openStatus(request.getDueAt(), today()));

        return loanRepository.save(loan);
    }

    @Auditable(action = "LOAN_RETURNED", targetParam = "#id")
    @Transactional
    @CacheEvict(value = {
            DASHBOARD_STATS,
            DASHBOARD_ACTIVE_OVERDUE_COUNT,
            DASHBOARD_OVERDUE_COUNT,
            DASHBOARD_OVERDUE_LIST
    }, allEntries = true)
    public Loan concluirEmprestimo(UUID id) {
        Loan loan = loanRepository.findById(id)
                .orElseThrow(() -> ResourceNotFoundException.ofKey("loan.not-found"));

        if (loan.getStatus() == LoanStatus.COMPLETED) {
            throw BusinessRuleException.ofKey("loan.already-completed");
        }

        OffsetDateTime now = OffsetDateTime.now(clock);
        Reader reader = loan.getReader();

        long daysLate = PenaltyPolicy.daysLate(loan.getDueAt(), now);
        if (daysLate > 0) {
            PenaltyCode penalty = PenaltyPolicy.calculate(daysLate);
            loan.setPenaltyCode(penalty);

            PenaltyCode current = PenaltyPolicy.isActive(reader.getPenaltyCode(), reader.getPenaltyExpiresAt(), now)
                    ? reader.getPenaltyCode()
                    : null;
            if (PenaltyPolicy.suspendsReader(penalty) && PenaltyPolicy.isMoreSevere(penalty, current)) {
                reader.setPenaltyCode(penalty);
                reader.setPenaltyExpiresAt(fimDaPenalidade(penalty, now));
                readerRepository.save(reader);
            }
        }

        loan.setStatus(LoanStatus.COMPLETED);
        loan.setReturnedAt(now);

        Loan saved = loanRepository.save(loan);

        enviarEmailConclusao(reader, loan.getBookCopy(), loan);
        liberarExemplar(loan.getBookCopy());

        return saved;
    }

    @Transactional
    @CacheEvict(value = {
            DASHBOARD_STATS,
            DASHBOARD_ACTIVE_OVERDUE_COUNT,
            DASHBOARD_OVERDUE_COUNT,
            DASHBOARD_OVERDUE_LIST
    }, allEntries = true)
    public void excluir(UUID id) {
        Loan loan = loanRepository.findById(id)
                .orElseThrow(() -> ResourceNotFoundException.ofKey("loan.not-found"));

        if (loan.getStatus() == LoanStatus.ACTIVE || loan.getStatus() == LoanStatus.OVERDUE) {
            liberarExemplar(loan.getBookCopy());
        }

        loanRepository.deleteById(id);
    }

    @Auditable(action = "LOAN_RENEWED", targetParam = "#id")
    @Transactional
    @CacheEvict(value = {
            DASHBOARD_STATS,
            DASHBOARD_ACTIVE_OVERDUE_COUNT,
            DASHBOARD_OVERDUE_COUNT,
            DASHBOARD_OVERDUE_LIST
    }, allEntries = true)
    public Loan renovar(UUID id) {
        Loan loan = loanRepository.findById(id)
                .orElseThrow(() -> ResourceNotFoundException.ofKey("loan.not-found"));

        if (loan.getStatus() == LoanStatus.COMPLETED) {
            throw BusinessRuleException.ofKey("loan.renew.already-completed");
        }
        LoanPolicy.validateNotOverdue(loan.getStatus(), loan.getDueAt(), today());
        LoanPolicy.validateReaderNotBlocked(loan.getReader().getPenaltyCode());

        Reader reader = loan.getReader();
        UUID bookId = loan.getBookCopy().getBook().getId();

        boolean hasReservation = reservationRepository
                .findFirstByBook_IdAndStatusOrderByQueuePositionAsc(bookId, ReservationStatus.WAITING)
                .map(r -> !r.getReader().getRegistrationNumber().equals(reader.getRegistrationNumber()))
                .orElse(false);

        LoanPolicy.validateRenewal(loan.getRenewalCount(), hasReservation, reader.getPenaltyExpiresAt());

        loan.setDueAt(loan.getDueAt().plusDays(LoanPolicy.RENEWAL_DAYS));
        loan.setRenewalCount(loan.getRenewalCount() + 1);
        loan.setStatus(LoanStatus.ACTIVE);

        Loan saved = loanRepository.save(loan);

        Locale recipientLocale = localeFor(reader);
        outboxPublisher.publishToReader(EventType.REQUEST_ACCEPTED, reader,
                messages.resolve("email.loan-renewed.subject", recipientLocale),
                messages.resolve("email.loan-renewed.body", recipientLocale,
                        loan.getBookCopy().getBook().getTitle(),
                        PenaltyPolicy.libraryDay(saved.getDueAt())),
                recipientLocale);

        return saved;
    }

    public Page<LoanListItem> buscarEmprestimoParaListaAdminV2(Pageable pageable) {
        return comStatusDoDia(loanRepository.findLoanListItems(tratarOrdenacao(pageable)), today());
    }

    public Page<LoanListItem> buscarPorTexto(String texto, Pageable pageable) {
        Pageable pageableOrdenado = tratarOrdenacao(pageable);
        if (texto == null || texto.isBlank()) {
            return buscarAvancadoV2(null, null, null, null, null, null, (OffsetDateTime) null, pageableOrdenado);
        }
        return comStatusDoDia(loanRepository.searchListItems(texto, pageableOrdenado), today());
    }

    public List<Loan> listarEmprestimosLeitorV2(String matricula) {
        return loanRepository.findActiveLoansForReader(matricula);
    }

    public List<Loan> listarHistoricoV2(String matricula) {
        return loanRepository.findLoanHistoryForReader(matricula);
    }

    public Loan buscarPorId(UUID id) {
        return loanRepository.findById(id)
                .orElseThrow(() -> ResourceNotFoundException.ofKey("loan.not-found"));
    }

    public List<ActiveLoanItem> buscarAtivosEAtrasadosV2() {
        return paraItensAtivos(loanRepository.findActiveAndOverdueItems(), today());
    }

    @Cacheable(value = DASHBOARD_OVERDUE_COUNT)
    public long getContagemAtrasadosReal() {
        return loanRepository.countOverdue(PenaltyPolicy.startOfLibraryDay(today()));
    }

    @Cacheable(value = DASHBOARD_ACTIVE_OVERDUE_COUNT)
    public long getContagemEmprestimosAtivosEAtrasados() {
        return loanRepository.countByStatusIn(List.of(LoanStatus.ACTIVE, LoanStatus.OVERDUE));
    }

    /**
     * Totais globais por status para os cartões-aba da listagem. Calculado ao
     * vivo (sem cache) para bater com a lista logo após criar/devolver/excluir um
     * empréstimo — o painel gerencial usa a materialized view, que atrasa até 15
     * min e não serve para esse casamento imediato. A semântica de cada campo é a
     * mesma do filtro avançado, para que o número da aba coincida com o total da
     * lista quando ela é filtrada.
     */
    public LoanStatusSummaryResponse getStatusSummary() {
        LocalDate today = today();
        OffsetDateTime startOfDay = PenaltyPolicy.startOfLibraryDay(today);
        OffsetDateTime startOfNextDay = PenaltyPolicy.startOfLibraryDay(today.plusDays(1));

        long active = loanRepository.countByStatusAndDueAtGreaterThanEqual(LoanStatus.ACTIVE, startOfDay);
        long overdue = loanRepository.countOverdue(startOfDay);
        long dueToday = loanRepository.countByDueAtGreaterThanEqualAndDueAtBefore(startOfDay, startOfNextDay);
        long completed = loanRepository.countByStatus(LoanStatus.COMPLETED);
        long all = loanRepository.count();

        return new LoanStatusSummaryResponse(all, active, overdue, dueToday, completed);
    }

    public List<ActiveLoanItem> buscarApenasAtrasadosV2() {
        LocalDate today = today();
        return paraItensAtivos(loanRepository.findOverdueItems(PenaltyPolicy.startOfLibraryDay(today)), today);
    }

    public Page<LoanListItem> buscarAvancadoV2(
            LoanStatus statusEmprestimo,
            String tombo,
            String livroNome,
            String leitorNomeCompleto,
            String dataEmprestimo,
            String dataDevolucao,
            String dataDevolucaoInicio,
            Pageable pageable) {
        return buscarAvancadoV2(
                statusEmprestimo,
                tombo,
                livroNome,
                leitorNomeCompleto,
                dataEmprestimo,
                dataDevolucao,
                inicioDoDia(dataDevolucaoInicio, 0),
                pageable);
    }

    public Page<LoanListItem> buscarAvancadoV2(
            LoanStatus statusEmprestimo,
            String tombo,
            String livroNome,
            String leitorNomeCompleto,
            String dataEmprestimo,
            String dataDevolucao,
            OffsetDateTime dataDevolucaoInicio,
            Pageable pageable) {
        String tomboFiltro = (tombo != null && !tombo.isBlank()) ? "%" + tombo + "%" : null;
        String livroNomeFiltro = (livroNome != null && !livroNome.isBlank()) ? "%" + livroNome + "%" : null;
        String leitorNomeFiltro = (leitorNomeCompleto != null && !leitorNomeCompleto.isBlank())
                ? "%" + leitorNomeCompleto + "%" : null;

        String statusString = (statusEmprestimo != null) ? statusEmprestimo.name() : null;

        LocalDate today = today();
        return comStatusDoDia(loanRepository.searchAdvancedListItems(
                statusString,
                tomboFiltro,
                livroNomeFiltro,
                leitorNomeFiltro,
                inicioDoDia(dataEmprestimo, 0),
                null,
                dataDevolucaoInicio,
                inicioDoDia(dataDevolucao, 1),
                PenaltyPolicy.startOfLibraryDay(today),
                tratarOrdenacao(pageable)), today);
    }

    public List<Loan> buscarTodos() {
        return loanRepository.findAll();
    }

    /** Uma leitura por pedido: quem filtra pelo dia passa o mesmo dia para o status mostrado. */
    private LocalDate today() {
        return PenaltyPolicy.libraryDay(OffsetDateTime.now(clock));
    }

    /** Data de um filtro, que é um dia da biblioteca; o fim exclusivo é o início do dia seguinte. */
    private static OffsetDateTime inicioDoDia(String data, int diasDepois) {
        return data == null || data.isBlank()
                ? null
                : PenaltyPolicy.startOfLibraryDay(LocalDate.parse(data).plusDays(diasDepois));
    }

    /** Entre a meia-noite e o marcador do dia o banco ainda diz ACTIVE; a lista segue o mesmo dia dos contadores. */
    private static Page<LoanListItem> comStatusDoDia(Page<LoanListItem> page, LocalDate today) {
        return page.map(item -> new LoanListItem(
                item.id(),
                LoanPolicy.currentStatus(item.status(), item.dueAt(), today),
                item.bookTitle(),
                item.copyCode(),
                item.readerName(),
                item.readerRegistrationNumber(),
                item.courseName(),
                item.borrowedAt(),
                item.dueAt(),
                item.returnedAt()));
    }

    /** As datas saem como dia da biblioteca; cortadas no banco, dependeriam do fuso da sessão. */
    private static List<ActiveLoanItem> paraItensAtivos(List<LoanListItem> items, LocalDate today) {
        return items.stream().map(item -> new ActiveLoanItem(
                item.id(),
                item.bookTitle(),
                item.readerName(),
                item.readerRegistrationNumber(),
                item.copyCode(),
                PenaltyPolicy.libraryDay(item.borrowedAt()),
                PenaltyPolicy.libraryDay(item.dueAt()),
                LoanPolicy.currentStatus(item.status(), item.dueAt(), today))).toList();
    }

    private void liberarExemplar(BookCopy bookCopy) {
        UUID bookId = bookCopy.getBook().getId();
        reservationRepository.lockBook(bookId);
        bookCopy.setStatus(BookCopyStatus.AVAILABLE);
        bookCopyRepository.save(bookCopy);
        reservationService.chamarProximoDaFila(bookId);
    }

    private static void validarDatas(LoanRequest request) {
        if (request.getBorrowedAt() == null || request.getDueAt() == null) {
            throw BusinessRuleException.ofKey("loan.dates.required");
        }
        if (request.getDueAt().isBefore(request.getBorrowedAt())) {
            throw BusinessRuleException.ofKey("loan.return-date.before-borrow-date");
        }
    }

    private OffsetDateTime fimDaPenalidade(PenaltyCode penalty, OffsetDateTime from) {
        return switch (penalty) {
            case RECORD -> from;
            case WARNING -> from.plusDays(warningDays);
            case SUSPENSION -> from.plusDays(suspensionDays);
            case BLOCK -> from.plusDays(blockDays);
            case BAN -> null;
        };
    }

    private void enviarEmailEmprestimo(Reader reader, BookCopy bookCopy, LoanRequest request) {
        Locale locale = localeFor(reader);
        String subject = messages.resolve("email.loan-created.subject", locale);
        String body = messages.resolve("email.loan-created.body", locale,
                reader.getFullName(),
                bookCopy.getBook().getTitle(),
                request.getBorrowedAt(),
                request.getDueAt());
        outboxPublisher.publishToReader(EventType.LOAN_CREATED, reader, subject, body, locale);
    }

    private void enviarEmailConclusao(Reader reader, BookCopy bookCopy, Loan loan) {
        Locale locale = localeFor(reader);
        String penaltyStatus = loan.getPenaltyCode() != null
                ? loan.getPenaltyCode().getStatus()
                : messages.resolve("email.penalty.none", locale);
        String subject = messages.resolve("email.loan-completed.subject", locale);
        String body = messages.resolve("email.loan-completed.body", locale,
                reader.getFullName(),
                bookCopy.getBook().getTitle(),
                penaltyStatus);
        outboxPublisher.publishToReader(EventType.LOAN_RETURNED, reader, subject, body, locale);
    }

    private Locale localeFor(Reader reader) {
        if (reader != null && reader.getAppUser() != null
                && reader.getAppUser().getPreferredLocale() != null
                && !reader.getAppUser().getPreferredLocale().isBlank()) {
            return Locale.forLanguageTag(reader.getAppUser().getPreferredLocale());
        }
        return Locale.forLanguageTag("pt-BR");
    }

    private Pageable tratarOrdenacao(Pageable pageable) {
        Sort.Order statusOrder = pageable.getSort().getOrderFor("status");
        if (statusOrder == null) {
            return pageable;
        }
        Sort sort = JpaSort.unsafe(Sort.Direction.ASC, STATUS_ORDER_EXPR)
                .and(JpaSort.unsafe(statusOrder.getDirection(), "dueAt"));
        return PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(), sort);
    }
}
