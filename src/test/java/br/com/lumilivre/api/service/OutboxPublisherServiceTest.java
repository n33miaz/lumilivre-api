package br.com.lumilivre.api.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionOperations;

import br.com.lumilivre.api.model.OutboxEvent;
import br.com.lumilivre.api.model.OutboxEvent.EventStatus;
import br.com.lumilivre.api.model.OutboxEvent.EventType;
import br.com.lumilivre.api.repository.OutboxEventRepository;
import br.com.lumilivre.api.service.infra.EmailService;
import br.com.lumilivre.api.utils.MutableClock;

@ExtendWith(MockitoExtension.class)
class OutboxPublisherServiceTest {

    private static final int BATCH_SIZE = 3;
    private static final List<Duration> RETRY_DELAYS =
            List.of(Duration.ofMinutes(1), Duration.ofHours(1), Duration.ofHours(3));

    @Mock
    private OutboxEventRepository outboxRepository;

    @Mock
    private EmailService emailService;

    @Mock
    private JdbcTemplate jdbc;

    private final MutableClock clock = new MutableClock(Instant.parse("2026-05-10T21:00:00Z"));

    private OutboxPublisherService service;

    @BeforeEach
    void setUp() {
        service = new OutboxPublisherService(outboxRepository, emailService, jdbc,
                TransactionOperations.withoutTransaction(), clock, BATCH_SIZE, RETRY_DELAYS);
    }

    @Test
    void publishDevePersistirEventoPendente() {
        service.publish(EventType.LOAN_CREATED, "leitor@lumilivre.test", "Emprestimo criado", "Corpo");

        ArgumentCaptor<OutboxEvent> captor = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outboxRepository).save(captor.capture());

