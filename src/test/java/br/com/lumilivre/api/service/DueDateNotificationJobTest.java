package br.com.lumilivre.api.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import br.com.lumilivre.api.config.MessageResolver;
import br.com.lumilivre.api.enums.LoanStatus;
import br.com.lumilivre.api.model.AppUser;
import br.com.lumilivre.api.model.Book;
import br.com.lumilivre.api.model.BookCopy;
import br.com.lumilivre.api.model.Loan;
import br.com.lumilivre.api.model.OutboxEvent.EventType;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.repository.LoanRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class DueDateNotificationJobTest {

    private static final Locale PT_BR = Locale.forLanguageTag("pt-BR");
    private static final Locale EN_US = Locale.forLanguageTag("en-US");
    /** 23:59 de 10 de maio em Sao Paulo, ja dia 11 em UTC. */
    private static final OffsetDateTime STARTED_AT = OffsetDateTime.parse("2026-05-11T02:59:00Z");

    @Mock
    private LoanRepository loanRepository;

    @Mock
    private OutboxPublisherService outboxPublisher;

    @Mock
    private MessageResolver messages;

    private DueDateNotificationJob job;

    @BeforeEach
    void setUp() {
        job = new DueDateNotificationJob(loanRepository, outboxPublisher, messages);
        lenient().when(messages.resolve(anyString(), any(Locale.class)))
                .thenAnswer(call -> call.getArgument(0));
        lenient().when(messages.resolve(anyString(), any(Locale.class), any()))
                .thenAnswer(call -> call.getArgument(0) + "=" + call.getArgument(2));
    }

    @ParameterizedTest
    @CsvSource({
            // o dia e o de Sao Paulo: 02:59Z ainda e a vespera la
            "2026-05-14T02:59:00Z, ACTIVE, 3days",
            "2026-05-12T02:59:00Z, ACTIVE, 1day",
            "2026-05-11T02:59:00Z, ACTIVE, today",
            // vence hoje, mas a hora ja passou quando o servidor acordou
            "2026-05-10T12:00:00Z, OVERDUE, today",
            "2026-05-10T02:59:00Z, OVERDUE, overdue",
            "2026-05-10T02:59:00Z, ACTIVE, overdue"
    })
    void eachLoanGetsTheReminderOfItsDay(OffsetDateTime dueAt, LoanStatus status, String kind) {
        openLoans(loan(reader("a@example.test", null), "Livro", status, dueAt));

        job.enviarLembretes(STARTED_AT);

        String key = kind.equals("overdue") ? "email.loan-overdue" : "email.loan-due-" + kind;
        verify(outboxPublisher).publishToReader(eq(EventType.LOAN_REMINDER), argThat(to -> "a@example.test".equals(to.getEmail())),
                eq(key + ".subject"), eq(key + ".body=Livro"), eq(PT_BR), same(STARTED_AT));
    }

    @ParameterizedTest
    @CsvSource({"2026-05-12T12:00:00Z", "2026-05-14T12:00:00Z"})
    void otherDaysGetNoReminder(OffsetDateTime dueAt) {
        openLoans(loan(reader("a@example.test", null), "Livro", LoanStatus.ACTIVE, dueAt));

        job.enviarLembretes(STARTED_AT);

        verifyNoInteractions(outboxPublisher);
    }

    @Test
    void aReaderWithManyLoansGetsOneMessageWithTheMostUrgentFirst() {
        Reader many = reader("many@example.test", "en-US");
        Reader other = reader("other@example.test", null);
        openLoans(
                loan(many, "Daqui a tres dias", LoanStatus.ACTIVE, OffsetDateTime.parse("2026-05-13T12:00:00Z")),
                loan(many, "Atrasado", LoanStatus.OVERDUE, OffsetDateTime.parse("2026-04-01T12:00:00Z")),
                loan(other, "Outro", LoanStatus.OVERDUE, OffsetDateTime.parse("2026-04-02T12:00:00Z")),
                loan(many, "Atrasado tambem", LoanStatus.OVERDUE, OffsetDateTime.parse("2026-05-01T12:00:00Z")));

        job.enviarLembretes(STARTED_AT);

        verify(outboxPublisher).publishToReader(eq(EventType.LOAN_REMINDER), same(many),
                eq("email.loan-overdue.subject"),
                eq("email.loan-overdue.body=Atrasado\nemail.loan-overdue.body=Atrasado tambem\n"
                        + "email.loan-due-3days.body=Daqui a tres dias"),
                eq(EN_US), same(STARTED_AT));
        verify(outboxPublisher).publishToReader(EventType.LOAN_REMINDER, other,
                "email.loan-overdue.subject", "email.loan-overdue.body=Outro", PT_BR, STARTED_AT);
        verifyNoMoreInteractions(outboxPublisher);
    }

    private void openLoans(Loan... loans) {
        when(loanRepository.findByStatusIn(List.of(LoanStatus.ACTIVE, LoanStatus.OVERDUE)))
                .thenReturn(List.of(loans));
    }

    private static Reader reader(String email, String preferredLocale) {
        Reader reader = new Reader();
        reader.setId(UUID.randomUUID());
        reader.setEmail(email);
        if (preferredLocale != null) {
            AppUser user = new AppUser();
            user.setPreferredLocale(preferredLocale);
            reader.setAppUser(user);
        }
        return reader;
    }

    private static Loan loan(Reader reader, String title, LoanStatus status, OffsetDateTime dueAt) {
        Book book = new Book();
        book.setTitle(title);
        BookCopy copy = new BookCopy();
        copy.setBook(book);

        return Loan.builder()
                .status(status)
                .reader(reader)
                .bookCopy(copy)
                .borrowedAt(dueAt.minusDays(14))
                .dueAt(dueAt)
                .build();
    }
}
