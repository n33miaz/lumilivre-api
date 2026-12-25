package br.com.lumilivre.api.repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import br.com.lumilivre.api.model.OutboxEvent;
import br.com.lumilivre.api.model.OutboxEvent.EventStatus;

public interface OutboxEventRepository extends JpaRepository<OutboxEvent, Long> {

    List<OutboxEvent> findTop50ByStatusOrderByCreatedAtAsc(EventStatus status);

    /**
     * Próximo evento pendente já vencido, travado até o fim da transação. Linha
     * que outro publisher já segura é pulada, então ninguém envia o mesmo evento.
     * A redefinição de senha passa na frente porque o link dela vence logo.
     */
    @Query(value = """
            SELECT * FROM outbox_event
            WHERE status = 'PENDING' AND (next_retry_at IS NULL OR next_retry_at <= :now)
            ORDER BY event_type = 'PASSWORD_RESET' DESC, next_retry_at NULLS FIRST, created_at
            LIMIT 1
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    Optional<OutboxEvent> lockNextDue(OffsetDateTime now);

    long countByStatus(EventStatus status);

    long countByStatusAndRetryCountGreaterThan(EventStatus status, int retryCount);

    /**
     * Idade do evento pendente mais antigo. Só a contagem não distingue "cinco
     * eventos criados agora" de "cinco eventos parados há três dias" — e é a
     * segunda situação que significa que o outbox deixou de drenar.
     */
    @Query("SELECT MIN(e.createdAt) FROM OutboxEvent e WHERE e.status = :status")
    OffsetDateTime findOldestCreatedAtByStatus(EventStatus status);
}