        OutboxEvent event = captor.getValue();
        assertThat(event.getEventType()).isEqualTo(EventType.LOAN_CREATED);
        assertThat(event.getRecipientEmail()).isEqualTo("leitor@lumilivre.test");
        assertThat(event.getSubject()).isEqualTo("Emprestimo criado");
        assertThat(event.getBody()).isEqualTo("Corpo");
        assertThat(event.getStatus()).isEqualTo(EventStatus.PENDING);
        assertThat(event.getRetryCount()).isZero();
        assertThat(event.getCreatedAt()).isNotNull();
    }

    @Test
    void processPendingEventsDeveEnviarEmailEMarcarComoEnviado() {
        OutboxEvent event = event(0);
        dueOnce(event);

        service.processPendingEvents();

        verify(emailService).enviarEmail(eq("leitor@lumilivre.test"), eq("Assunto"), eq("Corpo"), any());
        assertThat(event.getStatus()).isEqualTo(EventStatus.SENT);
        assertThat(event.getProcessedAt()).isNotNull();
        assertThat(event.getRetryCount()).isZero();
        verify(outboxRepository).save(event);
    }

    @Test
    void processPendingEventsDeveAgendarRetryQuandoEnvioFalhaAntesDoLimite() {
        OutboxEvent event = event(1);
        dueOnce(event);
        doThrow(new RuntimeException("smtp indisponivel"))
                .when(emailService).enviarEmail(any(), any(), any(), any());

        service.processPendingEvents();

        assertThat(event.getStatus()).isEqualTo(EventStatus.PENDING);
        assertThat(event.getRetryCount()).isEqualTo(2);
        assertThat(event.getNextRetryAt().toInstant()).isEqualTo(clock.instant().plus(RETRY_DELAYS.get(1)));
        assertThat(event.getProcessedAt()).isNull();
        verify(outboxRepository).save(event);
    }

    @Test
    void processPendingEventsDeveMarcarComoFalhaAoAtingirLimiteDeRetries() {
        OutboxEvent event = event(RETRY_DELAYS.size());
        dueOnce(event);
        doThrow(new RuntimeException("smtp indisponivel"))
                .when(emailService).enviarEmail(any(), any(), any(), any());

        service.processPendingEvents();

        assertThat(event.getStatus()).isEqualTo(EventStatus.FAILED);
        assertThat(event.getRetryCount()).isEqualTo(RETRY_DELAYS.size() + 1);
        verify(outboxRepository).save(event);
    }

    @Test
    void resetDeSenhaUsaOTemplateDedicadoComOLinkNoCorpo() {
        // O template genérico escapa o corpo e aponta o botão para o portal: o
        // link de redefinição sairia como texto não clicável.
        OutboxEvent event = OutboxEvent.builder()
                .id(11L)
                .eventType(EventType.PASSWORD_RESET)
                .recipientEmail("admin@lumilivre.test")
                .subject("Redefinicao de Senha")
                .body("https://lumilivre.test/mudar-senha?token=abc")
                .status(EventStatus.PENDING)
                .createdAt(OffsetDateTime.now(clock))
                .locale("pt-BR")
                .build();
        dueOnce(event);

        service.processPendingEvents();

        verify(emailService).enviarEmailResetSenha(
                eq("admin@lumilivre.test"),
                eq("https://lumilivre.test/mudar-senha?token=abc"),
                any());
        verify(emailService, org.mockito.Mockito.never()).enviarEmail(any(), any(), any(), any());
        assertThat(event.getStatus()).isEqualTo(EventStatus.SENT);
    }

    @Test
    void smtpRuimNoResetDeSenhaVirRetry() {
        // Era exatamente este caminho que perdia o token: o envio acontecia na
        // transação do pedido, então a falha de SMTP desfazia o insert.
        OutboxEvent event = OutboxEvent.builder()
                .id(12L)
                .eventType(EventType.PASSWORD_RESET)
                .recipientEmail("admin@lumilivre.test")
                .subject("Redefinicao de Senha")
                .body("https://lumilivre.test/mudar-senha?token=abc")
                .status(EventStatus.PENDING)
                .createdAt(OffsetDateTime.now(clock))
                .build();
        dueOnce(event);
        doThrow(new RuntimeException("smtp indisponivel"))
                .when(emailService).enviarEmailResetSenha(any(), any(), any());

        service.processPendingEvents();

        assertThat(event.getStatus()).isEqualTo(EventStatus.PENDING);
        assertThat(event.getRetryCount()).isEqualTo(1);
        assertThat(event.getNextRetryAt()).isNotNull();
    }

    @Test
    void aResetLinkThatAlreadyExpiredIsNotSent() {
        OutboxEvent event = event(1);
        event.setEventType(EventType.PASSWORD_RESET);
        event.setCreatedAt(OffsetDateTime.now(clock).minusMinutes(AuthService.TOKEN_TTL_MINUTES));
        dueOnce(event);

        service.processPendingEvents();

        verifyNoInteractions(emailService);
        assertThat(event.getStatus()).isEqualTo(EventStatus.DEAD_LETTER);
    }

    @Test
    void aReminderFromAnEarlierDayIsReplacedByTheNextRunInsteadOfSent() {
        OutboxEvent event = event(1);
        event.setEventType(EventType.LOAN_REMINDER);
        // 23:59 em Sao Paulo; o relogio passa para a meia-noite de la
        event.setCreatedAt(OffsetDateTime.parse("2026-05-11T02:59:00Z"));
        clock.set(Instant.parse("2026-05-11T03:00:00Z"));
        dueOnce(event);

        service.processPendingEvents();

        verifyNoInteractions(emailService);
        assertThat(event.getStatus()).isEqualTo(EventStatus.DEAD_LETTER);
    }

    @Test
    void aReminderOfTheSameDayIsStillSent() {
        OutboxEvent event = event(1);
        event.setEventType(EventType.LOAN_REMINDER);
        event.setCreatedAt(OffsetDateTime.parse("2026-05-10T03:00:00Z"));
        clock.set(Instant.parse("2026-05-11T02:59:00Z"));
        dueOnce(event);

        service.processPendingEvents();

        assertThat(event.getStatus()).isEqualTo(EventStatus.SENT);
    }

    @Test
    void theRetryDelayStartsWhenTheSendFails() {
        OutboxEvent event = event(0);
        dueOnce(event);
        doAnswer(call -> {
            clock.advance(Duration.ofMinutes(2));
            throw new IllegalStateException("smtp lento");
        }).when(emailService).enviarEmail(any(), any(), any(), any());

        service.processPendingEvents();

        assertThat(event.getNextRetryAt().toInstant()).isEqualTo(clock.instant().plus(RETRY_DELAYS.get(0)));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "  "})
    void aRecipientWithoutAddressCreatesNoEvent(String email) {
        service.publish(EventType.LOAN_REMINDER, email, "Assunto", "Corpo");

        verifyNoInteractions(outboxRepository);
    }

    @Test
    void aRunStopsAtTheBatchSize() {
        when(outboxRepository.lockNextDue(any())).thenAnswer(call -> Optional.of(event(0)));

        service.processPendingEvents();

        verify(emailService, times(BATCH_SIZE)).enviarEmail(any(), any(), any(), any());
    }

    @Test
    void oneBadRecipientDoesNotStopTheNext() {
        OutboxEvent bad = event(0);
        bad.setRecipientEmail("ruim@lumilivre.test");
        OutboxEvent good = event(0);
        when(outboxRepository.lockNextDue(any()))
                .thenReturn(Optional.of(bad), Optional.of(good), Optional.empty());
        doThrow(new RuntimeException("endereco recusado"))
                .when(emailService).enviarEmail(eq("ruim@lumilivre.test"), any(), any(), any());

        service.processPendingEvents();

        assertThat(bad.getStatus()).isEqualTo(EventStatus.PENDING);
        assertThat(good.getStatus()).isEqualTo(EventStatus.SENT);
    }

    private void dueOnce(OutboxEvent event) {
        when(outboxRepository.lockNextDue(OffsetDateTime.now(clock)))
                .thenReturn(Optional.of(event), Optional.empty());
    }

    private static OutboxEvent event(int retryCount) {
        return OutboxEvent.builder()
                .id(10L)
                .eventType(EventType.LOAN_CREATED)
                .recipientEmail("leitor@lumilivre.test")
                .subject("Assunto")
                .body("Corpo")
                .status(EventStatus.PENDING)
                .retryCount(retryCount)
                .build();
    }
}
