package br.com.lumilivre.api.service;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

import br.com.lumilivre.api.domain.policy.PenaltyPolicy;
import br.com.lumilivre.api.model.OutboxEvent;
import br.com.lumilivre.api.model.OutboxEvent.EventStatus;
import br.com.lumilivre.api.model.OutboxEvent.EventType;
import br.com.lumilivre.api.model.Reader;
import br.com.lumilivre.api.repository.OutboxEventRepository;
import br.com.lumilivre.api.service.infra.EmailService;

@Service
public class OutboxPublisherService {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisherService.class);
    private static final Locale DEFAULT_LOCALE = Locale.forLanguageTag("pt-BR");

    private final OutboxEventRepository outboxRepository;
    private final EmailService emailService;
    private final JdbcTemplate jdbc;
    private final TransactionOperations transaction;
    private final Clock clock;
    private final int batchSize;
    private final List<Duration> retryDelays;

    public OutboxPublisherService(OutboxEventRepository outboxRepository, EmailService emailService,
            JdbcTemplate jdbc, TransactionOperations transaction, Clock clock,
            @Value("${app.outbox.batch-size:20}") int batchSize,
            @Value("${app.outbox.retry-delays:1m,5m,15m,1h,3h,8h,24h}") List<Duration> retryDelays) {
        this.outboxRepository = outboxRepository;
        this.emailService = emailService;
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.clock = clock;
        this.batchSize = batchSize;
        this.retryDelays = retryDelays;
    }

    /**
     * Persiste um evento no outbox usando o locale padrão (pt-BR).
     * Mantido por compatibilidade; prefira a sobrecarga com {@link Locale}.
     * Para um leitor, use {@link #publishToReader}.
     */
    @Transactional
    public void publish(EventType type, String recipientEmail, String subject, String body) {
        publish(type, recipientEmail, subject, body, DEFAULT_LOCALE);
    }

    /**
     * Toda mensagem a um leitor passa por aqui. O endereço é lido de novo com a
     * trava de {@link ReaderRecordsService#refuseErased}: espera uma anonimização em
     * andamento e segura a próxima até o commit. Um leitor que ficou sem endereço não
     * recebe nada, e o texto, que pode trazer o nome antigo, não é gravado.
     *
     * <p>O que o chamador alterou vai antes ao banco: quem já segura a chave do leitor
     * não pode ainda ter uma alteração dele para gravar, ou duas transações esperariam
     * uma pela outra.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void publishToReader(EventType type, Reader reader, String subject, String body, Locale locale) {
        publishToReader(type, reader, subject, body, locale, OffsetDateTime.now(clock));
    }

    /** Para um texto que fala de um dia: {@code createdAt} é o instante em que ele valia. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void publishToReader(EventType type, Reader reader, String subject, String body, Locale locale,
            OffsetDateTime createdAt) {
        outboxRepository.flush();
        jdbc.queryForList("SELECT email FROM reader WHERE id = ? FOR KEY SHARE", String.class, reader.getId())
                .forEach(email -> store(type, email, subject, body, locale, createdAt));
    }

    /**
     * Para quem não é leitor, ou para o endereço da conta, como a redefinição de senha.
     *
     * <p>Persiste um evento no outbox dentro da transação do chamador, registrando o
     * locale do destinatário para que o envio assíncrono renderize o shell do
     * e-mail no mesmo idioma do assunto/corpo já resolvidos. Sem endereço não há
     * o que enviar, e nenhum evento é criado.
     */
    @Transactional
    public void publish(EventType type, String recipientEmail, String subject, String body, Locale locale) {
        store(type, recipientEmail, subject, body, locale, OffsetDateTime.now(clock));
    }

    private void store(EventType type, String recipientEmail, String subject, String body, Locale locale,
            OffsetDateTime createdAt) {
        if (recipientEmail == null || recipientEmail.isBlank()) {
            log.debug("Outbox event skipped, recipient has no e-mail: type={}", type);
            return;
        }
        OutboxEvent event = OutboxEvent.builder()
                .eventType(type)
                .recipientEmail(recipientEmail)
                .subject(subject)
                .body(body)
                .createdAt(createdAt)
                .locale(locale != null ? locale.toLanguageTag() : DEFAULT_LOCALE.toLanguageTag())
                .build();
        outboxRepository.save(event);
        log.debug("Outbox event persisted: type={}, recipient={}, locale={}", type, recipientEmail, event.getLocale());
    }

    /** Envia um lote pequeno de eventos vencidos, cada um na sua transação. */
    @Scheduled(fixedDelayString = "${app.outbox.interval:30s}")
    public void processPendingEvents() {
        for (int sent = 0; sent < batchSize; sent++) {
            if (!Boolean.TRUE.equals(transaction.execute(status -> processNextDue()))) {
                return;
            }
        }
    }

    /** A linha fica travada até o commit, então outro publisher não a envia junto. */
    private boolean processNextDue() {
        OffsetDateTime now = OffsetDateTime.now(clock);
        Optional<OutboxEvent> next = outboxRepository.lockNextDue(now);
        next.ifPresent(event -> {
            if (isStale(event, now)) {
                event.setStatus(EventStatus.DEAD_LETTER);
                log.warn("Outbox event no longer valid, not sent: id={}, type={}", event.getId(), event.getEventType());
            } else {
                deliver(event);
            }
            outboxRepository.save(event);
        });
        return next.isPresent();
    }

    private void deliver(OutboxEvent event) {
        try {
            dispatch(event);
            event.setStatus(EventStatus.SENT);
            event.setProcessedAt(OffsetDateTime.now(clock));
            log.info("Outbox email sent: id={}, type={}", event.getId(), event.getEventType());
        } catch (Exception e) {
            int failures = event.getRetryCount() + 1;
            event.setRetryCount(failures);
            if (failures > retryDelays.size()) {
                event.setStatus(EventStatus.FAILED);
                log.error("Outbox event failed after {} tries: id={}, recipient={}",
                        failures, event.getId(), event.getRecipientEmail());
            } else {
                event.setNextRetryAt(OffsetDateTime.now(clock).plus(retryDelays.get(failures - 1)));
                log.warn("Outbox email failed {} time(s), next try at {}: id={}, error={}",
                        failures, event.getNextRetryAt(), event.getId(), e.getMessage());
            }
        }
    }

    /**
     * As novas tentativas podem durar mais que o conteúdo: o link de redefinição
     * vence, e o lembrete fala de "hoje" e "amanhã" e é refeito a cada dia.
     */
    private static boolean isStale(OutboxEvent event, OffsetDateTime now) {
        return switch (event.getEventType()) {
            case PASSWORD_RESET -> !event.getCreatedAt().plusMinutes(AuthService.TOKEN_TTL_MINUTES).isAfter(now);
            case LOAN_REMINDER -> PenaltyPolicy.libraryDay(event.getCreatedAt())
                    .isBefore(PenaltyPolicy.libraryDay(now));
            default -> false;
        };
    }

    /**
     * Escolhe o template pelo tipo. A recuperação de senha precisa do template
     * dedicado — o genérico escapa o corpo e põe um botão fixo para o portal, o
     * que transformaria o link de redefinição em texto não clicável.
     */
    private void dispatch(OutboxEvent event) {
        Locale locale = parseLocale(event.getLocale());
        if (event.getEventType() == EventType.PASSWORD_RESET) {
            emailService.enviarEmailResetSenha(event.getRecipientEmail(), event.getBody(), locale);
            return;
        }
        emailService.enviarEmail(event.getRecipientEmail(), event.getSubject(), event.getBody(), locale);
    }

    private static Locale parseLocale(String tag) {
        return (tag != null && !tag.isBlank()) ? Locale.forLanguageTag(tag) : DEFAULT_LOCALE;
    }
}
