package br.com.lumilivre.api.service;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import br.com.lumilivre.api.config.MessageResolver;
import br.com.lumilivre.api.domain.policy.LoanPolicy;
import br.com.lumilivre.api.domain.policy.PenaltyPolicy;
import br.com.lumilivre.api.enums.LoanStatus;
import br.com.lumilivre.api.model.Loan;
import br.com.lumilivre.api.model.OutboxEvent.EventType;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.repository.LoanRepository;
import lombok.RequiredArgsConstructor;

/** Lembretes de devolução pelo outbox; quem chama é o {@link DailyJobRunner}. */
@Service
@RequiredArgsConstructor
public class DueDateNotificationJob {

    private static final Logger log = LoggerFactory.getLogger(DueDateNotificationJob.class);

    /** Lembrete de cada distância até o vencimento; as outras não têm lembrete. */
    private static final Map<Long, String> UPCOMING = Map.of(
            0L, "email.loan-due-today",
            1L, "email.loan-due-1day",
            3L, "email.loan-due-3days");

    private final LoanRepository loanRepository;
    private final OutboxPublisherService outboxPublisher;
    private final MessageResolver messages;

    /**
     * Uma mensagem por leitor, com uma linha por empréstimo e o mais urgente primeiro.
     * O texto e o evento usam o mesmo instante: se a meia-noite passa durante a
     * execução, o lembrete continua sendo do dia de que ele fala.
     */
    @Transactional
    public void enviarLembretes(OffsetDateTime startedAt) {
        LocalDate today = PenaltyPolicy.libraryDay(startedAt);
        Map<UUID, List<Loan>> byReader = loanRepository
                .findByStatusIn(List.of(LoanStatus.ACTIVE, LoanStatus.OVERDUE)).stream()
                .filter(loan -> reminderKey(loan, today) != null)
                .sorted(Comparator.comparing(Loan::getDueAt))
                .collect(Collectors.groupingBy(
                        loan -> loan.getReader().getId(), LinkedHashMap::new, Collectors.toList()));

        byReader.values().forEach(loans -> publicarLembrete(loans, today, startedAt));
        log.info("DueDateNotificationJob: {} reader(s) with loans to be reminded of.", byReader.size());
    }

    private void publicarLembrete(List<Loan> loans, LocalDate today, OffsetDateTime startedAt) {
        Reader reader = loans.get(0).getReader();
        Locale locale = resolveReaderLocale(reader);
        String subject = messages.resolve(reminderKey(loans.get(0), today) + ".subject", locale);
        String body = loans.stream()
                .map(loan -> messages.resolve(reminderKey(loan, today) + ".body", locale,
                        loan.getBookCopy().getBook().getTitle()))
                .collect(Collectors.joining("\n"));
        outboxPublisher.publishToReader(EventType.LOAN_REMINDER, reader, subject, body, locale, startedAt);
    }

    /**
     * Conta dias de calendário da biblioteca, não o status: o job pode rodar a
     * qualquer hora, e quem devolve no dia ainda não está atrasado.
     */
    private static String reminderKey(Loan loan, LocalDate today) {
        if (LoanPolicy.isOverdue(loan.getDueAt(), today)) {
            return "email.loan-overdue";
        }
        return UPCOMING.get(ChronoUnit.DAYS.between(today, PenaltyPolicy.libraryDay(loan.getDueAt())));
    }

    private static Locale resolveReaderLocale(Reader reader) {
        String tag = reader.getAppUser() != null ? reader.getAppUser().getPreferredLocale() : null;
        return Locale.forLanguageTag(tag != null && !tag.isBlank() ? tag : "pt-BR");
    }
}
